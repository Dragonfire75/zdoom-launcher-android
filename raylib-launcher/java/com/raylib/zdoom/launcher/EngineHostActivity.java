package com.raylib.zdoom.launcher;

import android.os.Bundle;
import android.view.ViewGroup;

import org.libsdl.app.SDLActivity;

import java.io.File;

/** Runs liblzdoom.so through SDL2's Java glue. Lives in its own process (:engine) so an engine crash never kills the launcher. */
public class EngineHostActivity extends SDLActivity {
    private String lib, sdl;
    private long startedAt;
    private String mainFunc = "SDL_main";

    @Override protected void onCreate(Bundle b) {
        CrashLog.install(this, "engine");
        CrashLog.redirectEngineStdio(this);   // engine console -> engine-log.txt (Android discards stdout otherwise)
        CrashLog.engineStarted(this);
        startedAt = android.os.SystemClock.elapsedRealtime();
        lib = getIntent().getStringExtra("lib");
        sdl = getIntent().getStringExtra("sdl");
        super.onCreate(b);
        if (!SDLActivity.mBrokenLibraries) {
            TouchPad pad = new TouchPad(this);
            // Do NOT requestFocus(): it steals focus from SDL's SurfaceView, which stops key/mouse
            // delivery and can blank the surface on some devices. onTouchEvent already returns true.
            pad.setFocusable(false);
            addContentView(pad, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    @Override public void loadLibraries() {
        try {
            if (lib == null || !new File(lib).isFile()) throw new IllegalStateException("engine library not found: " + lib);
            if (sdl == null || !new File(sdl).isFile()) throw new IllegalStateException("libSDL2.so not found: " + sdl);
            
            // `lib` and `sdl` are the runtime paths produced by LauncherActivity.prepareEngineRuntime();
            // derive runtimeDir from them instead of re-deriving from getFilesDir(), so the two
            // activities cannot disagree about where the engine lives.
            File engineDir = new File(lib).getParentFile();
            File runtimeDir = engineDir != null ? engineDir : new File(getFilesDir(), "engine_runtime");
            runtimeDir.mkdirs();

if (engineDir != null && engineDir.isDirectory()) {
    File[] srcFiles = engineDir.listFiles();
    if (srcFiles != null) {
        for (File sf : srcFiles) {
            if (!sf.isFile() || !sf.getName().endsWith(".so")) continue;
            File cached = new File(runtimeDir, sf.getName());
            boolean reuse = cached.isFile()
                    && cached.length() == sf.length()
                    && cached.lastModified() == sf.lastModified()
                    && java.util.Arrays.equals(CrashLog.head(cached, 64), CrashLog.head(sf, 64));
            if (reuse) continue;

            // Never truncate a file that a previous run may still have mmap'd.
            // Write to a fresh temp name, fsync, then rename over the old one.
            File tmp = new File(runtimeDir, "." + sf.getName() + "." + System.nanoTime() + ".part");
            java.io.InputStream in = new java.io.FileInputStream(sf);
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                CrashLog.copy(in, out);
                out.getFD().sync();
            } finally { in.close(); out.close(); }
            if (cached.exists() && !cached.delete())
                throw new java.io.IOException("cannot replace " + cached);
            if (!tmp.renameTo(cached))
                throw new java.io.IOException("rename " + tmp + " -> " + cached);
            cached.setReadable(true, false);
        }
    }

                // Drop stale libraries that are no longer shipped (e.g. an old dynamic libzmusic.so
                // left behind by a previous run). Without this they are preloaded forever and keep
                // failing with "library libasound.so not found".
                String[] present = runtimeDir.list();
                if (present != null) {
                    for (String n : present) {
                        if (!n.endsWith(".so")) continue;
                        if (!new File(engineDir, n).isFile()) {
                            new File(runtimeDir, n).delete();
                            CrashLog.append("removed stale runtime lib " + n);
                        }
                    }
                }

                // Android only handles plain libname.so. Rename libfoo.so.N -> libfoo.so AND rewrite the
                // versioned names stored inside the ELFs (DT_NEEDED/DT_SONAME), otherwise dlopen still asks
                // for e.g. "libzmusic.so.1" and fails with: library "libzmusic.so.1" not found.
                String fixLog = ElfFix.fixDirectory(runtimeDir);
                if (!fixLog.isEmpty()) CrashLog.append("ElfFix:\n" + fixLog);

                // Preload helper libraries (libzmusic.so, libopenal.so, ...) in dependency order: keep retrying
                // the ones that fail until a pass makes no progress.
                java.util.List<File> pending = new java.util.ArrayList<>();
                File[] files = runtimeDir.listFiles();

            // Load SDL2 FIRST, so NEEDED libSDL2.so on the helper libraries (libzmusic.so, ...)
            // resolves in the linker namespace. The previous order (preload helpers, then
            // System.load(sdl)) made every helper that has NEEDED libSDL2.so fail to load, and the
            // engine then died at System.load(mainToLoad) with "library libzmusic.so not found".
            System.load(sdl);
                if (files != null) {
                    for (File f : files) {
                        String name = f.getName();
                        if (!f.isFile() || !name.endsWith(".so")) continue;
                        if (name.equals("liblzdoom.so") || name.equals("libSDL2.so") || name.equals("libmain.so")
                                || name.equals("libcrashlog.so")) continue;
                        pending.add(f);
                    }
                }
                // SDL2 must be loaded exactly once, and from the path the launcher resolved
                // (prepareEngineRuntime). Loading it twice, or loading a stale runtime copy and
                // then "loading" the fresh one (a no-op for the same soname), was how the engine
                // silently ran against an old SDL2.
                String lastErr = "";
                boolean progress = true;
                while (progress && !pending.isEmpty()) {
                    progress = false;
                    for (java.util.Iterator<File> it = pending.iterator(); it.hasNext(); ) {
                        File f = it.next();
                        try { System.load(f.getAbsolutePath()); it.remove(); progress = true; }
                        catch (Throwable t) { lastErr = f.getName() + ": " + t.getMessage(); }
                    }
                }
                for (File f : pending) CrashLog.append("Preload warning " + f.getName() + " (" + lastErr + ")");
            }

            // Fail loudly BEFORE SDL tries: System.load() a second time from the SAME absolute path is a no-op
            // (only loading from two DIFFERENT paths breaks dlopen). Without this, a missing DT_NEEDED makes
            // SDLActivity print to logcat only and silently close the activity -> black screen, no dialog.
            File mainCopy = new File(runtimeDir, new File(lib).getName());
            File mainToLoad = mainCopy.isFile() ? mainCopy : new File(lib);
            try {
                System.load(mainToLoad.getAbsolutePath());
            } catch (Throwable t) {
                throw new IllegalStateException("liblzdoom.so cannot be dlopened: " + t.getMessage(), t);
            }
            CrashLog.append("engine lib loads: " + mainToLoad.getName());
            try {
                SDLActivity.nativeSetenv("HOME", getFilesDir().getAbsolutePath());
                SDLActivity.nativeSetenv("XDG_CONFIG_HOME", getFilesDir().getAbsolutePath());
                SDLActivity.nativeSetenv("XDG_DATA_HOME", getFilesDir().getAbsolutePath());
            } catch (Throwable t) { CrashLog.error("nativeSetenv", t); }

            // Record exactly what will be handed to SDL_main. An engine that dies before its first console
            // write (empty engine-log.txt) is almost always a bad argument, and the argv line shows which.
            CrashLog.append("engine runtime dir " + runtimeDir.getAbsolutePath()
                    + ": " + java.util.Arrays.toString(runtimeDir.list()));
            CrashLog.append("engine argv: " + java.util.Arrays.toString(getArguments()));

            // SDL only logs "Couldn't load library / find SDL_main" to logcat and then just closes the activity
            // (that is the silent "exit"). Probe the same file now so the exact message becomes an error dialog + crash.log.
            // SDL 2.30 nativeRunMain hardcodes dlsym(SDL_main): the "main" fallback that used to
            // be here could never work, and hiding the real error made a mis-built engine look
            // like a silent exit. Require SDL_main; fail loudly otherwise.
            String probe = null, path = mainToLoad.getAbsolutePath();
            try {
                probe = CrashLog.nativeProbe(path, "SDL_main");
            } catch (Throwable t) { CrashLog.append("probe unavailable: " + t); }
            if (probe != null) throw new IllegalStateException("Engine cannot start: " + probe);
            CrashLog.append("engine probe OK: " + mainCopy.getName() + " loads and exports SDL_main");

            // Do NOT System.load() the main engine lib here: SDLActivity's native side loads
            // getMainSharedObject() itself. Loading it twice from different paths breaks dlopen.
        } catch (Throwable t) {
            CrashLog.error("loading engine libraries", t);
            throw new RuntimeException(t.getMessage(), t);   // SDLActivity shows this in its error dialog
        }
    }

    @Override protected String getMainSharedObject() {
    File runtimeCopy = new File(new File(getFilesDir(), "engine_runtime"), new File(lib).getName());
    return runtimeCopy.isFile() ? runtimeCopy.getAbsolutePath() : lib;
}
    @Override protected String getMainFunction() { return mainFunc; }
    @Override protected String[] getLibraries() { return new String[0]; }
    @Override protected String[] getArguments() {
        String[] a = getIntent().getStringArrayExtra("args");
        return a == null ? new String[0] : a;
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        long lived = android.os.SystemClock.elapsedRealtime() - startedAt;
        if (lived < 20000) {
            CrashLog.append("=== ENGINE EXITED " + (lived / 1000.0) + " s after start (too early for a normal quit) ===");
            CrashLog.appendLogcat("engine exited early");
        }
        CrashLog.appendEngineLogTail(this, 6000);   // always: shows the engine's own last messages in CRASH LOG
        // Always clear the "running" marker; a real crash never reaches here and leaves it for the launcher to report.
        CrashLog.engineStopped(this);
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
