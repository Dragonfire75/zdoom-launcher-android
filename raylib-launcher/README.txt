ZDoom Raylib launcher (C++ / raylib UI + SDL2 engine host for liblzdoom.so)

Build in Termux (no Gradle, no SDK, no NDK):
  pkg install clang cmake make git curl unzip zip aapt2 apksigner openjdk-17 binutils ndk-sysroot patchelf
  ./build-apk-raylib.sh -r

How PLAY works
  raylib's NativeActivity cannot host SDL2 (SDL needs its Java glue), so the raylib UI calls
  LauncherActivity.startEngine() over JNI. That opens EngineHostActivity (SDLActivity subclass) in a
  separate :engine process, which loads libSDL2.so + liblzdoom.so and runs SDL_main with the arguments
  built in main.cpp.

Getting the engine into the app (either way)
  1. Bake it in:  put liblzdoom.so (or lzdoom.so), libSDL2.so and *.pk3 into ./engine-bundle, then build.
     (The CI workflow's engine-lzdoom-*.zip contains exactly these files.)
  2. Import at runtime: ENGINE tab -> "Import lzdoom.so / SDL2 / pk3..." (multi-select). Files are copied
     to the app's private folder; the tab reports MISSING / BAD (wrong CPU, not an ELF, ...) per file.

Crash log (the "file crash not exported" fix)
  * The old code hardcoded /storage/emulated/0/Android/data/<pkg>/files/crash.log and tried to mkdir the
    parents from native code. Android 11+ forbids that, so no file was ever written.
  * Now: CrashLog.java picks getExternalFilesDir() (fallback getFilesDir()) and hands the path to
    libcrashlog.so. The log covers BOTH processes: launcher and :engine (where lzdoom.so really crashes).
    Native signals: signal, fault address, PC/LR with lib+offset, backtrace. Java exceptions: stack trace.
    Engine load errors (dlopen failed: library "libX.so" not found) are logged too.
  * CRASH LOG tab: Export (-> Download/zdoom-raylib-crash-*.txt via MediaStore), Share (share sheet), Refresh, Clear.
  * Offsets can be resolved with llvm-addr2line / llvm-symbolizer against an unstripped liblzdoom.so.

Other crash fixes
  * EngineHostActivity ends its process when it finishes: LZDoom keeps global state and crashes when
    SDL_main is started a second time in the same process.
  * SDL's Java glue needs API 31 for one constant; the build script patches it to a string literal.

Do not place raylib/src/external on the compiler include path: its Windows dirent.h can shadow
Android's system dirent.h and trigger a missing io.h error.

Fix: "opens, then error or exits" (engine start)
  * SDL only prints "Couldn't load library" / "Couldn't find function SDL_main" to logcat and then closes the
    activity, so the user just saw the app vanish. EngineHostActivity now probes liblzdoom.so with dlopen+dlsym
    (libcrashlog.so: CrashLog.nativeProbe) BEFORE SDL starts; the exact linker error becomes the SDL error dialog
    and is written to crash.log.
  * If the engine process ends within 20 s, its own logcat lines are appended to crash.log.
  * EngineHostActivity no longer replaces the default uncaught-exception handler (that swallowed every Java
    exception and left a frozen black screen).
  * Engine .so files are copied to engine_runtime only when changed (copying a big engine on the UI thread every
    launch could trigger an ANR = "exit").
  * The launcher polls crash.log, so the red "CRASH LOG !" shows right after you come back from the engine.

Black screen / no sound / files folder (2026-10-20)
  * NO SOUND: build-android.sh built the engine with OpenAL disabled (DYN_OPENAL=OFF + find_package(OpenAL) disabled).
    LZDoom's CMake then sets NO_OPENAL and the engine has no sound output at all (it has no SDL audio backend).
    The script now builds OpenAL Soft (static, OpenSL ES backend) and links it in. REBUILD THE ENGINE:
        ./build-android.sh lzdoom        (then import the new liblzdoom.so)
    The script prints "OK: OpenAL Soft is linked into liblzdoom.so" or a WARN if it still is not.
  * BLACK SCREEN: the engine writes every message (IWAD search, "Resolution: ...", fatal errors) to stdout, which
    Android discards - so the reason was never visible. EngineHostActivity now redirects stdout/stderr to
    <files>/engine-log.txt (unbuffered) and copies its tail into crash.log. Run, wait on the black screen, go back
    to the launcher, CRASH LOG -> Capture, and the last lines of the engine console are at the bottom.
  * FILES: put liblzdoom.so, libSDL2.so, *.pk3 ... into /storage/emulated/0/Android/data/com.raylib.zdoom.launcher/files/engine
    (or directly into .../files). They are copied to the private folder on start/Re-check/PLAY (Android can only load
    .so files from private storage). "Import any file" now saves into that same visible folder. engine.ini lists
    private engine folder, .../files, .../files/engine and .../files/wads under [FileSearch.Directories].

New launcher tabs (raylib C++, 2026-10-21). The tab bar scrolls sideways.
  FILES      file manager: WADS / ENGINE / SAVES / CONFIG / ALL, folders, sizes, free space,
             Import here, Rename, Delete (tap twice), Refresh. ENGINE = Android/data/<pkg>/files/engine.
  CONTROLS   touch layout editor: drag buttons, size +/-, hide/show, reset. Saved to files/touch-layout.txt.
             The on-screen buttons are still drawn by TouchPad.java inside the engine process (the engine's SDL
             surface lives in another process, raylib cannot draw over it); it reads touch-layout.txt at start.
  SETTINGS   volumes, sound/music on/off, render size, FPS limit, VSync, FPS counter, crosshair, run, free look,
             look sensitivity, button opacity, invert Y. Applied as +set arguments on PLAY.
  ENGINE LOG live tail of engine-log.txt (Follow / Pause / Clear / Export to Downloads, colour for errors).

"Failed to exec debug process" / "LZDoom <unknown version>" (2026-10-21)
  * "*** Fatal Error *** !!! Failed to exec debug process" is LZDoom's own crashcatcher (it tried to start gdb,
    which Android does not have). It is NOT the cause, it only hides the real crash (a SIGSEGV/SIGILL/SIGBUS right
    after the banner). tools/patch-engine.sh now disables cc_install_handlers (and seteuid) on Android, so the
    signal reaches libcrashlog.so and crash.log gets signal + fault address + backtrace.
    You must REBUILD liblzdoom.so for this to take effect:   ./build-android.sh lzdoom
  * "<unknown version>": the shallow clone has no tags. build-android.sh now exports GIT_DESCRIBE.
  * The five engine pk3 files (lzdoom, brightmaps, game_support, game_widescreen_gfx, lights) are plain zips of
    wadsrc*/static from the LZDoom source; copy them next to liblzdoom.so in .../files/engine.

