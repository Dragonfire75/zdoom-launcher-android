<p align="center">
  <img src="screenshots/icon.png" width="128" alt="ZDoom Launcher Android App Icon"/>
</p>

# ZDoom Launcher for Android

`zdoom-launcher-android` is an advanced, high-performance Android launcher and build framework for running ZDoom derivatives (specifically **LZDoom** / **GZDoom** architecture) on ARM Android devices (`armeabi-v7a`, `aarch64`).

It features a native **Raylib** UI launcher app (`raylib-launcher`) coupled with an **SDL2** engine host running the Doom engine in a separate, isolated process (`:engine`) via JNI, complete with custom touch controls, a command ring, sound support via OpenAL Soft, and a robust crash logger.

---

## Architecture & How It Works

1. **Dual-Process Architecture**:
   - **Launcher UI (`raylib-launcher`)**: Written in C++ using Raylib and Java (`LauncherActivity.java`). Provides a full file manager (WADs, engine binaries, saves, config), touch control layout editor, settings, and live engine log viewer.
   - **Engine Host (`EngineHostActivity`)**: Runs in a separate `:engine` process (subclassing `SDLActivity`), loading `libSDL2.so` and `liblzdoom.so` and executing `SDL_main`.
2. **Crash Logging & Diagnostics**:
   - Captures native signals (SIGSEGV, SIGILL, SIGBUS) with fault addresses and register states, plus Java exceptions and dynamic linker errors (`dlopen` failures), exporting them to `crash.log`.
3. **Custom Touch Controls**:
   - On-screen touch layout editor (`CONTROLS` tab) supporting drag-and-drop, sizing, hiding/showing buttons, a 10-sector weapon wheel, command ring for mod/console commands, and start-menu arrow navigation.

---

## Project Structure

- `raylib-launcher/` - C++ and Java source code for the launcher UI, touch pad, crash logger, and SDL glue.
- `third_party/` - Raylib, SDL2 glue (`android_native_app_glue`), and CPU features libraries.
- `tools/` - Engine patching and configuration scripts (`patch-engine.sh`, `patch-sdl.sh`, `check-engine.sh`, etc.).
- `src-lzdoom-l4.14.4/` - LZDoom source code integration framework.
- `build-android.sh` - Automated build script for compiling LZDoom and OpenAL Soft for Android.
- `build-apk-raylib.sh` - Script for building the Android APK using Termux/Linux tools (aapt2, apksigner, javac, etc.).

---

## Building from Source (Termux / Linux)

### Prerequisites
Install required build tools in Termux or your Linux build environment:
```bash
pkg install clang cmake make git curl unzip zip aapt2 apksigner openjdk-17 binutils ndk-sysroot patchelf
```

### 1. Build the Engine (`liblzdoom.so`)
```bash
./build-android.sh lzdoom
```
This builds LZDoom and links OpenAL Soft for sound support, applying ARM alignment and CVar symbol auto-segment patches.

### 2. Build the APK
```bash
./build-apk-raylib.sh -r
```

---

## Getting Started on Android

1. **Install the APK** (`zdoom-launcher-raylib-armeabi-v7a.apk` or built output).
2. **Import Engine & WADs**:
   - Place `liblzdoom.so`, `libSDL2.so`, and the required `.pk3` files (`lzdoom.pk3`, `brightmaps.pk3`, `lights.pk3`, etc.) into your device storage under `Android/data/com.raylib.zdoom.launcher/files/engine` (or use the **ENGINE** / **FILES** tab in the launcher).
   - Place your game WAD files (`doom.wad`, `doom2.wad`, mods, etc.) into the files directory.
3. **Launch & Play**: Tap **PLAY** to start the engine. Use the on-screen touch layout editor to customize controls.

---

## Screenshots

*(Place your screenshots in a `screenshots/` directory and reference them here)*

| Launcher UI (Files / Settings) | Touch Control Editor | In-Game Gameplay |
| :---: | :---: | :---: |
| ![Launcher UI](screenshots/launcher-ui.png) | ![Touch Editor](screenshots/touch-editor.png) | ![Gameplay](screenshots/gameplay.png) |

