package com.raylib.zdoom.launcher;

import android.app.NativeActivity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * NativeActivity that hosts the raylib UI (libmain.so). Everything the C++ side cannot do itself goes through
 * the methods below (called over JNI): picking/importing files, resolving the engine, starting the engine
 * process and exporting the crash log.
 */
public class LauncherActivity extends NativeActivity {
    static final int REQ_WADS = 41, REQ_ENGINE = 42, REQ_DIR = 43;
    private volatile File importDir;
    private static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    private volatile String status = null;
    private int pickMode;
    /** One-shot: warn the user once per process that a dynamic libzmusic.so was skipped. */
    private boolean syncSkipWarned = false;

    @Override protected void onCreate(Bundle b) {
        CrashLog.install(this, "launcher");
        CrashLog.collectEngineDeath(this);
        new Thread(new Runnable() { public void run() { extractBundledEngine(); } }, "extract").start();
        preflightNative();
        super.onCreate(b);
    }

    /**
     * NativeActivity reports a failed load as just "Unable to load native library ...: null". Load libmain.so
     * ourselves first so the real dlopen message (missing dependency, bad ELF, ...) lands in the crash log.
     */
    private void preflightNative() {
        File nat = new File(getApplicationInfo().nativeLibraryDir);
        StringBuilder sb = new StringBuilder("native lib dir " + nat + " (abi " + Build.CPU_ABI + "): ");
        File[] fs = nat.listFiles();
        if (fs != null) for (File f : fs) sb.append(f.getName()).append('(').append(f.length() / 1024).append("K) ");
        CrashLog.append(sb.toString());
        try {
            System.loadLibrary("main");
            CrashLog.append("preflight: libmain.so loads fine");
        } catch (Throwable t) {
            CrashLog.append("preflight: loading libmain.so FAILED: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------- folders
    public String wadDir() {
        File d = getExternalFilesDir(null);
        File w = new File(d != null ? d : getFilesDir(), "wads");
        w.mkdirs();
        return w.getAbsolutePath();
    }

    private File engineDir() { return engineDirForProfile(); }
    /** Shared (profile-less) engine folder; used only for the initial sync. */
    private File sharedEngineDir() { File d = new File(getFilesDir(), "engine"); d.mkdirs(); return d; }

    /**
     * User-visible engine folder: /storage/emulated/0/Android/data/<package>/files/engine
     * Everything the user puts there (or in .../files itself) is copied into the private engine folder, because
     * Android only lets an app load .so files from its private storage (external storage is mounted noexec).
     */
    private File externalRoot() { File d = getExternalFilesDir(null); if (d != null) d.mkdirs(); return d; }
    private File externalEngineDir() { File r = externalRoot(); if (r == null) return null; File d = new File(r, "engine"); d.mkdirs(); return d; }

    /** libfoo.so.1 -> libfoo.so, lzdoom*.so -> liblzdoom.so, *SDL2*.so -> libSDL2.so (what the engine host expects). */
    private static String mapEngineName(String name) {
        String l = name.toLowerCase(Locale.US);
        if (l.endsWith(".so") || l.matches(".*\\.so\\.[0-9.]+$")) {
            if (l.contains("sdl2")) return "libSDL2.so";
            if (l.contains("lzdoom") || l.contains("gzdoom") || l.contains("uzdoom")) return "liblzdoom.so";
            return name.replaceAll("\\.so\\.[0-9.]+$", ".so");
        }
        return name;
    }

    private static boolean isEngineFile(String name) {
        String l = name.toLowerCase(Locale.US);
        return l.endsWith(".so") || l.matches(".*\\.so\\.[0-9.]+$") || l.endsWith(".pk3") || l.endsWith(".ipk3") || l.endsWith(".pk7");
    }

    private int syncFrom(File src, File dst) {
        int n = 0;
        File[] fs = src == null ? null : src.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (!f.isFile() || f.getName().startsWith(".") || !isEngineFile(f.getName())) continue;
            // A dynamic libzmusic.so (desktop, needs libasound.so) breaks the engine on Android.
            // The engine statically links ZMusic now, so never copy a leftover one. If someone
            // builds a dynamic-ZMusic engine, this skip is what makes it fail at runtime with
            // "library libzmusic.so not found": surface it, do not hide it.
            String ln = f.getName().toLowerCase(java.util.Locale.US);
            if (ln.equals("libzmusic.so") || ln.startsWith("libzmusic.so.")
                    || ln.startsWith("libasound.so")) {
                CrashLog.append("skipped obsolete library " + f.getName() + " in " + src);
                // Only complain the first time per process, so a folder with many stale
                // .so files does not spam the status line on every sync.
                if (!syncSkipWarned) {
                    syncSkipWarned = true;
                    status = "Skipped " + f.getName() + " (the engine statically links ZMusic; a dynamic libzmusic.so would fail to load).";
                }
                continue;
            }
            File out = new File(dst, mapEngineName(f.getName()));
            // A rebuilt engine has the same size and usually the same first 64 bytes as the old one;
            // the only reliable cheap change detector is the exact mtime. Use "==" (not ">="): a file
            // copied with `cp -p` from an older build would otherwise never refresh, and the engine
            // would keep loading the stale .so. (This is the bug that made "I rebuilt it, the APK still
            // runs the old engine" happen.)
            if (out.isFile() && out.length() == f.length() && out.lastModified() == f.lastModified()
                    && java.util.Arrays.equals(CrashLog.head(out, 64), CrashLog.head(f, 64))) continue;
            try {
                File tmp = new File(dst, "." + out.getName() + ".part");
                InputStream in = new FileInputStream(f);
                try { FileOutputStream fo = new FileOutputStream(tmp); try { CrashLog.copy(in, fo); } finally { fo.close(); } } finally { in.close(); }
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) throw new IOException("rename " + out.getName());
                out.setLastModified(f.lastModified());
                out.setReadable(true, false);
                n++;
            } catch (Throwable t) { CrashLog.error("sync " + f, t); }
        }
        return n;
    }

    /**
     * One-time (per launch) sync external -> engineDir -> engine_runtime, returning the two runtime
     * paths. EngineHostActivity then loads exactly these paths and never re-syncs, so the three
     * folder copies cannot diverge. Returns {lib, sdl}; entries are "" if not found.
     */
    public String[] prepareEngineRuntime() {
        synchronized (profileLock) { return prepareEngineRuntimeLocked(); }
    }
    private String[] prepareEngineRuntimeLocked() {
        syncEngineFromExternal();
        File src = engineDir();
        File rt = new File(getFilesDir(), "engine_runtime");
        rt.mkdirs();
        File[] fs = src.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (!f.isFile() || !f.getName().endsWith(".so")) continue;
                File cached = new File(rt, f.getName());
                if (cached.isFile() && cached.length() == f.length()
                        && cached.lastModified() == f.lastModified()
                        && java.util.Arrays.equals(CrashLog.head(cached, 64), CrashLog.head(f, 64))) continue;
                try {
                    File tmp = new File(rt, "." + f.getName() + "." + System.nanoTime() + ".part");
                    InputStream in = new FileInputStream(f);
                    try { FileOutputStream out = new FileOutputStream(tmp);
                          try { CrashLog.copy(in, out); out.getFD().sync(); } finally { out.close(); } }
                    finally { in.close(); }
                    if (cached.exists() && !cached.delete()) throw new IOException("cannot replace " + cached);
                    if (!tmp.renameTo(cached)) throw new IOException("rename " + tmp);
                    cached.setLastModified(f.lastModified());
                    cached.setReadable(true, false);
                } catch (Throwable t) { CrashLog.error("prepareEngineRuntime " + f, t); }
            }
            // Drop stale .so files so an old dynamic libzmusic.so is not preloaded forever.
            String[] present = rt.list();
            if (present != null) for (String n : present) {
                if (n.endsWith(".so") && !new File(src, n).isFile()) new File(rt, n).delete();
            }
        }
        File lib = new File(rt, "liblzdoom.so");
        if (!lib.isFile()) lib = new File(src, "liblzdoom.so");
        File sdl = new File(rt, "libSDL2.so");
        if (!sdl.isFile()) sdl = new File(src, "libSDL2.so");
        return new String[] { lib.isFile() ? lib.getAbsolutePath() : "", sdl.isFile() ? sdl.getAbsolutePath() : "" };
    }

    /** Copies engine files (.so / .pk3 / .ipk3) from <external files>/engine and <external files> into the private engine folder. */
    private synchronized void syncEngineFromExternal() {
        File dst = engineDir();
        int n = syncFrom(externalEngineDir(), dst) + syncFrom(externalRoot(), dst);
        if (n > 0) CrashLog.append("synced " + n + " engine file(s) from " + externalRoot() + " to " + dst);
    }

    /** Copies engine files shipped inside the APK (assets/engine/*, e.g. zdoom.pk3) into the engine folder. */
    private void extractBundledEngine() {
        syncEngineFromExternal();
        try {
            String[] names = getAssets().list("engine");
            if (names == null) return;
            for (String n : names) {
                File out = new File(engineDir(), n);
                InputStream in = getAssets().open("engine/" + n);
                try {
                    if (out.isFile() && out.length() == in.available()) continue;
                    File tmp = new File(engineDir(), n + ".part");
                    FileOutputStream fo = new FileOutputStream(tmp);
                    try { CrashLog.copy(in, fo); } finally { fo.close(); }
                    if (!tmp.renameTo(out)) throw new IOException("rename " + n);
                } finally { in.close(); }
            }
        } catch (Throwable t) { CrashLog.error("extract bundled engine files", t); }
    }


    // ---------------------------------------------------------------- profile dialogs (called from JNI)
    public void promptNewProfile() {
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(true);
            et.setHint("profile name (letters, digits, - _)");
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("New / switch profile")
                .setMessage("Each profile has its own engine (.so), pk3s, config and save folder.")
                .setView(et)
                .setPositiveButton("Switch", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { setActiveProfile(et.getText().toString()); }
                })
                .setNegativeButton("Cancel", null).show();
        } });
    }
    public void promptRenameProfile() {
        if (activeProfile().isEmpty()) { status = "No active profile to rename."; return; }
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(true);
            et.setText(activeProfile());
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Rename profile")
                .setView(et)
                .setPositiveButton("Rename", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { renameActiveProfile(et.getText().toString()); }
                })
                .setNegativeButton("Cancel", null).show();
        } });
    }
    public void promptDeleteProfile() {
        if (activeProfile().isEmpty()) return;
        runOnUiThread(new Runnable() { public void run() {
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Delete profile " + activeProfile() + "?")
                .setMessage("The profile's engine .so files, pk3s and config are removed. Shared folders are kept.")
                .setPositiveButton("Delete", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { deleteActiveProfile(); }
                })
                .setNegativeButton("Cancel", null).show();
        } });
    }


    public void promptEngineOverride() {
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(false);
            et.setHint("/storage/emulated/0/Android/data/com.raylib.zdoom.launcher/files/engine");
            String cur = engineOverride();
            if (!cur.isEmpty()) et.setText(cur);
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Engine folder override")
                .setMessage("Use this folder's liblzdoom.so / libSDL2.so / *.pk3 instead of the profile's engine folder. Leave empty to clear.")
                .setView(et)
                .setPositiveButton("Set", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        setEngineOverride(et.getText().toString());
                    }
                })
                .setNeutralButton("Clear", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { setEngineOverride(""); }
                })
                .setNegativeButton("Cancel", null)
                .show();
        } });
    }


    // ---------------------------------------------------------------- profile lock + duplicate
    /**
     * Coarse lock for profile mutations. resolveEngine() and prepareEngineRuntime() are called
     * from the raylib render thread (JNI); setActiveProfile / deleteActiveProfile /
     * renameActiveProfile are called from the UI thread. Without this lock, a delete can rmdir a
     * directory the render thread is opendir-ing, and the ENGINE tab shows "Cannot open this
     * folder." until the next re-check. A single object monitor is enough: profile switches are
     * rare (user taps), so serialising them costs nothing.
     */
    private final Object profileLock = new Object();

    /**
     * Copy the active profile (engine .so + *.pk3, config/engine.ini, saves/) into a new profile.
     * If no profile is active, the shared engine + files/config + files/saves are copied, so a
     * fresh profile starts from the current working setup instead of an empty engine folder.
     */
    public void duplicateActiveProfile(String newName) {
        String id = sanitizeId(newName);
        if (id.isEmpty()) { status = "Profile name must contain letters or digits"; return; }
        synchronized (profileLock) {
            File base = new File(getFilesDir(), "profiles");
            File dst = new File(base, id);
            if (dst.exists()) { status = "Profile " + id + " already exists"; return; }
            File dstEngine = new File(dst, "engine");   dstEngine.mkdirs();
            File dstConfig = new File(dst, "config");   dstConfig.mkdirs();
            File dstSaves  = new File(dst, "saves");    dstSaves.mkdirs();

            File srcEngine = engineDir();
            copyTree(srcEngine, dstEngine, ".so", ".pk3", ".ipk3", ".pk7");
            copyTree(new File(configDir()), dstConfig, "engine.ini", "launcher-binds.cfg");
            // Copy the ring cfg files too (touch-ring-0..5.cfg), or a duplicated profile loses
            // its command ring and every custom command button fails with "cannot exec".
            File[] rings = new File(configDir()).listFiles();
            if (rings != null) for (File f : rings) {
                String n = f.getName();
                if (n.startsWith("touch-ring-") && n.endsWith(".cfg")) copyFile(f, new File(dstConfig, n));
            }
            copyTree(new File(saveDir()), dstSaves, "*.zds", "*.sav", "*.dsg");
            profilePrefs().edit().putString("active_profile", id).apply();
            status = "Profile " + id + " created (copy of the previous setup)";
            syncEngineFromExternal();
        }
    }

    private void copyTree(File src, File dst, String... names) {
        File[] fs = src == null ? null : src.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName();
            boolean keep = names.length == 0;
            for (String pat : names) {
                if (pat.startsWith("*.")) { if (n.endsWith(pat.substring(1))) keep = true; }
                else if (n.equals(pat)) keep = true;
            }
            if (!keep) continue;
            copyFile(f, new File(dst, n));
        }
    }

    private void copyFile(File src, File dst) {
        try {
            java.io.InputStream in = new java.io.FileInputStream(src);
            try {
                java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
                try { CrashLog.copy(in, out); } finally { out.close(); }
            } finally { in.close(); }
        } catch (Throwable t) { CrashLog.error("copyFile " + src, t); }
    }

    /**
     * Kill a stale :engine process. MUST run before prepareEngineRuntime() copies .so files:
     * the old process may still have the previous liblzdoom.so mmap'd, and replacing the file
     * under that mapping is what produces SIGBUS at a random address. Returns true if a process
     * was killed.
     */
    public boolean killEngineProcess() {
        boolean killed = false;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) for (android.app.ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) {
                if (p.processName != null && p.processName.endsWith(":engine")
                        && p.pid != android.os.Process.myPid()) {
                    android.os.Process.killProcess(p.pid);
                    killed = true;
                }
            }
        } catch (Throwable t) { CrashLog.error("killEngineProcess", t); }
        return killed;
    }


    public void promptDuplicateProfile() {
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(true);
            String base = activeProfile().isEmpty() ? "default" : activeProfile();
            et.setText(base + "-copy");
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Duplicate profile")
                .setMessage("Copies the engine .so + pk3s, engine.ini, launcher-binds.cfg, the touch ring files and the saves into a new profile.")
                .setView(et)
                .setPositiveButton("Duplicate", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { duplicateActiveProfile(et.getText().toString()); }
                })
                .setNegativeButton("Cancel", null).show();
        } });
    }


    // ---------------------------------------------------------------- mod folder (read any dir)
    /**
     * The GAMES tab can scan ANY directory, not just files/wads. The chosen directory is kept in
     * the "dirs" prefs under "mod_dir". Two modes:
     *
     *   - "in place" (mod_dir is set and is NOT files/wads): the IWAD and mods are passed to the
     *     engine by absolute path. Nothing is copied. A 200 MB mod on the SD card costs 200 MB,
     *     not 400 MB.
     *   - "imported" (mod_dir unset, or mod_dir == files/wads): files are copied into
     *     files/wads by the existing importer, and the engine sees the private copy. This is the
     *     old behaviour and is still the default.
     *
     * ACTION_OPEN_DOCUMENT_TREE gives a persistable tree URI; we persist read permission so the
     * folder keeps working across reboots, then store the absolute path. Some providers (e.g. a
     * cloud drive) do not expose an absolute path; those are rejected with a clear status instead
     * of silently falling back to files/wads.
     */
    public static final int REQ_MOD_DIR = 44;

    public String modDir() {
        String v = dirPrefs().getString("mod_dir", "");
        return v == null ? "" : v;
    }

    public boolean modDirInPlace() {
        String v = modDir();
        if (v.isEmpty()) return false;
        File wads = new File(wadDir());
        try { return !new File(v).getCanonicalPath().equals(wads.getCanonicalPath()); }
        catch (Throwable t) { return true; }
    }

    /** Open the system folder picker. The result arrives in onActivityResult(REQ_MOD_DIR). */
    
    private String resolveTreeUriToPath(Uri tree) {
        if (tree == null) return null;
        String docId = null;
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                docId = android.provider.DocumentsContract.getTreeDocumentId(tree);
            } catch (Throwable ignored) {}
        }
        if (docId == null) {
            docId = tree.getPath();
            if (docId != null && docId.startsWith("/tree/")) {
                docId = docId.substring(6);
            }
        }
        if (docId == null) return null;
        docId = Uri.decode(docId);

        if (docId.startsWith("raw:")) {
            String p = docId.substring(4);
            if (new File(p).isDirectory()) return p;
        }
        if (docId.startsWith("/")) {
            if (new File(docId).isDirectory()) return docId;
        }

        int colon = docId.indexOf(':');
        String volume = colon >= 0 ? docId.substring(0, colon) : docId;
        String rel = colon >= 0 ? docId.substring(colon + 1) : "";
        while (rel.startsWith("/")) rel = rel.substring(1);

        java.util.List<String> candidates = new java.util.ArrayList<String>();
        if ("primary".equalsIgnoreCase(volume)) {
            candidates.add("/storage/emulated/0" + (rel.isEmpty() ? "" : "/" + rel));
            candidates.add("/sdcard" + (rel.isEmpty() ? "" : "/" + rel));
        } else {
            candidates.add("/storage/" + volume + (rel.isEmpty() ? "" : "/" + rel));
            candidates.add("/mnt/media_rw/" + volume + (rel.isEmpty() ? "" : "/" + rel));

            if (Build.VERSION.SDK_INT >= 19) {
                File[] extFiles = getExternalFilesDirs(null);
                if (extFiles != null) {
                    for (File ef : extFiles) {
                        if (ef == null) continue;
                        String efp = ef.getAbsolutePath();
                        int vIdx = efp.indexOf(volume);
                        if (vIdx >= 0) {
                            String root = efp.substring(0, vIdx + volume.length());
                            candidates.add(root + (rel.isEmpty() ? "" : "/" + rel));
                        }
                    }
                }
            }
        }

        for (String c : candidates) {
            File f = new File(c);
            if (f.exists() && f.isDirectory() && f.canRead()) {
                return f.getAbsolutePath();
            }
        }
        for (String c : candidates) {
            File f = new File(c);
            if (f.exists() && f.isDirectory()) {
                return f.getAbsolutePath();
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    public void checkAndRequestStoragePermission() {
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, 1001);
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Throwable t) {
                    try {
                        Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                        startActivity(intent);
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    public void promptTypeModDir() {
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(false);
            et.setHint("/storage/emulated/0/Download/Doom");
            String cur = modDir();
            if (!cur.isEmpty()) et.setText(cur);
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Enter Mod Folder Path")
                .setMessage("Type or paste the full path to your folder:")
                .setView(et)
                .setPositiveButton("Set", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String p = et.getText().toString().trim();
                        if (p.isEmpty()) { clearModDir(); return; }
                        File f = new File(p);
                        if (f.isDirectory()) {
                            dirPrefs().edit().putString("mod_dir", f.getAbsolutePath()).apply();
                            status = "Mod folder: " + f.getAbsolutePath() + (modDirInPlace() ? " (use in place)" : " (import mode)");
                        } else {
                            status = "Directory not found: " + p;
                        }
                    }
                })
                .setNeutralButton("Reset to Default", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) { clearModDir(); }
                })
                .setNegativeButton("Cancel", null)
                .show();
        } });
    }

    public void pickModFolder() {
        checkAndRequestStoragePermission();
        runOnUiThread(new Runnable() { public void run() {
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Select Mod Folder")
                .setItems(new String[]{"Open System Folder Picker", "Type / Paste Path Directly", "Grant Storage Permissions"},
                    new android.content.DialogInterface.OnClickListener() {
                        public void onClick(android.content.DialogInterface dialog, int which) {
                            if (which == 0) {
                                try {
                                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                             | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                             | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                                    startActivityForResult(i, REQ_MOD_DIR);
                                } catch (Throwable t) {
                                    CrashLog.error("pickModFolder", t);
                                    status = "No folder picker available: " + t;
                                }
                            } else if (which == 1) {
                                promptTypeModDir();
                            } else {
                                checkAndRequestStoragePermission();
                            }
                        }
                    })
                .setNegativeButton("Cancel", null)
                .show();
        } });
    }

    public void clearModDir() {
        dirPrefs().edit().remove("mod_dir").apply();
        status = "Mod folder reset to files/wads (import mode).";
    }

    /**
     * Absolute paths of the current IWAD and mod selection, when "use in place" is active.
     * Returns "" for both when the selection is imported (the engine then uses the copy).
     * Called from main.cpp via JNI as two separate string calls (no String[] helper there).
     */
    public String iwadPathForEngine() {
        if (!modDirInPlace()) return "";
        return iwadPath();
    }
    public String modPathsForEngine() {
        if (!modDirInPlace()) return "";
        StringBuilder b = new StringBuilder();
        for (String p : modPaths()) { if (b.length() > 0) b.append('\n'); b.append(p); }
        return b.toString();
    }

    // The selection itself is stored by main.cpp in files/profile/selection.txt; the launcher
    // reads it back through these helpers so the two sides cannot disagree about what is selected.
    private String iwadPath() {
        File sel = new File(getFilesDir(), "profile/selection.txt");
        if (!sel.isFile()) return "";
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(sel));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("iwad=")) return line.substring(5).trim();
                }
            } finally { r.close(); }
        } catch (Throwable ignored) { }
        return "";
    }
    private java.util.List<String> modPaths() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        File sel = new File(getFilesDir(), "profile/selection.txt");
        if (!sel.isFile()) return out;
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(sel));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("mod=")) {
                        String p = line.substring(4).trim();
                        if (!p.isEmpty()) out.add(p);
                    }
                }
            } finally { r.close(); }
        } catch (Throwable ignored) { }
        return out;
    }


    /** Mirrors TouchPad's HUD toggle, so the CONTROLS editor can grey extra built-ins. */
    public boolean extraHudShown() {
        return getSharedPreferences("touchpad", MODE_PRIVATE).getBoolean("extra", true);
    }

    // ---------------------------------------------------------------- engine
    private static File firstFile(File... c) { for (File f : c) if (f != null && f.isFile()) return f; return null; }

    /** ELF check: returns null if fine, otherwise a human-readable problem. */
    private String elfProblem(File f) {
        if (f == null || !f.isFile()) return "file missing";
        byte[] h = CrashLog.head(f, 20);
        // Not an ELF -> maybe an IWAD/PWAD/PK3/IPK3; accept if the magic or extension matches.
        if (h.length < 4 || h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F') {
            if (h.length >= 4 && h[0] == 'I' && h[1] == 'W' && h[2] == 'A' && h[3] == 'D') return null;
            if (h.length >= 4 && h[0] == 'P' && h[1] == 'W' && h[2] == 'A' && h[3] == 'D') return null;
            if (h.length >= 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4) return null; // zip / pk3 / ipk3
            if (h.length >= 4 && h[0] == '7' && h[1] == 'z' && (h[2] & 0xFF) == 0xBC && (h[3] & 0xFF) == 0xAF) return null; // 7z / pk7
            String name = f.getName().toLowerCase(Locale.US);
            if (name.endsWith(".pk3") || name.endsWith(".ipk3") || name.endsWith(".pk7") || name.endsWith(".ipk7") || name.endsWith(".wad")) return null;
            return "not a valid file (bad download / empty / wrong format)";
        }
        if (h.length < 20) return "truncated ELF file";
        boolean is64 = h[4] == 2;
        int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
        boolean procIs64 = Build.VERSION.SDK_INT >= 23 ? android.os.Process.is64Bit() : false;
        if (machine != 183 && machine != 40) return "wrong CPU type (machine " + machine + "); need ARM";
        if (is64 && !procIs64) return "this is an ARM64 library but the app runs as 32-bit";
        if (!is64 && procIs64) return "this is an ARM32 library but the app runs as 64-bit (rebuild lzdoom for arm64-v8a)";
        return null;
    }

    /** Result: line0 OK|NO, line1 engine lib, line2 libSDL2.so, line3 resource dir, then a human report. */
    public String resolveEngine() {
        synchronized (profileLock) { return resolveEngineLocked(); }
    }
    private String resolveEngineLocked() {
        syncEngineFromExternal();
        File dir = engineDir();
        File nat = new File(getApplicationInfo().nativeLibraryDir);
        File lib = firstFile(new File(dir, "liblzdoom.so"), new File(dir, "lzdoom.so"), new File(nat, "liblzdoom.so"));
        File sdl = firstFile(new File(dir, "libSDL2.so"), new File(nat, "libSDL2.so"));
        int pk3 = 0;
        File[] all = dir.listFiles();
        if (all != null) for (File f : all) { String n = f.getName().toLowerCase(Locale.US); if (n.endsWith(".pk3") || n.endsWith(".ipk3")) pk3++; }
        StringBuilder rep = new StringBuilder();
        boolean ok = true;
        if (lib == null) { ok = false; rep.append("MISSING  liblzdoom.so (import it below)\n"); }
        else {
            String p = elfProblem(lib);
            if (p != null) { ok = false; rep.append("BAD      ").append(lib.getName()).append(": ").append(p).append('\n'); }
            else rep.append("OK       ").append(lib.getName()).append("  ").append(lib.length() / 1024).append(" KB\n");
        }
        if (sdl == null) { ok = false; rep.append("MISSING  libSDL2.so (SDL 2.30.0, same build as the engine)\n"); }
        else {
            String p = elfProblem(sdl);
            if (p != null) { ok = false; rep.append("BAD      libSDL2.so: ").append(p).append('\n'); }
            else rep.append("OK       libSDL2.so  ").append(sdl.length() / 1024).append(" KB\n");
        }
        if (pk3 == 0) { ok = false; rep.append("MISSING  engine resources (zdoom.pk3 / lzdoom.pk3 ...)\n"); }
        else rep.append("OK       ").append(pk3).append(" resource .pk3 file(s)\n");
        File ext = externalEngineDir();
        if (ext != null) rep.append("drop engine files (liblzdoom.so, libSDL2.so, *.pk3 ...) here, then tap Re-check:\n  ").append(ext.getAbsolutePath()).append('\n');
        rep.append("private folder (used at run time): ").append(dir.getAbsolutePath());
        return (ok ? "OK" : "NO") + "\n" + (lib == null ? "" : lib.getAbsolutePath()) + "\n"
                + (sdl == null ? "" : sdl.getAbsolutePath()) + "\n" + dir.getAbsolutePath() + "\n" + rep;
    }

    /** Copies the internal engine folder to Downloads so the user can access it without root/Termux. */
    public void exportEngine() {
        new Thread(new Runnable() { public void run() {
            File srcDir = engineDir();
            File[] files = srcDir.listFiles();
            if (files == null || files.length == 0) {
                status = "Engine folder is empty. Nothing to export.";
                return;
            }
            int count = 0;
            StringBuilder errors = new StringBuilder();
            for (File f : files) {
                if (!f.isFile()) continue;
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName());
                        v.put(MediaStore.MediaColumns.MIME_TYPE, "*/*"); // generic
                        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/zdoom_engine");
                        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                        if (uri != null) {
                            OutputStream out = getContentResolver().openOutputStream(uri);
                            InputStream in = new FileInputStream(f);
                            CrashLog.copy(in, out);
                            in.close(); out.close();
                            count++;
                        }
                    } else {
                        // fallback for older Android: external app folder
                        File destDir = new File(getExternalFilesDir(null), "zdoom_engine_export");
                        destDir.mkdirs();
                        File dest = new File(destDir, f.getName());
                        InputStream in = new FileInputStream(f);
                        OutputStream out = new FileOutputStream(dest);
                        CrashLog.copy(in, out);
                        in.close(); out.close();
                        count++;
                    }
                } catch (Throwable t) {
                    errors.append(f.getName()).append(": ").append(t.getMessage()).append("; ");
                }
            }
            status = "Exported " + count + " files to Downloads/zdoom_engine" + (errors.length() > 0 ? " (errors: " + errors + ")" : "");
        }}, "export-engine").start();
    }

