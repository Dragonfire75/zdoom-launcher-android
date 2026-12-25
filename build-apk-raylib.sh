#!/usr/bin/env bash
# Build the C++/raylib launcher APK (raylib UI + SDL2 engine host for liblzdoom.so) in Termux.
# Uses Termux clang/CMake, javac and d8; packages/signs the APK without Gradle, SDK or NDK.
#
#   ./build-apk-raylib.sh [-i|--install] [-r|--run] [-c|--clean]
#
# Optional: put your engine files in ./engine-bundle (or set ENGINE_DIR=...) to bake them into the APK:
#   liblzdoom.so (or lzdoom.so), libSDL2.so, *.pk3.  Otherwise import them in the app (ENGINE tab).
set -euo pipefail

ROOT="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
cd "$ROOT"

say(){ printf '\n=== %s ===\n' "$*"; }
die(){ printf 'ERROR: %s\n' "$*" >&2; exit 1; }

DO_INSTALL=0
DO_RUN=0
DO_CLEAN=0
while [ $# -gt 0 ]; do
  case "$1" in
    -i|--install) DO_INSTALL=1; shift ;;
    -r|--run) DO_INSTALL=1; DO_RUN=1; shift ;;
    -c|--clean) DO_CLEAN=1; shift ;;
    -h|--help) sed -n '2,5p' "$0" | sed 's/^# *//'; exit 0 ;;
    *) die "Unknown option: $1" ;;
  esac
done

case "${PREFIX:-}" in
  *com.termux*) ;;
  *) die 'Run this script inside Termux on Android.' ;;
esac

for p in clang clang++ cmake make git curl unzip zip aapt2 apksigner javac java; do
  command -v "$p" >/dev/null 2>&1 ||
    die "Missing $p. Run: pkg install clang cmake make git curl unzip zip aapt2 apksigner openjdk-17 binutils ndk-sysroot patchelf"
done
command -v llvm-readelf >/dev/null 2>&1 || command -v readelf >/dev/null 2>&1 ||
  die 'Missing readelf. Run: pkg install binutils'

[ -f "$ROOT/raylib-launcher/src/main.cpp" ] || die 'raylib-launcher/src/main.cpp missing.'
[ -f "$ROOT/raylib-launcher/src/crashlog.cpp" ] || die 'raylib-launcher/src/crashlog.cpp missing.'
[ -d "$ROOT/raylib-launcher/java" ] || die 'raylib-launcher/java missing.'
[ -f "$ROOT/raylib-launcher/java/org/libsdl/app/SDLActivity.java" ] || die 'SDL2 Java glue (raylib-launcher/java/org/libsdl/app) missing.'
[ -f "$ROOT/raylib-launcher/keystore/launcher.jks" ] || die 'Signing key raylib-launcher/keystore/launcher.jks missing (or set KEYSTORE_PATH).'

HOST_ARCH="$(uname -m)"
CLANG_TARGET="$(clang -dumpmachine 2>/dev/null || true)"
case "$HOST_ARCH:$CLANG_TARGET" in
  aarch64:*|*:*aarch64*) ABI="arm64-v8a" ;;
  armv7l:*|armv8l:*|arm:*) ABI="armeabi-v7a" ;;
  *) die "Unsupported architecture: $HOST_ARCH / $CLANG_TARGET. Supported: armeabi-v7a, arm64-v8a." ;;
esac

case "$ABI" in
  armeabi-v7a) TRIPLE="armv7a-linux-androideabi" ;;
  arm64-v8a) TRIPLE="aarch64-linux-android" ;;
esac

echo "Detected architecture: $HOST_ARCH"
echo "Compiler target: $CLANG_TARGET"
echo "Building Android ABI: $ABI"
echo "Android target triple: $TRIPLE"

API="${MIN_API:-23}"   # Android 6.0 (API 23) and newer; override with MIN_API=nn
OUT_APK="$ROOT/zdoom-launcher-raylib-$ABI.apk"
WORK="$ROOT/build-raylib-apk/$ABI"
CACHE="${XDG_CACHE_HOME:-$HOME/.cache}/androidjar"

if [ "$DO_CLEAN" -eq 1 ]; then rm -rf "$ROOT/build-raylib-apk"; fi
mkdir -p "$WORK" "$CACHE"