Crash in Joy_ResetRumbleMapping / D_Cleanup (2026-10-21)
  SIGSEGV fault addr 0x34: I_Rumble() used JoystickManager without a null check. On Android the joystick manager is
  never created because SDL_InitSubSystem(JOYSTICK|HAPTIC|GAMECONTROLLER) fails as a whole when HAPTIC is missing.
  tools/patch-engine.sh now inits joystick+controller first, haptics optionally, and null-checks JoystickManager.
  This only removes the SHUTDOWN crash. The reason the engine was shutting down is in engine-log.txt.

Crash ~1 s after engine start, SIGSEGV fault addr 0x20 in liblzdoom.so (2026-10-21, evening)
  * Timing: crash time 19:01:54 UTC vs "engine process started 21:01:53" (device UTC+2) = 1 s. That is far too early for
    WAD loading or rendering; it is the engine's own startup, i.e. D_DoomMain -> config load -> FGameConfigFile::DoGlobalSetup.
  * Cause (checked against drfrag666/lzdoom master): DoGlobalSetup runs a chain of legacy-config migrations
    (ResetToDefault / SetGenericRep on many cvars, vid_scalemode, vid_gamma, mouse scaling...) whenever [LastRun] Version
    is lower than LASTRUNVERSION (225). The engine.ini seen earlier contained "[LastRun] Version=1", so every start ran
    ALL of them, before video exists. The old explanation ("inserting [FileSearch.Directories] crashes") was wrong: the
    stale Version was what triggered it, and it was copied into private storage by the one-time ini migration.
  * Fix (launcher, no engine rebuild needed): repairIni() now raises any [LastRun] Version below 225 to 225, also
    right after the one-time ini migration. If the engine dies within 15 s of starting, CrashLog.collectEngineDeath()
    drops files/engine.badconfig and the next PLAY moves engine.ini to engine.ini.bad and starts clean.
  * Second bug found while reading the engine: key binds were passed as "+bind w +forward ...". LZDoom starts a new command at
    every argument beginning with '+', so that was "bind w" plus a "+forward" that held the forward button down (same for
    +attack, +use, +jump...). Binds now live in files/config/launcher-binds.cfg and are loaded with -exec.
  * If it still crashes: the offsets in crash.log (liblzdoom.so+0x8b079c, caller +0x426660) can only be resolved against the
    UNSTRIPPED liblzdoom.so of the same build:  llvm-addr2line -f -C -e liblzdoom.so.unstripped 0x8b079c 0x426660
    Keep that file when you run ./build-android.sh lzdoom (the stripped copy is the one in the APK/engine folder).