public void startEngine(final String libIn, final String sdlIn, final String[] args) {
    // Kill a stale :engine process FIRST. prepareEngineRuntime() replaces .so files with
    // rename(); replacing a file that a live process still has mmap'd is what produces SIGBUS
    // at a random address on the next start. The kill must happen before the copy, not after.
    killEngineProcess();
    // Resolve the runtime copies ONCE, before the :engine process is re-created, so the intent carries
    // paths that EngineHostActivity can System.load() without re-syncing (three folder copies that
    // could disagree was the root cause of "rebuilt engine, APK still old").
    final String[] rt = prepareEngineRuntime();
    final String lib = rt[0].isEmpty() ? libIn : rt[0];
    final String sdl = rt[1].isEmpty() ? sdlIn : rt[1];
    // LZDoom aborts before its console exists if -iwad points at a missing/invalid WAD, ...
        for (int i = 0; i + 1 < args.length; i++) {
            if ("-iwad".equals(args[i])) {
                File iwad = new File(args[i + 1]);
                String p = elfProblem(iwad);
                if (p != null) {
                    CrashLog.append("refusing to start: IWAD " + iwad + " -> " + p);
                    status = "IWAD problem: " + iwad.getName() + " (" + p + ")";
                    return;
                }
                break;
            }
        }
        runOnUiThread(new Runnable() { public void run() {
            try {
                CrashLog.append("launching engine: " + lib + " args=" + java.util.Arrays.toString(args));
                Intent i = new Intent(LauncherActivity.this, EngineHostActivity.class);
                i.putExtra("lib", lib).putExtra("sdl", sdl).putExtra("args", args);
                startActivity(i);
            } catch (Throwable t) { CrashLog.error("startEngine", t); status = "Could not start the engine: " + t; }
        }});
    }


    // ---------------------------------------------------------------- profiles
    // A profile is a named (engine library, mod list, config dir, save dir, engine args).
    // The engine + SDL2 + pk3s are resolved per profile, so two profiles can use DIFFERENT
    // engine builds. Layout: filesDir/profiles/<id>/profile.json-like text; one active id in
    // SharedPreferences "dirs" under key "active_profile".
    private android.content.SharedPreferences profilePrefs() { return getSharedPreferences("dirs", MODE_PRIVATE); }

    private static String sanitizeId(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < 48; i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-') b.append(c);
        }
        return b.toString();
    }

    /** Directory that holds the active profile's engine files (liblzdoom.so, libSDL2.so, *.pk3). */
    public String profileEngineDir() {
        String id = profilePrefs().getString("active_profile", "");
        if (id == null || id.isEmpty()) return engineDir().getAbsolutePath();
        File d = new File(new File(getFilesDir(), "profiles"), id + "/engine");
        d.mkdirs();
        return d.getAbsolutePath();
    }

    /** Newline-joined profile ids; main.cpp's JNI helper can only return strings. */
    public String listProfilesJoined() {
        StringBuilder b = new StringBuilder();
        for (String s : listProfiles()) { if (b.length() > 0) b.append('\n'); b.append(s); }
        return b.toString();
    }
    public String[] listProfiles() {
        File base = new File(getFilesDir(), "profiles");
        File[] dirs = base.listFiles();
        if (dirs == null) return new String[0];
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (File d : dirs) if (d.isDirectory()) out.add(d.getName());
        java.util.Collections.sort(out);
        return out.toArray(new String[0]);
    }

    public String activeProfile() {
        String id = profilePrefs().getString("active_profile", "");
        return id == null ? "" : id;
    }

    /** Create (or switch to) a profile. Copies the current engine folder so the new profile works immediately. */
    public void setActiveProfile(String name) {
        String id = sanitizeId(name);
        if (id.isEmpty()) { status = "Profile name must contain letters or digits"; return; }
        synchronized (profileLock) {
        File dir = new File(new File(getFilesDir(), "profiles"), id + "/engine");
        dir.mkdirs();
        // First use: seed it from the shared engine folder so it does not start empty.
        if (dir.listFiles() == null || dir.listFiles().length == 0) {
            File[] src = engineDir().listFiles();
            if (src != null) for (File f : src) {
                if (!f.isFile() || !f.getName().endsWith(".so") && !f.getName().endsWith(".pk3")) continue;
                try {
                    InputStream in = new FileInputStream(f);
                    try { FileOutputStream out = new FileOutputStream(new File(dir, f.getName()));
                          try { CrashLog.copy(in, out); } finally { out.close(); } } finally { in.close(); }
                } catch (Throwable t) { CrashLog.error("seed profile " + f, t); }
            }
        }
        profilePrefs().edit().putString("active_profile", id).apply();
        status = "Profile: " + id;
        syncEngineFromExternal();
        } // profileLock
    }

    /** Rename the active profile. */
    public void renameActiveProfile(String newName) {
        String oldId = activeProfile();
        String id = sanitizeId(newName);
        if (oldId.isEmpty() || id.isEmpty() || id.equals(oldId)) return;
        synchronized (profileLock) {
        File base = new File(getFilesDir(), "profiles");
        File oldDir = new File(base, oldId), newDir = new File(base, id);
        if (newDir.exists()) { status = "Rename failed: " + id + " already exists"; return; }
        if (!oldDir.renameTo(newDir)) { status = "Rename failed"; return; }
        profilePrefs().edit().putString("active_profile", id).apply();
        status = "Profile renamed to " + id;
        } // profileLock
    }

    /** Delete the active profile (engine folder included) and fall back to the shared engine folder. */
    public void deleteActiveProfile() {
        String id = activeProfile();
        if (id.isEmpty()) { status = "No profile to delete."; return; }
        synchronized (profileLock) {
        deleteRecursive(new File(new File(getFilesDir(), "profiles"), id));
        profilePrefs().edit().remove("active_profile").apply();
        status = "Profile " + id + " deleted; using the shared engine folder.";
        } // profileLock
    }

    private static void deleteRecursive(File f) {
        if (f == null) return;
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteRecursive(x);
        f.delete();
    }

    /** Override the engine folder for the ACTIVE profile (used by resolveEngine/prepareEngineRuntime). */
    private File engineDirForProfile() {
        String ov = engineOverride();
        if (!ov.isEmpty()) return new File(ov);
        String id = activeProfile();
        if (id.isEmpty()) { File d = new File(getFilesDir(), "engine"); d.mkdirs(); return d; }
        File d = new File(new File(getFilesDir(), "profiles"), id + "/engine");
        d.mkdirs();
        return d;
    }

    // ---------------------------------------------------------------- file import
    public void pickFiles(final int mode) {
        runOnUiThread(new Runnable() { public void run() {
            try {
                pickMode = mode;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(i, mode == 0 ? REQ_WADS : mode == 5 ? REQ_DIR : REQ_ENGINE);
            } catch (Throwable t) { CrashLog.error("pickFiles", t); status = "No file picker available: " + t; }
        }});
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_MOD_DIR) {
            if (res != RESULT_OK || data == null || data.getData() == null) { status = "Folder not changed."; return; }
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable t) { CrashLog.error("takePersistableUriPermission", t); }

            String abs = resolveTreeUriToPath(tree);

            if (abs == null) {
                status = "Could not resolve folder path. Please use 'Type / Paste Path Directly'.";
                return;
            }

            File test = new File(abs);
            if (!test.exists()) {
                status = "Folder does not exist: " + abs;
                return;
            }

            if (!test.canRead()) {
                checkAndRequestStoragePermission();
                status = "Permission needed for: " + abs + "\nPlease allow 'All files access' in Android Settings.";
                return;
            }

            dirPrefs().edit().putString("mod_dir", abs).apply();
            status = "Mod folder: " + abs + (modDirInPlace() ? " (use in place)" : " (import mode)");
            return;
        }
        if ((req != REQ_WADS && req != REQ_ENGINE && req != REQ_DIR) || res != RESULT_OK || data == null) return;
        final List<Uri> uris = new ArrayList<Uri>();
        ClipData cd = data.getClipData();
        if (cd != null) for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        final boolean engine = req == REQ_ENGINE;
        final File dest = req == REQ_DIR ? importDir : null;
        status = "Importing " + uris.size() + " file(s)...";
        new Thread(new Runnable() { public void run() {
            int ok = 0; StringBuilder err = new StringBuilder();
            for (Uri u : uris) {
                try { importOne(u, engine, dest); ok++; }
                catch (Throwable t) { CrashLog.error("import " + u, t); err.append(' ').append(t.getMessage()); }
            }
            status = "Imported " + ok + "/" + uris.size() + (err.length() > 0 ? " -" + err : "");
        }}, "import").start();
    }

    private String displayName(Uri u) {
        Cursor c = null;
        try {
            c = getContentResolver().query(u, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Throwable ignored) { } finally { if (c != null) c.close(); }
        String s = u.getLastPathSegment();
        return s == null ? "imported_file" : s.substring(s.lastIndexOf('/') + 1);
    }

    private void importOne(Uri u, boolean engine, File destDir) throws IOException {
        String raw = displayName(u).replace('\\', '/');
        String name = raw.substring(raw.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (name.isEmpty()) throw new IOException("Invalid filename");
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.US) : "";
        
        File dir;
        if (engine) {
            if (ext.equals("so")) {
                String l = name.toLowerCase(Locale.US);
                // Auto-rename the main libraries so the engine finds them
                if (l.contains("sdl2")) name = "libSDL2.so";
                else if (l.contains("lzdoom") || l.contains("gzdoom") || l.contains("uzdoom")) name = "liblzdoom.so";
                else {
                    // Strip version numbers (e.g., libGLESv1_CM.so.1 -> libGLESv1_CM.so)
                    // so Android's linker can find them
                    name = name.replaceAll("\\.so\\.[0-9]+$", ".so");
                }
            }
            File extDir = externalEngineDir();
            dir = extDir != null ? extDir : engineDir();     // visible under Android/data/<pkg>/files/engine, synced to private storage
        } else {
            dir = destDir != null ? destDir : new File(wadDir());
            dir.mkdirs();
        }
        
        File target = new File(dir, name);
        File tmp = new File(dir, "." + name + ".part");
        InputStream in = getContentResolver().openInputStream(u);
        if (in == null) throw new IOException("cannot open " + name);
        long total = 0;
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[64 * 1024]; int n;
                while ((n = in.read(buf)) >= 0) { 
                    total += n; 
                    if (total > MAX_BYTES) throw new IOException(name + " is over 2 GiB"); 
                    out.write(buf, 0, n); 
                }
            } finally { out.close(); }
        } finally { in.close(); }
        if (target.exists() && !target.delete()) throw new IOException("cannot replace " + name);
        if (!tmp.renameTo(target)) throw new IOException("cannot save " + name);
        if (engine && name.endsWith(".so")) target.setReadable(true, false);
        if (engine) syncEngineFromExternal();
        if (engine) {
            // Warn early if the engine will need a shared runtime that was never imported.
            String l = name.toLowerCase(Locale.US);
            if (l.equals("liblzdoom.so")) status = "Imported engine lib. Remember libSDL2.so, libc++_shared.so, zdoom.pk3.";
        }
    }
    
    public void deleteEngineFile(String name) {
        boolean ok = false;
        File f = new File(engineDir(), name);
        if (f.exists() && f.delete()) ok = true;
        // also remove the user-visible copies, otherwise they would be copied back on the next check
        for (File dir : new File[] { externalEngineDir(), externalRoot() }) {
            File[] fs = dir == null ? null : dir.listFiles();
            if (fs != null) for (File e : fs) if (e.isFile() && mapEngineName(e.getName()).equals(name) && e.delete()) ok = true;
        }
        status = ok ? "Deleted " + name : "Could not delete " + name;
    }

    public void exportFile(String name) {
        File f = new File(engineDir(), name);
        if (!f.exists()) { status = "File not found: " + name; return; }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "*/*");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/zdoom_engine");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    InputStream in = new FileInputStream(f);
                    CrashLog.copy(in, out);
                    in.close(); out.close();
                    status = "Exported " + name + " to Downloads";
                    return;
                }
            }
            File destDir = new File(getExternalFilesDir(null), "zdoom_engine_export");
            destDir.mkdirs();
            File dest = new File(destDir, name);
            InputStream in = new FileInputStream(f);
            OutputStream out = new FileOutputStream(dest);
            CrashLog.copy(in, out);
            in.close(); out.close();
            status = "Exported to " + dest.getAbsolutePath();
        } catch (Throwable t) {
            status = "Export failed: " + t.getMessage();
        }
    }

    /** Message from the last background action (import etc.); returned once, then cleared. */
    // ---------------------------------------------------------------- config / save folders (changeable)
    // Default root: /storage/emulated/0/Android/data/<package>/files/  (getExternalFilesDir)
    private android.content.SharedPreferences dirPrefs() { return getSharedPreferences("dirs", MODE_PRIVATE); }
    private File defaultRoot() {
        File d = getExternalFilesDir(null);
        if (d == null) d = getFilesDir();
        d.mkdirs();
        return d;
    }

    // ---------------------------------------------------------------- per-profile dirs + engine override
    /**
     * The active profile changes the DEFAULT config/save dirs, so two engine builds get two
     * engine.ini files. A user-set custom folder (config_dir / save_dir in "dirs" prefs) still
     * wins: those prefs are global and intentionally not per profile -- moving the save folder
     * to the SD card is a launcher-wide decision, not a per-engine one.
     */
    private File profileRoot() {
        String id = activeProfile();
        if (id.isEmpty()) return getFilesDir();
        File d = new File(new File(getFilesDir(), "profiles"), id);
        d.mkdirs();
        return d;
    }

    /**
     * Engine folder override: if "engine_override" is set in the "dirs" prefs, use it instead of
     * the profile's engine folder. This lets the ENGINE tab manage the visible
     * Android/data/<pkg>/files/engine folder even while a profile is active, and lets a profile
     * point at an engine folder shipped with a modpack.
     */
    public String engineOverride() {
        String v = dirPrefs().getString("engine_override", "");
        if (v == null) return "";
        v = v.trim();
        if (v.isEmpty()) return "";
        File f = new File(v);
        return (f.isDirectory() && f.canRead()) ? f.getAbsolutePath() : "";
    }

    public void setEngineOverride(String path) {
        if (path == null) path = "";
        path = path.trim();
        if (path.isEmpty()) {
            dirPrefs().edit().remove("engine_override").apply();
            status = "Engine folder override cleared (using the profile's engine folder).";
            return;
        }
        File f = new File(path);
        f.mkdirs();
        if (!(f.isDirectory() && f.canRead())) {
            status = "Cannot read " + path + " - override not set.";
            return;
        }
        dirPrefs().edit().putString("engine_override", f.getAbsolutePath()).apply();
        status = "Engine folder override: " + f.getAbsolutePath();
        syncEngineFromExternal();
    }

    /** Delete the active profile's engine.ini (and the shared one if no profile is active). */
    public void resetProfileIni() {
        File[] targets = new File[] {
            new File(getFilesDir(), "config/engine.ini"),
            new File(profileRoot(), "config/engine.ini"),
            new File(configDir(), "engine.ini")
        };
        int n = 0;
        for (File f : targets) if (f.isFile() && f.delete()) n++;
        status = n > 0 ? ("Deleted " + n + " engine.ini file(s); recreated on next PLAY.")
                       : "No engine.ini found (it is created on the next PLAY).";
    }

    public String defaultConfigDir() { return new File(profileRoot(), "config").getAbsolutePath(); }
    public String defaultSaveDir() { return new File(profileRoot(), "saves").getAbsolutePath(); }
    private String usableDir(String key, String def) {
        String v = dirPrefs().getString(key, "");
        if (v == null || v.trim().isEmpty()) return def;
        File f = new File(v.trim());
        f.mkdirs();
        return (f.isDirectory() && f.canWrite()) ? f.getAbsolutePath() : def;   // unwritable custom folder -> default
    }
    public String configDir() { return usableDir("config_dir", defaultConfigDir()); }
    public String saveDir() { return usableDir("save_dir", defaultSaveDir()); }
    /** True if a custom folder is set but cannot be used (so the default is in effect). */
    public boolean dirFallback() {
        for (String k : new String[] { "config_dir", "save_dir" }) {
            String v = dirPrefs().getString(k, "");
            if (v != null && !v.trim().isEmpty()) { File f = new File(v.trim()); f.mkdirs(); if (!(f.isDirectory() && f.canWrite())) return true; }
        }
        return false;
    }
    public void resetDir(String key) {
        dirPrefs().edit().remove(key).apply();
        status = ("config_dir".equals(key) ? "Config folder" : "Save folder") + " reset to default";
    }
    public void editDir(final String key) {
        runOnUiThread(new Runnable() { public void run() {
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(false);
            et.setText("config_dir".equals(key) ? configDir() : saveDir());
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("config_dir".equals(key) ? "Config folder (engine.ini)" : "Save folder")
                .setView(et)
                .setPositiveButton("OK", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface dlg, int w) {
                        String v = et.getText().toString().trim();
                        if (v.isEmpty()) { resetDir(key); return; }
                        File f = new File(v); f.mkdirs();
                        if (f.isDirectory() && f.canWrite()) {
                            dirPrefs().edit().putString(key, f.getAbsolutePath()).apply();
                            status = ("config_dir".equals(key) ? "Config folder: " : "Save folder: ") + f.getAbsolutePath();
                        } else {
                            status = "Cannot write to " + v + " - kept the previous folder (folders outside Android/data need 'All files access').";
                        }
                    }
                })
                .setNeutralButton("Default", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface dlg, int w) { resetDir(key); }
                })
                .setNegativeButton("Cancel", null)
                .show();
        } });
    }

    // ---------------------------------------------------------------- file manager helpers (FILES tab)
    /** Folder the next "Import here" (pickFiles(5)) copies into. */
    public void setImportDir(String path) { importDir = new File(path); }

    /** Delete a file shown in the ENGINE folder: the visible copy and the private run-time copy. */
    public void deleteFromEngineFolder(String fileName) {
        boolean ok = false;
        for (File dir : new File[] { externalEngineDir(), externalRoot() }) {
            File f = dir == null ? null : new File(dir, fileName);
            if (f != null && f.isFile() && f.delete()) ok = true;
        }
        File p = new File(engineDir(), mapEngineName(fileName));
        if (p.isFile() && p.delete()) ok = true;
        status = ok ? "Deleted " + fileName : "Could not delete " + fileName;
    }

    /** Rename dialog for any file the app owns (path comes from the FILES tab). */
    public void renameFile(final String path) {
        runOnUiThread(new Runnable() { public void run() {
            final File src = new File(path);
            final android.widget.EditText et = new android.widget.EditText(LauncherActivity.this);
            et.setSingleLine(true);
            et.setText(src.getName());
            new android.app.AlertDialog.Builder(LauncherActivity.this)
                .setTitle("Rename")
                .setView(et)
                .setPositiveButton("OK", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface dlg, int w) {
                        String n = et.getText().toString().trim().replace('/', '_');
                        if (n.isEmpty() || n.equals(src.getName())) return;
                        File dst = new File(src.getParentFile(), n);
                        if (dst.exists()) status = "A file named " + n + " already exists";
                        else status = src.renameTo(dst) ? "Renamed to " + n : "Rename failed";
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        } });
    }

    /** Copies engine-log.txt to Downloads (API 29+) or the app folder. Returns a message for the UI. */
    public String exportEngineLog() {
        File f = CrashLog.engineLogFile(this);
        if (!f.isFile() || f.length() == 0) return "Engine log is empty - nothing to export.";
        String name = "zdoom-raylib-engine-log-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new java.util.Date()) + ".txt";
        try {
            InputStream in = new FileInputStream(f);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new IOException("MediaStore refused the file");
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    try { CrashLog.copy(in, out); } finally { out.close(); }
                    return "Saved to Downloads/" + name;
                }
                File dir = getExternalFilesDir(null); if (dir == null) dir = getFilesDir();
                File dst = new File(dir, name);
                FileOutputStream out = new FileOutputStream(dst);
                try { CrashLog.copy(in, out); } finally { out.close(); }
                return "Saved to " + dst.getAbsolutePath();
            } finally { in.close(); }
        } catch (Throwable t) { CrashLog.error("export engine log", t); return "Export failed: " + t.getMessage(); }
    }

    public void captureLog() { new Thread(new Runnable() { public void run() { CrashLog.captureAll(); CrashLog.appendEngineLogTail(LauncherActivity.this, 8000); status = "Engine log captured - see CRASH LOG (scroll to the bottom)."; } }).start(); }
    public String takeStatus() { String s = status; status = null; return s; }

    // ---------------------------------------------------------------- crash log (called from the UI)
    public String readLog() { return CrashLog.read(30 * 1024); }
    public boolean hasLog() { return CrashLog.hasLog(); }
    public String logStamp() { return CrashLog.stamp2(); }
    public void clearLog() { CrashLog.clear(); }
    public String exportLog() { return CrashLog.exportToDownloads(this); }
    public void shareLog() {
        runOnUiThread(new Runnable() { public void run() {
            try { startActivity(CrashLog.shareIntent(LauncherActivity.this)); } catch (Throwable t) { status = "Share failed: " + t; }
        }});
    }
}