jar_has_resources() { [ -f "$1" ] && unzip -l "$1" 2>/dev/null | grep -q 'resources\.arsc'; }
find_android_jar() {
  local c
  for c in "${ANDROID_JAR:-}" \
           "$WORK/android.jar" \
           "${XDG_CACHE_HOME:-$HOME/.cache}/androidjar/android.jar" \
           "$PREFIX/share/aapt/android.jar" "$PREFIX/share/android.jar"; do
    [ -n "$c" ] && jar_has_resources "$c" && { echo "$c"; return 0; }
  done
  return 1
}

JAR="$(find_android_jar || true)"
if [ -z "$JAR" ]; then
  say 'Downloading Android platform jar (one-time download)'
  JAR="$CACHE/android.jar"
  rm -f "$JAR"
  curl -fL --retry 3 -o "$JAR" \
    "https://raw.githubusercontent.com/Sable/android-platforms/master/android-30/android.jar" ||
    die 'Could not download android.jar.'
  jar_has_resources "$JAR" || die 'Downloaded android.jar is invalid.'
fi
echo "Using android.jar: $JAR"

RAYLIB="${RAYLIB_DIR:-$ROOT/third_party/raylib}"
if [ ! -f "$RAYLIB/src/raylib.h" ]; then
  say 'Fetching raylib source (one-time download)'
  mkdir -p "$ROOT/third_party"
  rm -rf "$RAYLIB"
  git clone --depth 1 --branch 5.5 https://github.com/raysan5/raylib.git "$RAYLIB" ||
    die 'Could not fetch raylib source. Set RAYLIB_DIR to an existing raylib checkout.'
fi
[ -f "$RAYLIB/src/rcore.c" ] || die "Raylib source missing: $RAYLIB/src/rcore.c"

GLUE="$ROOT/third_party/android_native_app_glue"
if [ ! -f "$GLUE/android_native_app_glue.c" ] || [ ! -f "$GLUE/android_native_app_glue.h" ]; then
  mkdir -p "$GLUE"
  curl -fL --retry 3 -o "$GLUE/android_native_app_glue.c" \
    https://raw.githubusercontent.com/android/ndk-samples/main/native-activity/app/src/main/cpp/android_native_app_glue.c ||
    die 'Could not download android_native_app_glue.c.'
  curl -fL --retry 3 -o "$GLUE/android_native_app_glue.h" \
    https://raw.githubusercontent.com/android/ndk-samples/main/native-activity/app/src/main/cpp/android_native_app_glue.h ||
    die 'Could not download android_native_app_glue.h.'
fi

# Generate CMake in the actual build directory. Optional raylib source files
# (notably utils.c in some source layouts) are added only if they exist.
CMAKE_FILE="$WORK/CMakeLists.txt"
cat > "$CMAKE_FILE" <<'CMAKE'
cmake_minimum_required(VERSION 3.18)
project(ZDoomRaylibNative LANGUAGES C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT DEFINED RAYLIB OR NOT EXISTS "${RAYLIB}/src/rcore.c")
  message(FATAL_ERROR "Raylib source missing. Set RAYLIB to a valid raylib checkout.")
endif()
if(NOT DEFINED GLUE OR NOT EXISTS "${GLUE}/android_native_app_glue.c")
  message(FATAL_ERROR "android_native_app_glue.c missing. Set GLUE to its directory.")
endif()

set(RAYLIB_SRC "${RAYLIB}/src")
set(SOURCES
  "${RAYLIB_SRC}/rcore.c"
  "${RAYLIB_SRC}/rshapes.c"
  "${RAYLIB_SRC}/rtextures.c"
  "${RAYLIB_SRC}/rtext.c"
  "${RAYLIB_SRC}/raudio.c"
  "${RAYLIB_SRC}/rmodels.c"
  "${GLUE}/android_native_app_glue.c"
)
foreach(optional_source utils.c)
  if(EXISTS "${RAYLIB_SRC}/${optional_source}")
    list(APPEND SOURCES "${RAYLIB_SRC}/${optional_source}")
  else()
    message(STATUS "Optional raylib source not found; skipping ${optional_source}")
  endif()
endforeach()

if(NOT DEFINED LAUNCHER_SOURCE OR NOT EXISTS "${LAUNCHER_SOURCE}")
  message(FATAL_ERROR "Launcher source missing. Set LAUNCHER_SOURCE to raylib-launcher/src/main.cpp.")