2026-10-21 (late): after the LastRun fix the crash moved to fault addr 0x34 (liblzdoom.so+0x3dfaa4, caller +0x9f3fbc), again
  ~1 s after start. 0x34 is the old shutdown-path crash: the engine decides to quit/fail early and then crashes while cleaning up,
  so the reason is the engine console, not the crash itself. collectEngineDeath() now appends the last 8 KB of engine-log.txt to
  crash.log, so one CRASH LOG export contains the reason.

Still crashing at 0x34 with an EMPTY engine-log.txt (2026-10-21, 22:49): the engine dies before main()'s first printf, so the
  console has nothing. Offsets cannot be resolved from the stripped library. build-android.sh now keeps
  $WORK_DIR/liblzdoom.so.unstripped; run  tools/where.sh <that file> 0x3dfaa4 0x9f3fbc  to get the function names.

ROOT CAUSE of the early crash (found 2026-10-21 via build-engine-android/.../liblzdoom.so + objdump):
  crash pc = FIWadManager::FIWadManager+0x...: "ldr r2,[r0,#0x34]" reading language->Value, where language (a cvar reference)
  was NULL. C_InitCVars() fills those references by walking the linker section "vreg" with FAutoSeg::ForEach(), which skips
  entries unless  intptr_t(ptr) > 0xffff.  intptr_t is a SIGNED 32-bit int on armeabi-v7a and Android maps the library high
  (0xc84e0000 + section offset), so every address looked negative: NO cvar, class, action function or property was ever
  registered (vreg itself was intact: 819 entries). Every earlier "crash at 0x20 / 0x34" was a symptom of that.
  Fix: tools/patch-engine.sh patches src/common/objects/autosegs.h to compare as uintptr_t (idempotent). REBUILD THE ENGINE
  (./build-android.sh lzdoom) and re-import it; the launcher changes alone cannot fix this.
  Note: the earlier "Joy_ResetRumbleMapping" explanation of fault 0x34 was wrong for lzdoom master (it has no rumble code).

Custom touch buttons, start-menu controls, Android 6+ (2026-10-23)
  * CONTROLS editor was broken: it never drew the built-in buttons, selecting a custom button indexed g_btns out of
    range, custom buttons had no key/label/delete, and the stick sliders never changed their value. All fixed.
    The tab now has: Showing PLAY / START MENU preview, "Add custom button" -> action picker (keys A-Z, 0-9, F1-F12,
    arrows, Enter, Esc, ... and console commands: god, noclip, give all, fly, ...), size, hide, delete, and a scrollable
    right panel. The PLAY tab has a shortcut button "Edit touch controls".
  * Custom buttons now work in the engine: TouchPad.java reads and rewrites "custom LABEL KEYCODE cx cy r hidden CMD"
    lines (before, it ignored them and its own save deleted them). (Superseded, see "Controls overhaul" below: command buttons now use the command ring, no 15-button limit.) No engine rebuild needed.
  * Start menu controls: when Launch Target = Doom Main Menu the touch layer starts in MENU mode with an arrow pad
    (UP/DN/LT/RT), OK and ESC; tap MENU to switch to the game controls. The pad is part of the layout (movable/hideable).
  * Layout/settings files are now always written with Locale.US (a device language with other digits or a decimal
    comma made the layout unreadable), and one bad line no longer aborts loading the rest of the file.
  * Android 6.0+ (API 23): build-apk-raylib.sh now defaults MIN_API=23 (override MIN_API=nn). No Java API above 23 is
    used (MediaStore/Process.is64Bit are already guarded). armeabi-v7a is built when the Termux host/clang is 32-bit.
    The engine script now checks liblzdoom.so for native TLS and for libc imports that do not exist on Android 6 and
    prints a warning; EMULATED_TLS=1 ./build-android.sh lzdoom forces emulated TLS.
  * NOT tested on a device (no Android/NDK here): rebuild the APK, then check each item on your phone.

