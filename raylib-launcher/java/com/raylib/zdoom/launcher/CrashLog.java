package com.raylib.zdoom.launcher;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * One crash log for the whole app (launcher + :engine process), in a place the app is allowed to write:
 * getExternalFilesDir() (falls back to getFilesDir()). The old code hardcoded
 * /storage/emulated/0/Android/data/..., which native code cannot create on Android 11+, so no file was ever written.
 * Getting the file out: exportToDownloads() (MediaStore, no permission) and share() (text share sheet).
 */
public final class CrashLog {
    private static final long MAX_BYTES = 400 * 1024;
    private static File file;
    private static boolean installed;

    private CrashLog() {}

    public static synchronized void install(Context ctx, String tag) {
        if (installed) return;
        installed = true;
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null || !(dir.isDirectory() || dir.mkdirs()) || !dir.canWrite()) dir = ctx.getFilesDir();
        file = new File(dir, "crash.log");
        // A tiny side file records the wall-clock time of the last native crash, so the
        // launcher's collectEngineDeath() does not have to trust crash.log's mtime (which
        // any later append() moves forward).
        File marker = new File(dir, ".last_crash");
        if (!marker.exists()) { try { marker.createNewFile(); } catch (Throwable ignored) { } }
        append("--- " + tag + " process started " + stamp() + " ---");

        try {
            System.loadLibrary("crashlog");
            nativeInstall(file.getAbsolutePath(), tag);
        } catch (Throwable t) {
            append("native crash handler unavailable: " + t);
        }

        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        final String ftag = tag;
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                append("=== JAVA CRASH (" + ftag + ", thread " + t.getName() + ") " + stamp() + " ===\n" + stack(e));
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    private static native void nativeInstall(String path, String tag);
    /** null = library loads and exports sym; otherwise the exact dlopen/dlsym error. */
    public static native String nativeProbe(String path, String sym);
    private static native boolean nativeRedirectStdio(String path);