endif()
if(NOT DEFINED SHIM_SOURCE OR NOT EXISTS "${SHIM_SOURCE}")
  message(FATAL_ERROR "fopen shim missing. Set SHIM_SOURCE to raylib-launcher/src/fopen_shim.cpp.")
endif()
add_library(main SHARED ${SOURCES} "${LAUNCHER_SOURCE}" "${SHIM_SOURCE}")
# Do not add raylib/src/external to the include search path: it contains
# raylib's Windows-only external/dirent.h, which shadows Android's system
# <dirent.h> and causes a fatal missing <io.h> error.
target_include_directories(main PRIVATE "${RAYLIB_SRC}" "${GLUE}")
target_compile_definitions(main PRIVATE
  PLATFORM_ANDROID GRAPHICS_API_OPENGL_ES2
  SUPPORT_FILEFORMAT_WAV SUPPORT_FILEFORMAT_OGG
)
# Link Android's own EGL/GLES from /system (Termux's -lEGL resolves to libEGL.so.1 / libGLESv2.so.2,
# which Android does not have, so libmain.so would fail to load with "library libEGL.so.1 not found").
set(SYS_LIB_DIRS /system/lib64 /system/lib /apex/com.android.vndk.current/lib64)
set(ANDROID_EGL "")
set(ANDROID_GLES "")
foreach(d IN LISTS SYS_LIB_DIRS)
  if(NOT ANDROID_EGL AND EXISTS "${d}/libEGL.so")
    set(ANDROID_EGL "${d}/libEGL.so")
  endif()
  if(NOT ANDROID_GLES AND EXISTS "${d}/libGLESv2.so")
    set(ANDROID_GLES "${d}/libGLESv2.so")
  endif()
endforeach()
if(ANDROID_EGL AND ANDROID_GLES)
  message(STATUS "Using system EGL: ${ANDROID_EGL}, GLES: ${ANDROID_GLES}")
  target_link_libraries(main PRIVATE android log ${ANDROID_EGL} ${ANDROID_GLES} OpenSLES dl m)
else()
  message(WARNING "System libEGL/libGLESv2 not found; falling back to -lEGL -lGLESv2 (fixed with patchelf afterwards)")
  target_link_libraries(main PRIVATE android log EGL GLESv2 OpenSLES dl m)
endif()
# Keep the NativeActivity entry point exported.
target_link_options(main PRIVATE -Wl,-u,ANativeActivity_onCreate)

# Native crash logger, loaded by both the launcher and the :engine process (see CrashLog.java).
add_library(crashlog SHARED "${CRASHLOG_SOURCE}")
target_link_libraries(crashlog PRIVATE log dl)
# crashlog uses no C++ runtime, so it must not pull in libc++_shared.so.
target_compile_options(crashlog PRIVATE -fno-exceptions -fno-rtti)
target_link_options(crashlog PRIVATE -nostdlib++)
CMAKE

say "Building native raylib library for $ABI"
cmake -S "$WORK" -B "$WORK/cmake" \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_COMPILER=clang \
  -DCMAKE_CXX_COMPILER=clang++ \
  -DCMAKE_C_FLAGS="--target=${TRIPLE}${API} -fPIC" \
  -DCMAKE_CXX_FLAGS="--target=${TRIPLE}${API} -fPIC" \
  -DCMAKE_SHARED_LINKER_FLAGS="--target=${TRIPLE}${API} -Wl,-z,max-page-size=16384" \
  -DRAYLIB="$RAYLIB" -DGLUE="$GLUE" \
  -DLAUNCHER_SOURCE="$ROOT/raylib-launcher/src/main.cpp" \
  -DCRASHLOG_SOURCE="$ROOT/raylib-launcher/src/crashlog.cpp" \
  -DSHIM_SOURCE="$ROOT/raylib-launcher/src/fopen_shim.cpp" ||
  die 'CMake configure failed; see errors above.'

cmake --build "$WORK/cmake" -j"${RPG_BUILD_JOBS:-1}" ||
  die 'Native raylib compilation failed; see errors above.'



LIB="$WORK/cmake/libmain.so"
CRASHLIB="$WORK/cmake/libcrashlog.so"
[ -f "$LIB" ] || die 'libmain.so was not produced.'
[ -f "$CRASHLIB" ] || die 'libcrashlog.so was not produced.'