DoomRPG crashes right after "titlemap" on armeabi-v7a (2026-10-23)
  * Log: engine reaches "Resolution: ..." and "titlemap - Unnamed", then dies. nuts.wad and doomablo (ZScript only) run.
    "GL Version parsed = 0.000000" and "Start screen assets missing" / "Unknown key ~" / the 4 "Self pointer" warnings are
    harmless; they also appear in working runs.
  * Cause found: SIGBUS (BUS_ADRALN) from the ACS loader. p_acs.cpp reads chunks/script tables through uint32_t* casts at
    odd offsets. clang assumes those are 4-byte aligned and merges neighbouring loads into ldm/ldrd, which ALWAYS fault on
    unaligned addresses on ARMv7 (plain ldr is fine). -mno-unaligned-access does not prevent this.
  * Fix (engine rebuild needed):  ./build-android.sh lzdoom   -> now compiles with
        -mllvm -arm-assume-misaligned-load-store     (tested: no ldm/ldrd/vld1 left in a sample of such code)
    plus tools/patch-engine.sh: KonstF (VM double constants) 8-byte aligned, VM stack block slack.
    Import the new liblzdoom.so (ENGINE tab) - the launcher cannot fix this alone.
  * If it STILL dies at the same point, paste the TOP of crash.log (the "signal ... fault addr ... pc liblzdoom.so+0x..."
    lines). Those lines are what identifies the function; the engine console alone cannot.

Controls overhaul: complete LZDoom / mod controls (2026-10-23, later)
  Why: the old binds overwrote the engine's and the mods' own keys at every start (E = weapnext although E is jump in
  LZDoom, R = weapprev although R is reload, F5-F12 = cheats although F6/F9 are quicksave/quickload ...), the wheel was
  Doom-only (8 slots, "FIST/SAW"...), mods that need reload / user actions / inventory had no buttons, and custom
  command buttons were limited to 15 hidden keypad keys.
  * COMMAND RING (no engine rebuild needed). The launcher binds KP0..KP5 to "exec <files>/config/touch-ring-N.cfg".
    To run a console command TouchPad.runCmd() writes it into the next ring file and presses that hidden key.
    Hold commands: a command starting with '+' is sent as +name on press and -name on release (+user1, +reload,
    +zoom, +moveup ...). Anything else runs once on press (netevent ..., event ..., summon ..., "give all; god").
    Verified against LZDoom master source: C_ExecFile runs each line through AddCommandString, KP0-KP9 map from
    Android keycodes 144-153 via SDL's Android key table and LZDoom's scancode table, and key names are matched
    case-insensitively.
  * NEW BUILT-IN BUTTONS (HUD toggle shows/hides the extra ones): RLD (+reload, big, next to ALT), USR1-USR4 (+user1..4),
    INV< / ITEM / INV> (invprev / invuse / invnext), ZOOM (+zoom), FLY+ / FLY- (+moveup / +movedown), CNTR (centerview),
    LAND (land). < and > are now weapprev / weapnext commands.
  * WEAPON WHEEL: 10 sectors (slots 1-9 and 0) through "slot N"; no Doom-specific weapon names (mods replace weapons).
  * CUSTOM BUTTONS: the action picker (CONTROLS tab -> Add custom button) now lists ~50 game/mod actions
    (reload, zoom, user 1-4, weapon slots, inventory, fly, look/turn, automap, HUD size, quick save/load, cheats...).
    No limit of 15 any more (max 24 buttons); command text up to 95 characters.
    ANY other mod command: in game tap QC -> "Custom command / mod command..." -> Run, or "Make button" to turn it into a
    custom button right away (move/resize it in the CONTROLS tab). The last 8 commands are kept in the QC list.
  * ESC opens the Doom menu AND switches the touch layer to the menu controls (pad + tap). Tap MENU to go back to the game.
  * binds written to launcher-binds.cfg are now only: w/s/a/d, ctrl, alt, space, q, c, shift (what TouchPad sends directly)
    plus the ring. Nothing else is rebound. A one-time cleanup removes the old launcher binds that the engine had saved
    into engine.ini (E=weapnext, R=weapprev, F5-F12 cheats) from the [<game>.Bindings] sections only; binds you set
    yourself are kept. Marker file: files/binds-cleanup-v2.done.
  * Fixed: saving from the in-game SET dialog reset the launcher's sound / music switches and the "Auto-start world" option.
  * Needs NO engine rebuild. NOT tested on a device (no Android here): after installing check, with a mod that uses them,
    RLD, USR1, INV>/ITEM, FLY+, the wheel, and "Make button".


Controls polish (2026-10-25)
  * Double-tap look zone "Center view" sent a -999 mouse move, which looks straight UP. It now runs the real
    "centerview" command through the command ring.
  * 8-way stick has hysteresis (about 8 degrees past the 22.5 degree boundary before the direction changes), so a
    thumb resting between forward and forward+strafe no longer flickers. Resets when the stick is released/centred.
  * No engine rebuild needed. NOT tested on a device (no Android and no javac here: the Java was only read, not compiled).
  * New option "Tap look area = click / fire" (SETTINGS tab and in-game SET dialog, default ON = old behaviour).
    Turn it OFF to stop accidental shots when you only tap the look area. Menu mode (MENU / ESC) still clicks normally.
    Saved as "tapfire" in touch-layout.txt and settings.txt. Still not compiled/tested here.