    /** File that receives everything the engine prints (its console). Next to crash.log. */
    public static File engineLogFile(Context ctx) {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null || !(dir.isDirectory() || dir.mkdirs()) || !dir.canWrite()) dir = ctx.getFilesDir();
        return new File(dir, "engine-log.txt");
    }

    /** Engine process only: send stdout/stderr (the engine console) to engine-log.txt. Call before loading the engine. */
    public static void redirectEngineStdio(Context ctx) {
        try {
            File f = engineLogFile(ctx);
            if (nativeRedirectStdio(f.getAbsolutePath())) append("engine console -> " + f.getAbsolutePath());
            else append("could not redirect engine console to " + f);
        } catch (Throwable t) { append("engine console redirect unavailable: " + t); }
    }

    /** Copies the last part of engine-log.txt into crash.log so the CRASH LOG tab shows the engine's own message. */
    public static void appendEngineLogTail(Context ctx, int maxBytes) {
        try {
            File f = engineLogFile(ctx);
            if (!f.isFile() || f.length() == 0) { append("engine-log.txt is empty: the engine printed nothing (it never reached its console)"); return; }
            long len = f.length(), skip = Math.max(0, len - maxBytes);
            java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r");
            byte[] b = new byte[(int) (len - skip)];
            try { r.seek(skip); r.readFully(b); } finally { r.close(); }
            append("--- engine console (last " + b.length + " bytes of " + f.getName() + ") ---\n" + new String(b, "UTF-8") + "\n--- end engine console ---");
        } catch (Throwable t) { append("could not read engine-log.txt: " + t); }
    }

    /** Cheap change detector for the launcher UI (the log is written by another process). */
    public static String stamp2() { return file == null ? "" : file.length() + ":" + file.lastModified(); }

    /**
     * Appends this process's own recent logcat lines (an app may read its own log without READ_LOGS).
     * SDL reports "Couldn't load library" / "Couldn't find function SDL_main" ONLY there.
     */
    public static void appendLogcat(String why) {
        final StringBuilder sb = new StringBuilder("=== " + why + " - logcat of the engine process ===\n");
        final String pid = " " + android.os.Process.myPid() + " ";
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                Process p = new ProcessBuilder("logcat", "-d", "-t", "1500", "-v", "threadtime").redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()), 1 << 16);
                java.util.ArrayList<String> keep = new java.util.ArrayList<String>();
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.contains(pid)) continue;
                    if (line.contains(" E ") || line.contains(" F ") || line.contains(" W ") || line.contains("SDL")
                            || line.contains("linker") || line.contains("dlopen") || line.contains("DEBUG")) keep.add(line);
                }
                int from = Math.max(0, keep.size() - 70);
                for (int i = from; i < keep.size(); i++) sb.append(keep.get(i)).append('\n');
                p.destroy();
            } catch (Throwable e) { sb.append("(logcat unavailable: ").append(e).append(")\n"); }
        }}, "logcat-dump");
        t.start();
        try { t.join(3000); } catch (InterruptedException ignored) { }
        append(sb.toString());
    }

    /** Manual capture: last ~160 logcat lines of this app (all processes, so the :engine process is included). */
    public static void captureAll() {
        final StringBuilder sb = new StringBuilder("=== manual capture - logcat of this app ===\n");
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                Process p = new ProcessBuilder("logcat", "-d", "-t", "4000", "-v", "threadtime").redirectErrorStream(true).start();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()), 1 << 16);
                java.util.ArrayList<String> keep = new java.util.ArrayList<String>();
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.contains("chatty") || line.contains("Choreographer") || line.contains("OpenGLRenderer")) continue;
                    keep.add(line);
                }
                for (int i = Math.max(0, keep.size() - 160); i < keep.size(); i++) sb.append(keep.get(i)).append('\n');
                p.destroy();
            } catch (Throwable e) { sb.append("(logcat unavailable: ").append(e).append(")\n"); }
        }}, "logcat-capture");
        t.start();
        try { t.join(4000); } catch (InterruptedException ignored) { }
        append(sb.toString());
    }

    public static File file() { return file; }
    /** Time (ms) of the last native crash, or 0 if unknown. */
    public static long lastCrashMs() {
        if (file == null) return 0;
        File m = new File(file.getParentFile(), ".last_crash");
        return m.isFile() ? m.lastModified() : 0;
    }

    public static synchronized void append(String text) {
        if (file == null) return;
        try {
            if (file.length() > MAX_BYTES) file.delete();
            FileOutputStream out = new FileOutputStream(file, true);
            try { out.write((text + "\n").getBytes("UTF-8")); } finally { out.close(); }
        } catch (Throwable ignored) { }
    }

    public static void error(String what, Throwable t) { append("ERROR: " + what + "\n" + stack(t)); }

    public static String stack(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static String stamp() { return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()); }

    // ---- engine process marker: tells the launcher the engine ended without a clean shutdown ----------------

    private static File marker(Context c) { return new File(c.getFilesDir(), "engine.running"); }

    public static void engineStarted(Context c) {
        try {
            File m = marker(c);
            m.delete();
            m.createNewFile();
            m.setLastModified(System.currentTimeMillis());   // start time, used to tell an early crash from a late one
        } catch (Throwable ignored) { }
    }

    public static void engineStopped(Context c) { marker(c).delete(); }

    /** Launcher start: if the engine never reported a clean stop, attach this app's recent logcat lines. */
    public static void collectEngineDeath(Context c) {
        File m = marker(c);
        if (!m.exists()) return;
        long started = m.lastModified();
        m.delete();
        // The native handler wrote crash.log at the moment of the crash, so its mtime is the crash time. A crash within
        // 15 s of the start is the engine's own startup (config load), not game play: ask the launcher to start the
        // next run with a clean engine.ini (see buildArgs() in main.cpp). The old ini is kept as engine.ini.bad.
        try {
            long ended = lastCrashMs();
            if (ended == 0 && file != null && file.isFile()) ended = file.lastModified();
            if (started > 0 && ended >= started && ended - started < 15000) {
                new File(c.getFilesDir(), "engine.badconfig").createNewFile();
                append("early engine crash (" + (ended - started) / 1000.0 + " s after start): engine.ini will be reset on the next PLAY");
            }
        } catch (Throwable ignored) { }
        // On Android 10+ a normal app cannot read logcat (needs READ_LOGS). The engine's own
        // crash.log already contains everything the native handler captured, so just note the marker.
        append("=== ENGINE PROCESS ENDED WITHOUT CLEAN SHUTDOWN (see crash.log above) ===");
        // A native crash skips EngineHostActivity.onDestroy, so the engine's own console never reached crash.log.
        // It holds the real reason (fatal error, missing file, GL init failure) that happened just before the crash.
        appendEngineLogTail(c, 8000);
    }

    // ---- reading / exporting --------------------------------------------------------------------------------

    public static synchronized String read(int maxBytes) {
        if (file == null || !file.isFile() || file.length() == 0) return "";
        try {
            RandomAccessFile f = new RandomAccessFile(file, "r");
            try {
                long len = f.length();
                long start = Math.max(0, len - maxBytes);
                byte[] b = new byte[(int) (len - start)];
                f.seek(start);
                f.readFully(b);
                return new String(b, "UTF-8");
            } finally { f.close(); }
        } catch (Throwable t) { return "(could not read log: " + t + ")"; }
    }

    public static boolean hasLog() { return file != null && file.isFile() && file.length() > 0; }

    public static void clear() { if (file != null) file.delete(); }

    private static String report(Context c) {
        String ver = "?";
        try { ver = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; } catch (Throwable ignored) { }
        String abis = "";
        for (String a : Build.SUPPORTED_ABIS) abis += a + " ";
        return "ZDoom Raylib Launcher " + ver + "\n" + Build.MANUFACTURER + " " + Build.MODEL
                + ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), ABIs: " + abis.trim()
                + "\nlog file: " + (file == null ? "?" : file.getAbsolutePath()) + "\n\n" + read(300 * 1024);
    }

    /** Save the log to the public Download folder (visible in any file manager). Returns a status line. */
    public static String exportToDownloads(Context c) {
        if (!hasLog()) return "Crash log is empty - nothing to export.";
        String name = "zdoom-raylib-crash-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
        byte[] data;
        try { data = report(c).getBytes("UTF-8"); } catch (Throwable t) { return "Export failed: " + t; }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IllegalStateException("MediaStore refused the file");
                OutputStream out = c.getContentResolver().openOutputStream(uri);
                try { out.write(data); } finally { out.close(); }
                return "Saved to Downloads/" + name;
            } else {
                // API 26-28 needs a runtime storage permission for Downloads; use the app folder + share instead.
                File dir = c.getExternalFilesDir(null);
                if (dir == null) dir = c.getFilesDir();
                File out = new File(dir, name);
                FileOutputStream fo = new FileOutputStream(out);
                try { fo.write(data); } finally { fo.close(); }
                return "Saved to " + out.getAbsolutePath() + " (use Share to send it)";
            }
        } catch (Throwable t) {
            error("export to Downloads", t);
            return "Export failed (" + t.getClass().getSimpleName() + "). Use Share instead.";
        }
    }

    /** Opens the Android share sheet with the (trimmed) log text; works without any file permission. */
    public static Intent shareIntent(Context c) {
        String text = report(c);
        if (text.length() > 90000) text = text.substring(text.length() - 90000);
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_SUBJECT, "ZDoom Raylib crash log");
        i.putExtra(Intent.EXTRA_TEXT, text);
        return Intent.createChooser(i, "Share crash log");
    }

    static void copy(InputStream in, OutputStream out) throws java.io.IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
    }

    static byte[] head(File f, int n) {
        byte[] b = new byte[n];
        try {
            FileInputStream in = new FileInputStream(f);
            try { int r = in.read(b); if (r < n) { byte[] c = new byte[Math.max(r, 0)]; System.arraycopy(b, 0, c, 0, c.length); return c; } }
            finally { in.close(); }
        } catch (Throwable ignored) { return new byte[0]; }
        return b;
    }
}