# ---- Java: SDL2 glue + launcher/engine-host activities -> classes.dex ---------------------------------------
say 'Compiling Java (SDL2 glue + launcher activities)'
JSRC="$WORK/java-src"; rm -rf "$JSRC"; mkdir -p "$JSRC/sdl"
cp "$ROOT"/raylib-launcher/java/org/libsdl/app/*.java "$JSRC/sdl/"
# SDL 2.30 references an API 31 constant; use the literal so any android.jar >= API 23 compiles it.
if [ -f "$JSRC/sdl/HIDDeviceManager.java" ]; then
  sed -i 's/android\.Manifest\.permission\.BLUETOOTH_CONNECT/"android.permission.BLUETOOTH_CONNECT"/' "$JSRC/sdl/HIDDeviceManager.java"
fi
CJ="$WORK/classes"; rm -rf "$CJ"; mkdir -p "$CJ"
JAVA_FILES=()
while IFS= read -r -d '' jf; do JAVA_FILES+=("$jf"); done < <(find "$ROOT/raylib-launcher/java" -name '*.java' -print0)
[ "${#JAVA_FILES[@]}" -gt 0 ] || die "no .java files found under $ROOT/raylib-launcher/java or $JSRC"
javac -source 8 -target 8 -Xlint:-options -nowarn -proc:none -encoding UTF-8 \
  -cp "$JAR" -d "$CJ" "${JAVA_FILES[@]}" || die 'javac failed; see errors above.'
(cd "$CJ" && zip -q -r "$WORK/classes.jar" .) || die 'could not create classes.jar'

D8_XMX="${D8_XMX:-1024m}"
if command -v d8 >/dev/null 2>&1; then
  d8cmd() { JAVA_OPTS="-Xmx$D8_XMX" d8 "$@"; }
else
  R8_VERSION="${R8_VERSION:-8.5.35}"
  R8_JAR="$CACHE/r8-$R8_VERSION.jar"
  if [ ! -s "$R8_JAR" ]; then
    say "Downloading D8/R8 $R8_VERSION (one-time)"
    curl -fL --retry 3 -o "$R8_JAR" "https://dl.google.com/dl/android/maven2/com/android/tools/r8/$R8_VERSION/r8-$R8_VERSION.jar" \
      || { rm -f "$R8_JAR"; die 'could not download r8 (pkg install d8, or set R8_VERSION)'; }
  fi
  d8cmd() { java "-Xmx$D8_XMX" -cp "$R8_JAR" com.android.tools.r8.D8 "$@"; }
fi
DEXOUT="$WORK/dex"; rm -rf "$DEXOUT"; mkdir -p "$DEXOUT"
d8cmd --release --min-api "$API" --lib "$JAR" --output "$DEXOUT" "$WORK/classes.jar" || die 'd8 failed.'
[ -f "$DEXOUT/classes.dex" ] || die 'classes.dex was not produced.'

say 'Packaging APK'
PKG="$WORK/pkg"
rm -rf "$PKG"
mkdir -p "$PKG/lib/$ABI" "$PKG/assets/engine"
cp "$LIB" "$PKG/lib/$ABI/libmain.so"
cp "$CRASHLIB" "$PKG/lib/$ABI/libcrashlog.so"

# FIX: RE must be defined before the engine-bundle check below,
# otherwise the SDL_main sanity warning silently never fires.
RE="$(command -v llvm-readelf || command -v readelf)"
[ -n "$RE" ] || die "readelf/llvm-readelf not found (pkg install binutils)"

# Optional engine bundle: liblzdoom.so, libSDL2.so go to lib/<abi>/ (loadable), *.pk3 to assets/engine/.
ENGINE_BUNDLE="${ENGINE_DIR:-$ROOT/engine-bundle}"
if [ -d "$ENGINE_BUNDLE" ]; then
  say "Bundling engine files from $ENGINE_BUNDLE"
  for f in liblzdoom.so lzdoom.so libSDL2.so libc++_shared.so libopenal.so; do
    [ -f "$ENGINE_BUNDLE/$f" ] || continue
    dest="$f"; [ "$f" = lzdoom.so ] && dest=liblzdoom.so
    cp "$ENGINE_BUNDLE/$f" "$PKG/lib/$ABI/$dest"; echo "  + lib/$ABI/$dest"
  done
  ENG="$ENGINE_BUNDLE/liblzdoom.so"; [ -f "$ENG" ] || ENG="$ENGINE_BUNDLE/lzdoom.so"
  if [ -f "$ENG" ]; then
    if ! "$RE" --dyn-syms -W "$ENG" 2>/dev/null | grep -qE ' SDL_main$| main$'; then
      warn "$(basename "$ENG") exports neither SDL_main nor main -> SDL will load it and close the activity (black screen). Rebuild the engine with patch-engine.sh."
    fi
  fi
  for f in "$ENGINE_BUNDLE"/*.pk3 "$ENGINE_BUNDLE"/*.ipk3; do
    [ -f "$f" ] || continue
    cp "$f" "$PKG/assets/engine/"; echo "  + assets/engine/$(basename "$f")"
  done
fi

# Sanity-check libmain.so before packaging: entry point present and what it needs at runtime.
RE="$(command -v llvm-readelf || command -v readelf)"
if command -v patchelf >/dev/null 2>&1; then
  # Android only has unversioned system sonames; fix any versioned ones the Termux linker recorded.
  for pair in libEGL.so.1:libEGL.so libGLESv2.so.2:libGLESv2.so libGLESv1_CM.so.1:libGLESv1_CM.so; do
    patchelf --replace-needed "${pair%%:*}" "${pair##*:}" "$LIB" 2>/dev/null || true
  done
fi
NEEDED_OUT="$("$RE" -d "$LIB" 2>/dev/null || true)"
echo "libmain.so NEEDED:"; printf '%s\n' "$NEEDED_OUT" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/  \1/p'
if printf '%s\n' "$NEEDED_OUT" | grep -E '\(NEEDED\).*\[(libEGL|libGLESv[0-9_A-Za-z]*)\.so\.[0-9]' >/dev/null; then
  if ! command -v patchelf >/dev/null 2>&1; then
    die 'libmain.so needs a versioned EGL/GLES library and patchelf is not installed. Run: pkg install patchelf  then rebuild with -c.'
  fi
  die 'patchelf could not fix the versioned EGL/GLES dependency in libmain.so. Rebuild with -c, or check that /system/lib*/libEGL.so exists.'
fi
SYMS_OUT="$("$RE" --dyn-syms -W "$LIB" 2>/dev/null || true)"
if ! printf '%s\n' "$SYMS_OUT" | grep ANativeActivity_onCreate >/dev/null; then
  echo "$SYMS_OUT" | head -20
  die 'libmain.so does not export ANativeActivity_onCreate.'
fi
echo "entry point ANativeActivity_onCreate: exported"

# Bundle runtime dependencies. Termux's clang links C++ code against libc++_shared.so, which Android does not
# provide; without it the launcher dies at start with: dlopen failed: library "libc++_shared.so" not found.
RDELF="$(command -v llvm-readelf || command -v readelf)"
SYSLIBS=" libc.so libm.so libdl.so liblog.so libandroid.so libEGL.so libGLESv1_CM.so libGLESv2.so libGLESv3.so libOpenSLES.so libz.so libstdc++.so libjnigraphics.so libvulkan.so libnativewindow.so libaaudio.so libmediandk.so "
PFX="${PREFIX:-/data/data/com.termux/files/usr}"
changed=1
while [ "$changed" -eq 1 ]; do
  changed=0
  for so in "$PKG/lib/$ABI"/*.so; do
    for dep in $("$RDELF" -d "$so" 2>/dev/null | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
      case "$SYSLIBS" in *" $dep "*) continue ;; esac
      [ -f "$PKG/lib/$ABI/$dep" ] && continue
      src=""
      for d in "$PFX/lib" "${ENGINE_BUNDLE:-/nonexistent}"; do [ -f "$d/$dep" ] && { src="$d/$dep"; break; }; done
      if [ -n "$src" ]; then cp -L "$src" "$PKG/lib/$ABI/$dep"; echo "  + bundled dependency $dep (needed by $(basename "$so"))"; changed=1
      else echo "WARNING: $(basename "$so") needs $dep, which was not found; the app may fail to load it." >&2; fi
    done
  done
done

cat > "$PKG/AndroidManifest.xml" <<MANIFEST
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.raylib.zdoom.launcher"
    android:versionCode="2"
    android:versionName="2.0">
  <uses-sdk android:minSdkVersion="$API" android:targetSdkVersion="28"/>
  <uses-feature android:glEsVersion="0x00020000" android:required="true"/>
  <uses-feature android:name="android.hardware.touchscreen" android:required="false"/>
  <uses-permission android:name="android.permission.INTERNET"/>
  <uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS"/>
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE"/>
  <uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE"/>
  <uses-permission android:name="android.permission.MANAGE_EXTERNAL_STORAGE"/>
  <application android:label="ZDoom Raylib"
      android:icon="@drawable/ic_launcher"
      android:requestLegacyExternalStorage="true"
      android:hasCode="true"
      android:extractNativeLibs="true"
      android:largeHeap="true"
      android:theme="@android:style/Theme.Material.NoActionBar"
      android:allowBackup="false">
    <activity android:name=".LauncherActivity"
        android:label="ZDoom Raylib"
        android:configChanges="orientation|keyboardHidden|screenSize|keyboard|uiMode"
        android:screenOrientation="sensorLandscape"
        android:exported="true">
      <meta-data android:name="android.app.lib_name" android:value="main"/>
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
    <activity android:name=".EngineHostActivity"
        android:exported="false"
        android:process=":engine"
        android:screenOrientation="sensorLandscape"
        android:configChanges="keyboard|keyboardHidden|orientation|screenSize|uiMode"
        android:theme="@android:style/Theme.Material.NoActionBar.Fullscreen"/>
  </application>
</manifest>
MANIFEST

BASE="$WORK/base.apk"
rm -f "$BASE"

if [ -f "screenshots/icon.png" ]; then
  mkdir -p "$PKG/res/drawable"
  cp "screenshots/icon.png" "$PKG/res/drawable/ic_launcher.png"
fi

RES_FLAG=""
if [ -d "$PKG/res" ]; then
  aapt2 compile --dir "$PKG/res" -o "$WORK/res.zip" || die 'aapt2 compile failed.'
  RES_FLAG="-R $WORK/res.zip"
fi

aapt2 link --manifest "$PKG/AndroidManifest.xml" -I "$JAR" \
  $RES_FLAG \
  --min-sdk-version "$API" --target-sdk-version 28 \
  --version-code 2 --version-name 2.0 \
  -A "$PKG/assets" -o "$BASE" || die 'aapt2 link failed.'

# classes.dex + native libs (stored uncompressed). Paths inside the zip must be relative to PKG / DEXOUT.
zip -q -j "$BASE" "$DEXOUT"/*.dex
[ -f "$PKG/lib/$ABI/libmain.so" ] || die "libmain.so missing from package dir"
[ -f "$PKG/lib/$ABI/libcrashlog.so" ] || die "libcrashlog.so missing from package dir"
(cd "$PKG" && zip -0 -q -r -D "$BASE" lib)

if command -v zipalign >/dev/null 2>&1; then
  say 'Aligning APK'
  zipalign -f -p 4 "$BASE" "$WORK/aligned.apk"
else
  say 'zipalign unavailable; continuing without alignment'
  cp "$BASE" "$WORK/aligned.apk"
fi

say 'Signing APK'
apksigner sign \
  --ks "$ROOT/raylib-launcher/keystore/launcher.jks" \
  --ks-key-alias "${RPG_KEY_ALIAS:-doomlauncher}" \
  --ks-pass "pass:${RPG_KEYSTORE_PASS:-doomlauncher}" \
  --key-pass "pass:${RPG_KEY_PASS:-${RPG_KEYSTORE_PASS:-doomlauncher}}" \
  --out "$OUT_APK" "$WORK/aligned.apk" ||
  die 'APK signing failed. Check RPG_KEY_ALIAS / RPG_KEYSTORE_PASS / RPG_KEY_PASS.'

apksigner verify "$OUT_APK" || die 'APK signature verification failed.'


# ---- Verify the rebuilt APK actually contains the new code. --------------------------------
# Catches the classic "I rebuilt it but the APK still runs the old engine": a stale build/raylib-apk
# directory, a .so copied by hand from an old engine, or an edit that silently did not apply.
say "Verifying APK contents"
VERIFY_FAIL=0
verify_ok() { echo "  OK: $*"; }
verify_bad() { echo "  FAIL: $*" >&2; VERIFY_FAIL=$((VERIFY_FAIL+1)); }

# 1) The launcher dex must contain the new profile methods. If a javac/d8 failure was swallowed
#    (both are hard-failed above), the dex would be stale and this catches it.
if command -v llvm-readelf >/dev/null 2>&1 || command -v readelf >/dev/null 2>&1; then
  :
fi
# Symbols added by fix_and_profile_*.py. A missing one means a script silently did not
# apply (or the dex is stale); either way the APK must not ship.
DEX_WANT="listProfilesJoined setActiveProfile engineOverride duplicateActiveProfile \
killEngineProcess pickModFolder modDirInPlace extraHudShown isExtraLabel"
DEX_MISSING=""
DEX_HEX="$(mktemp)"
unzip -p "$OUT_APK" classes.dex 2>/dev/null > "$DEX_HEX" || true
for sym in $DEX_WANT; do
  if [ -s "$DEX_HEX" ] && grep -aq "$sym" "$DEX_HEX"; then :; else DEX_MISSING="$DEX_MISSING $sym"; fi
done
rm -f "$DEX_HEX"
if [ -z "$DEX_MISSING" ]; then
  verify_ok "classes.dex has every profile / mod-folder / touch symbol"
else
  verify_bad "classes.dex is MISSING:$DEX_MISSING (a fix script silently failed, or the build is stale)"
fi

# 2) libmain.so must export ANativeActivity_onCreate (checked above) and must NOT depend on
#    versioned EGL/GLES (checked above). Re-check the packaged copy, not the build copy.
# Extract to a temp file. Do NOT pipe unzip -p directly into readelf: llvm-readelf
# on Termux can fail to parse a stream, and unzip -p can append a stray byte.
if unzip -p "$OUT_APK" "lib/$ABI/libmain.so" > "$WORK/_libmain_check.so" 2>/dev/null; then
  SYMS_TMP="$("$RE" --dyn-syms -W "$WORK/_libmain_check.so" 2>/dev/null || true)"
  # We want the symbol in the symbol table (GLOBAL/WEAK, FUNC, name ANativeActivity_onCreate).
  # A simpler robust check: grep the raw symbol output for the string.
  if printf '%s\n' "$SYMS_TMP" | grep -q "ANativeActivity_onCreate"; then
    verify_ok "packaged libmain.so exports ANativeActivity_onCreate"
  else
    echo "--- START SYMBOLS ---" >&2
    printf '%s\n' "$SYMS_TMP" | head -30 >&2
    echo "--- END SYMBOLS ---" >&2
    verify_bad "packaged libmain.so does not export ANativeActivity_onCreate"
  fi
  rm -f "$WORK/_libmain_check.so"
else
  verify_bad "could not extract libmain.so from the APK for verification"
fi

# 3) If an engine was bundled, it must still export SDL_main (SDL's nativeRunMain dlsym's it).
ENG_CHECK="${ENGINE_DIR:-$ROOT/engine-bundle}/liblzdoom.so"
[ -f "$ENG_CHECK" ] || ENG_CHECK="${ENGINE_DIR:-$ROOT/engine-bundle}/lzdoom.so"
if [ -f "$ENG_CHECK" ]; then
  if "$RE" --dyn-syms -W "$ENG_CHECK" 2>/dev/null | awk '$4=="FUNC" && ($8=="SDL_main"||$8=="main"){f=1} END{exit !f}'; then
    verify_ok "bundled engine exports SDL_main"
  else
    verify_bad "bundled engine does not export SDL_main (rebuild it with tools/patch-engine.sh)"
  fi
fi

if [ "$VERIFY_FAIL" -ne 0 ]; then
  die "$VERIFY_FAIL APK verification check(s) failed; the APK is NOT safe to install (see FAIL lines above)."
fi
echo "APK verification passed."

say 'Build complete'
echo "Built: $OUT_APK"
echo "Native libs in APK:"; unzip -l "$OUT_APK" | grep -E 'lib/|classes.dex' || true

if [ "$DO_INSTALL" -eq 1 ]; then
  termux-open "$OUT_APK" || true
fi
if [ "$DO_RUN" -eq 1 ]; then
  sleep 2
  am start -n com.raylib.zdoom.launcher/.LauncherActivity || true
fi
