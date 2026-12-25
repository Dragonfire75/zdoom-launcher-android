#!/usr/bin/env bash
# =============================================================================
# build-android.sh - Compile ZDoom / GZDoom / LZDoom / UZDoom for DoomLauncher
# Can be run directly inside Termux on Android, or cross-compiled on Linux.
#
# Usage:
#   ./build-android.sh                     menu: asks engine, then version (when run in a terminal)
#   ./build-android.sh [options]
#   ./build-android.sh <engine> [ref]      old style, still works (ref = branch, tag or commit)
#
# Options:
#   -e, --engine  gzdoom|lzdoom|uzdoom     which engine (default lzdoom)
#   -b, --branch  NAME                     build a branch            (default: the engine's main branch)
#   -t, --tag     NAME                     build a release tag       (e.g. g4.12.2)
#   -c, --commit  SHA                      build an exact commit
#   -d, --dir     PATH                     build a LOCAL source folder (any version / fork / your own edits);
#                                          it is copied first, your folder is never modified
#   -r, --repo    URL                      clone from another repository (a fork) instead of the official one
#   -l, --list                             list the branches and tags of the engine and exit
#   -i, --interactive                      always show the menu
#   -y, --yes                              never ask questions (scripts / CI)
#   -h, --help                             this text
#
# Examples:
#   ./build-android.sh -e lzdoom -b master
#   ./build-android.sh -e gzdoom -t g4.12.2
#   ./build-android.sh -e uzdoom -c 1a2b3c4
#   ./build-android.sh -e gzdoom -d ~/src/my-gzdoom
#   ./build-android.sh -e gzdoom --list
#
# Env: NO_UPDATE=1 reuses an already downloaded source without fetching; STAGE_LIB_NAME overrides the library
#      file name inside the zip (default liblzdoom.so, the only name the launcher loads, for every engine).
# =============================================================================
set -euo pipefail

say()  { printf '\n\033[1;34m=== %s ===\033[0m\n' "$*"; }
warn() { printf '\033[1;33mWARN: %s\033[0m\n' "$*"; }
die()  { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

usage() { sed -n '/^# Usage:/,/^# Env:/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

ENGINE=""; REF=""; REF_KIND="auto"; LOCAL_SRC="${ENGINE_SRC_DIR:-}"; REPO_OVERRIDE="${ENGINE_REPO:-}"
DO_LIST=0; INTERACTIVE=auto; POS=()
need_arg() { [ "$2" -ge 2 ] || die "Option $1 needs a value (see --help)."; }
while [ $# -gt 0 ]; do
  case "$1" in
    -e|--engine)      need_arg "$1" $#; ENGINE="$2"; shift 2 ;;
    -b|--branch)      need_arg "$1" $#; REF="$2"; REF_KIND=branch; shift 2 ;;
    -t|--tag)         need_arg "$1" $#; REF="$2"; REF_KIND=tag; shift 2 ;;
    -c|--commit)      need_arg "$1" $#; REF="$2"; REF_KIND=commit; shift 2 ;;
    -d|--dir)         need_arg "$1" $#; LOCAL_SRC="$2"; shift 2 ;;
    -r|--repo)        need_arg "$1" $#; REPO_OVERRIDE="$2"; shift 2 ;;
    -l|--list)        DO_LIST=1; shift ;;
    -i|--interactive) INTERACTIVE=yes; shift ;;
    -y|--yes)         INTERACTIVE=no; shift ;;
    -h|--help)        usage; exit 0 ;;
    --)               shift; while [ $# -gt 0 ]; do POS+=("$1"); shift; done ;;
    -*)               die "Unknown option '$1' (see --help)." ;;
    *)                POS+=("$1"); shift ;;
  esac
done
# Old style: ./build-android.sh <engine> [ref]
if [ "${#POS[@]}" -ge 1 ]; then [ -z "$ENGINE" ] && ENGINE="${POS[0]}"; fi
if [ "${#POS[@]}" -ge 2 ] && [ -z "$REF" ]; then REF="${POS[1]}"; fi
ENGINE="$(echo "$ENGINE" | tr '[:upper:]' '[:lower:]')"

# Menu only in a real terminal, when nothing was chosen on the command line (or with -i).
if [ "$INTERACTIVE" = auto ]; then
  if [ -t 0 ] && [ -t 1 ] && [ -z "$ENGINE" ] && [ -z "$REF" ] && [ -z "$LOCAL_SRC" ] && [ "$DO_LIST" = 0 ]; then
    INTERACTIVE=yes; else INTERACTIVE=no; fi
fi
ask() { local a=""; read -r -p "$1${2:+ [$2]}: " a || a=""; REPLY="${a:-${2:-}}"; }

if [ -z "$ENGINE" ] && [ "$INTERACTIVE" = yes ]; then
  say "Choose the engine"
  echo "  1) lzdoom   (drfrag666/lzdoom - light, best for phones, what the launcher was built for)"
  echo "  2) gzdoom   (ZDoom/gzdoom)"
  echo "  3) uzdoom   (UZDoom/UZDoom)"
  ask "Engine" 1
  case "$REPLY" in 1|lzdoom) ENGINE=lzdoom ;; 2|gzdoom) ENGINE=gzdoom ;; 3|uzdoom) ENGINE=uzdoom ;; *) die "Invalid choice '$REPLY'." ;; esac
fi
ENGINE="${ENGINE:-lzdoom}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WORK_DIR="${BUILD_DIR:-$ROOT/build-engine-android}"
DIST_DIR="${ROOT}/dist"

mkdir -p "$WORK_DIR" "$DIST_DIR"

# -----------------------------------------------------------------------------
# 1. Engine Configuration & Metadata
# -----------------------------------------------------------------------------
case "$ENGINE" in
  gzdoom)
    REPO_URL="https://github.com/ZDoom/gzdoom.git"
    DEFAULT_REF="master"
    LIB_NAME="libgzdoom.so"
    ;;
  lzdoom)
    REPO_URL="https://github.com/drfrag666/lzdoom.git"
    DEFAULT_REF="master"
    LIB_NAME="liblzdoom.so"
    ;;
  uzdoom)
    REPO_URL="https://github.com/UZDoom/UZDoom.git"
    DEFAULT_REF="trunk"
    LIB_NAME="libuzdoom.so"
    ;;
  *)
    die "Unknown engine '$ENGINE'. Supported: gzdoom, lzdoom, uzdoom."
    ;;
esac

[ -z "$REPO_OVERRIDE" ] || { REPO_URL="$REPO_OVERRIDE"; echo "Using repository: $REPO_URL"; }

list_refs() {
  command -v git >/dev/null 2>&1 || die "git is not installed."
  say "Branches of $REPO_URL"
  timeout 60 git ls-remote --heads "$REPO_URL" | sed 's#.*refs/heads/##' | sort | tr '\n' ' ' | fold -s -w 78 || warn "could not reach $REPO_URL"
  say "Tags of $REPO_URL (newest 40)"
  timeout 60 git ls-remote --tags --refs "$REPO_URL" | sed 's#.*refs/tags/##' | sort -V | tail -40 | tr '\n' ' ' | fold -s -w 78 || true
  echo
}
if [ "$DO_LIST" = 1 ]; then list_refs; exit 0; fi

if [ -z "$REF" ] && [ -z "$LOCAL_SRC" ] && [ "$INTERACTIVE" = yes ]; then
  say "Choose the version of $ENGINE"
  echo "  1) newest of the main branch ($DEFAULT_REF)"
  echo "  2) another branch"
  echo "  3) a release tag"
  echo "  4) an exact commit"
  echo "  5) a local source folder"
  ask "Choice" 1
  case "$REPLY" in
    1) REF="$DEFAULT_REF"; REF_KIND=branch ;;
    2) list_refs; ask "Branch name" "$DEFAULT_REF"; REF="$REPLY"; REF_KIND=branch ;;
    3) list_refs; ask "Tag name" ""; [ -n "$REPLY" ] || die "No tag given."; REF="$REPLY"; REF_KIND=tag ;;
    4) ask "Commit SHA" ""; [ -n "$REPLY" ] || die "No commit given."; REF="$REPLY"; REF_KIND=commit ;;
    5) ask "Path of the source folder" ""; [ -n "$REPLY" ] || die "No folder given."; LOCAL_SRC="$REPLY" ;;
    *) die "Invalid choice '$REPLY'." ;;
  esac
fi

slug() { printf '%s' "$1" | tr -c 'A-Za-z0-9._-' '_' | cut -c1-60; }
if [ -n "$LOCAL_SRC" ]; then
  LOCAL_SRC="${LOCAL_SRC/#\~/$HOME}"
  [ -d "$LOCAL_SRC" ] || die "Source folder '$LOCAL_SRC' does not exist."
  LOCAL_SRC="$(cd "$LOCAL_SRC" && pwd)"
  [ -f "$LOCAL_SRC/src/CMakeLists.txt" ] && [ -f "$LOCAL_SRC/CMakeLists.txt" ] \
    || die "'$LOCAL_SRC' does not look like a (G/L/U)ZDoom source tree (needs CMakeLists.txt and src/CMakeLists.txt)."
  REF_KIND=local
  REF="local-$(basename "$LOCAL_SRC")"
else
  REF="${REF:-$DEFAULT_REF}"
fi
REF_SLUG="$(slug "$REF")"

# -----------------------------------------------------------------------------
# 2. Environment & Host Detection
# -----------------------------------------------------------------------------
IS_TERMUX=0
case "${PREFIX:-}" in
  *com.termux*)
    IS_TERMUX=1
    say "Running inside Termux environment"
    ;;
esac
PREFIX_DIR="${PREFIX:-/data/data/com.termux/files/usr}"

# -----------------------------------------------------------------------------
# 3. Prerequisites & Toolchain Setup
# -----------------------------------------------------------------------------
if [ "$IS_TERMUX" -eq 1 ]; then
  if [ "${RPG_NO_PKG:-0}" != 1 ] && command -v pkg >/dev/null 2>&1; then
    say "Verifying / installing build dependencies via pkg..."
    pkg install -y clang cmake ninja binutils git pkg-config ndk-sysroot \
      libjpeg-turbo libvpx zlib libbz2 zip python 2>/dev/null || true
  fi
  CC_BIN="${CC:-clang}"
  CXX_BIN="${CXX:-clang++}"
else
  CC_BIN="${CC:-gcc}"
  CXX_BIN="${CXX:-g++}"
fi

for cmd in git cmake ninja "$CC_BIN" "$CXX_BIN" zip; do
  command -v "$cmd" >/dev/null 2>&1 || die "Missing required command: $cmd"
done

READELF="$(command -v llvm-readelf || command -v readelf || true)"
[ -n "$READELF" ] || die "readelf / llvm-readelf not found. Install binutils."
STRIP_BIN="$(command -v llvm-strip || command -v strip || true)"

# Determine accurate target ABI
COMPILER_TRIPLE="$("$CXX_BIN" -dumpmachine 2>/dev/null || true)"
case "$(uname -m)" in
  aarch64|arm64)      ABI="arm64-v8a" ;;
  armv7l|armv8l|arm*) ABI="armeabi-v7a" ;;
  x86_64)             ABI="x86_64" ;;
  i686|i386|x86)      ABI="x86" ;;
  *) die "Unsupported CPU architecture '$(uname -m)'" ;;
esac
case "$COMPILER_TRIPLE" in
  arm-*|armv7*) ABI="armeabi-v7a" ;;
  aarch64-*)    ABI="arm64-v8a" ;;
esac

say "Building $ENGINE ($REF) for ABI: $ABI (compiler target: ${COMPILER_TRIPLE:-unknown})"

# Resource and parallelism planning
TOTAL_RAM_MB=$(free -m 2>/dev/null | awk '/^Mem:/ {print $2}' || echo 2048)
if [ "$TOTAL_RAM_MB" -lt 3000 ]; then
  DEFAULT_JOBS=1
elif [ "$TOTAL_RAM_MB" -lt 5000 ]; then
  DEFAULT_JOBS=2
else
  DEFAULT_JOBS="$(nproc 2>/dev/null || echo 2)"
fi
JOBS="${BUILD_JOBS:-$DEFAULT_JOBS}"
say "RAM: ${TOTAL_RAM_MB} MB -> Using -j$JOBS parallel build jobs"

# -----------------------------------------------------------------------------
# 4. Pre-flight Stubs & Compiler Tuning
# -----------------------------------------------------------------------------
STUBS="$WORK_DIR/stubs-$ABI"
mkdir -p "$STUBS"

# Stub libatomic if required by compiler but missing in system
if ! ls "$PREFIX_DIR"/lib/libatomic.* >/dev/null 2>&1; then
  rm -f "$STUBS/libatomic.a"
  ar rcs "$STUBS/libatomic.a"
fi

LIBDIRS="-L$STUBS"
[ -d /system/lib64 ] && LIBDIRS="$LIBDIRS -L/system/lib64"
[ -d /system/lib ]   && LIBDIRS="$LIBDIRS -L/system/lib"

EXTRA_C="-fPIC"
if [ "$ABI" = "armeabi-v7a" ]; then
  # NEON is required: 7-Zip's lzma (SwapBytes.c, Sha*Opt.c) uses NEON intrinsics on 32-bit ARM, and clang
  # rejects them under vfpv3-d16 ("always_inline function 'vrev16q_u8' requires target feature 'neon'").
  arm_flags="-march=armv7-a -mfloat-abi=softfp -mfpu=neon"
  # SIGBUS (BUS_ADRALN) fix: on armv7 only plain ldr/str may be unaligned; ldrd/ldm/vldr/NEON vld1 fault.
  # Mods with big ZScript/DECORATE/ACS data (e.g. DoomRPG) hit code that reads packed/odd-aligned data this way.
  # -mno-unaligned-access makes clang use byte loads for packed/unknown alignment; vectorizers off so no NEON
  # loads with alignment hints are generated from unaligned pointers.
  arm_safe="-mno-unaligned-access -fno-vectorize -fno-slp-vectorize"
  # ACS (DoomRPG etc.) is read through uint32_t* casts at odd offsets. -mno-unaligned-access does NOT help there (the
  # pointer type claims 4-byte alignment), and clang then merges neighbouring loads into ldm/ldrd, which always fault
  # (SIGBUS, BUS_ADRALN) on odd addresses. This LLVM option stops that merging (verified: no ldm/ldrd/vld1 emitted).
  arm_misaligned="-mllvm -arm-assume-misaligned-load-store"
  if echo 'int main(void){return 0;}' | "$CC_BIN" -x c $arm_flags $arm_safe $arm_misaligned -c -o /dev/null - 2>/dev/null; then
    arm_safe="$arm_safe $arm_misaligned"
  else
    echo "WARN: this clang does not know $arm_misaligned; DoomRPG-style ACS may still SIGBUS" >&2
  fi
  if echo 'int main(void){return 0;}' | "$CC_BIN" -x c $arm_flags -c -o /dev/null - 2>/dev/null; then
    EXTRA_C="$EXTRA_C $arm_flags $arm_safe"
  fi
fi

# Android 6/7/8 (API 23-27) cannot load libraries that use native ELF TLS (thread_local): dlopen fails with
# "unsupported TLS". Recent clang already defaults to emulated TLS for API < 29, but a Termux clang built for a newer
# default API may not. EMULATED_TLS=1 forces it. The post-build check below tells you if you need it.
if [ "${EMULATED_TLS:-0}" = 1 ]; then EXTRA_C="$EXTRA_C -femulated-tls"; fi

CXX_LINK=""
STATIC_CXX="$("$CXX_BIN" -print-file-name=libc++_static.a 2>/dev/null || true)"
if [ -f "$STATIC_CXX" ]; then
  CXX_LINK="-static-libstdc++"
fi

# -----------------------------------------------------------------------------
# 5. Fetch Engine Source
# -----------------------------------------------------------------------------
# One source folder per engine + version, so switching versions never mixes patched trees or stale objects.
SRC_DIR="$WORK_DIR/src-$ENGINE-$REF_SLUG"
# Re-use the old single-folder download when it is the default branch (saves a long clone on a phone).
if [ "$REF_KIND" != local ] && [ "$REF" = "$DEFAULT_REF" ] && [ ! -d "$SRC_DIR/.git" ] && [ -d "$WORK_DIR/src-$ENGINE/.git" ]; then
  mv "$WORK_DIR/src-$ENGINE" "$SRC_DIR"
fi

if [ "$REF_KIND" = local ]; then
  say "Copying local source $LOCAL_SRC -> $SRC_DIR (your folder is not modified)..."
  mkdir -p "$SRC_DIR"
  if command -v rsync >/dev/null 2>&1; then
    rsync -a --delete --exclude '/build*' --exclude '/.cache' "$LOCAL_SRC"/ "$SRC_DIR"/
  else
    rm -rf "$SRC_DIR"; mkdir -p "$SRC_DIR"; cp -a "$LOCAL_SRC"/. "$SRC_DIR"/
  fi
  if [ -d "$SRC_DIR/.git" ]; then
    git -C "$SRC_DIR" submodule update --init --recursive --depth 1 >/dev/null 2>&1 || true
  fi
else
  # Work out how git must fetch the requested version.
  remote_has() { git ls-remote --exit-code "$1" "$REPO_URL" "$2" >/dev/null 2>&1; }
  FETCH_SPEC="$REF"
  if [ "$REF_KIND" = auto ] && [ "${NO_UPDATE:-0}" != 1 ]; then
    if   remote_has --heads "refs/heads/$REF"; then REF_KIND=branch
    elif remote_has --tags  "refs/tags/$REF";  then REF_KIND=tag
    else REF_KIND=commit; fi
  fi
  case "$REF_KIND" in
    branch) FETCH_SPEC="refs/heads/$REF" ;;
    tag)    FETCH_SPEC="refs/tags/$REF" ;;
  esac
  if [ "$REF_KIND" = branch ] || [ "$REF_KIND" = tag ]; then
    if [ "${NO_UPDATE:-0}" != 1 ]; then
      rc=0; git ls-remote --exit-code "$REPO_URL" "$FETCH_SPEC" >/dev/null 2>&1 || rc=$?
      [ "$rc" != 2 ] || die "$REF_KIND '$REF' does not exist in $REPO_URL. List them with:  ./build-android.sh -e $ENGINE --list"
      [ "$rc" = 0 ] || warn "could not reach $REPO_URL to verify '$REF' (continuing)."
    fi
  fi

  if [ ! -d "$SRC_DIR/.git" ]; then
    say "Downloading $ENGINE ($REF_KIND $REF) from $REPO_URL..."
    rm -rf "$SRC_DIR"
    if [ "$REF_KIND" = branch ] || [ "$REF_KIND" = tag ]; then
      git clone --depth 1 --branch "$REF" --recursive "$REPO_URL" "$SRC_DIR" \
        || { rm -rf "$SRC_DIR"; die "git clone of $REF_KIND '$REF' failed."; }
    else
      mkdir -p "$SRC_DIR"
      git -C "$SRC_DIR" init -q && git -C "$SRC_DIR" remote add origin "$REPO_URL" \
        || { rm -rf "$SRC_DIR"; die "git init failed."; }
      if git -C "$SRC_DIR" fetch --depth 1 origin "$REF"; then
        git -C "$SRC_DIR" checkout -q FETCH_HEAD || { rm -rf "$SRC_DIR"; die "checkout of '$REF' failed."; }
      else
        warn "server refused a shallow fetch of '$REF'; fetching the full history (slow)..."
        git -C "$SRC_DIR" fetch -q origin '+refs/heads/*:refs/remotes/origin/*' '+refs/tags/*:refs/tags/*' \
          || { rm -rf "$SRC_DIR"; die "fetch failed."; }
        git -C "$SRC_DIR" checkout -q "$REF" 2>/dev/null \
          || { rm -rf "$SRC_DIR"; die "'$REF' is not a branch, tag or commit of $REPO_URL (see: ./build-android.sh -e $ENGINE --list)."; }
      fi
      git -C "$SRC_DIR" submodule update --init --recursive --depth 1 || warn "submodule update failed"
    fi
  elif [ "${NO_UPDATE:-0}" = 1 ]; then
    say "Re-using $SRC_DIR (NO_UPDATE=1)"
  else
    say "Updating $SRC_DIR to $REF_KIND $REF..."
    # -f drops the Android patches of the last run; patch-engine.sh below applies them again.
    if git -C "$SRC_DIR" fetch --depth 1 origin "$FETCH_SPEC" && git -C "$SRC_DIR" checkout -q -f FETCH_HEAD; then
      git -C "$SRC_DIR" submodule update --init --recursive --depth 1 || warn "submodule update failed"
    else
      warn "could not update from $REPO_URL - building what is already in $SRC_DIR"
    fi
  fi
fi

COMMIT_SHA="$(git -C "$SRC_DIR" rev-parse --short=7 HEAD 2>/dev/null || echo local)"
# A --depth 1 clone has no tags, so "git describe" fails and the banner says "<unknown version>".
# UpdateRevision.cmake honours GIT_DESCRIBE; give it a real version string (the tag itself for releases).
if [ "$REF_KIND" = tag ]; then export GIT_DESCRIBE="$REF"
else export GIT_DESCRIBE="${ENGINE}-${REF_SLUG}-${COMMIT_SHA}"; fi
echo "Source: $ENGINE  $REF_KIND $REF  ($COMMIT_SHA)"

# Android fixes (shared-library target, lzma ARM32, ZMusic/FluidSynth, ZWidget...). Idempotent.
[ -f "$ROOT/tools/patch-engine.sh" ] || die "tools/patch-engine.sh missing - the engine will not build correctly for Android."
bash "$ROOT/tools/patch-engine.sh" "$SRC_DIR" || die "patch-engine.sh failed; without it the engine builds as an executable and SDL_main is never exported (black screen)."
# Hard verification: without the null-check the engine SIGSEGVs in Joy_ResetRumbleMapping (fault addr 0x34).
# Newer engines (lzdoom 4.14.4+) have no haptics/rumble code, so there is nothing to patch or verify.
JOY_CPP="$SRC_DIR/src/common/platform/posix/sdl/i_joystick.cpp"
if [ -f "$JOY_CPP" ] && grep -q -E 'SDL_INIT_HAPTIC|Rumble' "$JOY_CPP"; then
  grep -q 'ANDROID_JOY_NULLCHECK' "$JOY_CPP" \
    || die "i_joystick.cpp patch did not apply - Joy_ResetRumbleMapping will crash (see crash.log fault addr 0x34)."
fi
# The patch must remove only i_module.cpp from src/CMakeLists.txt. Compare the set of .cpp
# entries against upstream instead of counting diff lines (the shared-library rewrite alone
# accounts for dozens of legitimate changes).
if [ -d "$SRC_DIR/.git" ] && [ "$REF_KIND" != local ]; then
  missing="$(git -C "$SRC_DIR" show HEAD:src/CMakeLists.txt \
    | grep -oE '[A-Za-z0-9_/.-]+\.cpp' | sort -u \
    | while read -r f; do
        [ "$f" = "common/utility/i_module.cpp" ] && continue
        grep -qF "$f" "$SRC_DIR/src/CMakeLists.txt" || echo "$f"
      done)"
  [ -z "$missing" ] || die "src/CMakeLists.txt lost source files during patching: $missing  (run: git -C $SRC_DIR checkout -- src/CMakeLists.txt and re-patch)"
fi

# Heal export-entry.map + the --undefined pins in src/CMakeLists.txt so they match the entry
# symbol the tree actually defines (SDL_main in LZDoom/GZDoom). Any stale pin from a previous
# patch run on a different tree would fail the link with:
#   version script assignment of 'global' to symbol 'main' failed: symbol not defined
# Detect the entry symbol the tree actually defines (SDL_main on LZDoom/GZDoom, main/_Z4mainiPPc on very old trees).
IMAIN="$SRC_DIR/src/common/platform/posix/sdl/i_main.cpp"
# LZDoom/GZDoom use SDL_main for SDL's Android native entry point.
# Do not infer `main` from comments, declarations, or helper calls: exporting a
# symbol absent from the final shared object makes ld.lld reject the version script.
ENTRY_SYMS=""
if [ -f "$IMAIN" ]; then
  # SDL2's SDL_main.h rewrites source-level `main` to `SDL_main` on Android.
  # The optional ZDOOM_ENTRY_ATTR token is between the return type and function name.
  if grep -qE '^[[:space:]]*(extern[[:space:]]+"C"[[:space:]]+)?(int|auto)[[:space:]]+(ZDOOM_ENTRY_ATTR[[:space:]]+)?(SDL_main|main)[[:space:]]*\(' "$IMAIN"; then
    ENTRY_SYMS="SDL_main"
  else
    die "Could not find a main()/SDL_main() definition in $IMAIN; refusing to generate a guessed export map."
  fi
fi
[ -n "$ENTRY_SYMS" ] || die "Missing engine entry source: $IMAIN"
say "Entry symbol(s) defined by the tree: $ENTRY_SYMS"

# 1. export-entry.map: only those symbols.
{
  echo '{'
  echo '  global:'
  for s in $ENTRY_SYMS; do echo "    $s;"; done
  echo '  local:'
  echo '    *;'
  echo '};'
} > "$SRC_DIR/export-entry.map"
echo "wrote $SRC_DIR/export-entry.map"

# 2. Strip EVERY --undefined pin AND every # zdoom-entry-defsym block from src/CMakeLists.txt.
#    The pins now come from CMAKE_SHARED_LINKER_FLAGS below, so a stale pin in the file can never
#    survive a re-run on a different tree. This is what fixes:
#      version script assignment of 'global' to symbol 'main' failed: symbol not defined
python3 - "$SRC_DIR/src/CMakeLists.txt" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
while True:
    start = s.find("# zdoom-entry-defsym")
    if start < 0:
        break
    end = s.find("endif()", start)
    if end < 0:
        end = s.find("endif (", start)
    if end < 0:
        s = s[:start]
        break
    end = s.find("\n", end)
    s = s[:start] if end < 0 else s[:start] + s[end+1:]
s = re.sub(r'^[ \t]*"?LINKER:--undefined=[^"\n]*"?[ \t]*\n', '', s, flags=re.M)
s = re.sub(r'^[ \t]*"?-Xlinker[ \t]+--undefined=[^"\n]*"?[ \t]*\n', '', s, flags=re.M)
s = re.sub(r'^[ \t]*"?--undefined=[^"\n]*"?[ \t]*\n', '', s, flags=re.M)
open(p, "w").write(s)
print("stripped all --undefined pins from src/CMakeLists.txt")
PY

# 3. Sanity: no stale pin may remain.
if grep -nE 'LINKER:--undefined|--undefined=' "$SRC_DIR/src/CMakeLists.txt"; then
  die "stale --undefined pins survived the strip in src/CMakeLists.txt"
fi
echo "verified: src/CMakeLists.txt has no --undefined pins (they will come from CMAKE_SHARED_LINKER_FLAGS)"

# -----------------------------------------------------------------------------
# 6. Build SDL2 for ANDROID (not the Termux desktop SDL: that one needs X11/Wayland and has no SDL_main glue)
# -----------------------------------------------------------------------------
SDL_REF="release-2.30.0"
SDL_DIR="$WORK_DIR/SDL-src"
SDL_BUILD_DIR="$WORK_DIR/build-sdl-$ABI"
SDL_INSTALL="$WORK_DIR/sdl-install-$ABI"
# Libraries a correct Android build may depend on (everything else would be missing at runtime).
ANDROID_OK=" libc.so libm.so libdl.so liblog.so libandroid.so libEGL.so libGLESv1_CM.so libGLESv2.so libGLESv3.so libOpenSLES.so libz.so libjnigraphics.so libstdc++.so libvulkan.so libmediandk.so libnativewindow.so libaaudio.so libSDL2.so libSDL2.so.0 libc++_shared.so libopenal.so "
bad_needed() {   # prints NEEDED entries that Android does not provide
  for d in $("$READELF" -d "$1" 2>/dev/null | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
    case "$ANDROID_OK" in *" $d "*) ;; *) echo "$d" ;; esac
  done
}

if [ ! -f "$SDL_INSTALL/lib/libSDL2.so" ]; then
  say "Building SDL ${SDL_REF#release-} for Android..."
  if [ ! -f "$SDL_DIR/src/SDL.c" ]; then
    rm -rf "$SDL_DIR"
    git clone --depth 1 --branch "$SDL_REF" https://github.com/libsdl-org/SDL.git "$SDL_DIR"
  fi
  bash "$ROOT/tools/patch-sdl.sh" "$SDL_DIR" || die "patching SDL failed."      # no NDK needed, ALooper_pollAll -> pollOnce
  rm -rf "$SDL_BUILD_DIR" "$SDL_INSTALL"
  cmake -S "$SDL_DIR" -B "$SDL_BUILD_DIR" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_COMPILER="$CC_BIN" \
    -DCMAKE_CXX_COMPILER="$CXX_BIN" \
    -DCMAKE_C_FLAGS="$EXTRA_C" \
    -DCMAKE_CXX_FLAGS="$EXTRA_C" \
    -DCMAKE_SHARED_LINKER_FLAGS="$LIBDIRS" \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DANDROID=ON \
    -DSDL_SHARED=ON -DSDL_STATIC=OFF -DSDL_TEST=OFF \
    -DSDL_X11=OFF -DSDL_WAYLAND=OFF -DSDL_KMSDRM=OFF -DSDL_ALSA=OFF -DSDL_PULSEAUDIO=OFF \
    -DSDL_JACK=OFF -DSDL_PIPEWIRE=OFF -DSDL_SNDIO=OFF -DSDL_OSS=OFF -DSDL_ARTS=OFF -DSDL_ESD=OFF \
    -DSDL_OPENSLES=ON -DSDL_AAUDIO=ON \
    -DSDL_SYSTEM_ICONV=OFF -DSDL_LIBICONV=OFF \
    -DCMAKE_INSTALL_PREFIX="$SDL_INSTALL"
  ninja -C "$SDL_BUILD_DIR" -j"$JOBS" || die "SDL build failed."
  cmake --install "$SDL_BUILD_DIR" >/dev/null
  # Installed headers live in include/SDL2/ (the engine does #include <SDL2/SDL.h>).
fi
[ -f "$SDL_INSTALL/lib/libSDL2.so" ] || die "libSDL2.so was not produced."
BAD="$(bad_needed "$SDL_INSTALL/lib/libSDL2.so" | tr '\n' ' ')"
if [ -n "$BAD" ]; then
  rm -rf "$SDL_INSTALL" "$SDL_BUILD_DIR"
  die "SDL2 still needs libraries Android does not have: $BAD  (send me this line + the output of: readelf -d $SDL_LIB | grep NEEDED)"
fi
SDL_LIB="$SDL_INSTALL/lib/libSDL2.so"

# -----------------------------------------------------------------------------
# 6b. Build ZMusic (static, no FluidSynth/GLib, no ALSA). lzdoom does find_package(ZMusic), so a desktop
#     libzmusic.so would otherwise be picked up and become a runtime dependency (libzmusic.so.1 / libasound.so).
# -----------------------------------------------------------------------------
ZM_REF="${ZMUSIC_REF:-1.3.0}"          # lzdoom master needs >= 1.2.0 (zmusic_adl_gain / opl_gain / opn_gain config keys)
ZM_SRC="$WORK_DIR/zmusic-src"
ZM_BUILD="$WORK_DIR/build-zmusic-$ABI"
ZM_LIBS_FILE="$ZM_BUILD/zmusic-libs.txt"
# A cache built from a different ZMusic version (e.g. the old 1.1.12) is thrown away.
if [ -f "$WORK_DIR/.zmusic-ref" ] && [ "$(cat "$WORK_DIR/.zmusic-ref")" != "$ZM_REF" ]; then
  say "ZMusic version changed -> rebuilding ZMusic $ZM_REF"
  rm -rf "$ZM_SRC" "$ZM_BUILD"
elif [ ! -f "$WORK_DIR/.zmusic-ref" ] && [ -f "$ZM_SRC/include/zmusic.h" ] && ! grep -q zmusic_opl_gain "$ZM_SRC/include/zmusic.h"; then
  say "Old ZMusic cache detected -> rebuilding ZMusic $ZM_REF"
  rm -rf "$ZM_SRC" "$ZM_BUILD"
fi
if [ ! -f "$ZM_LIBS_FILE" ]; then
  say "Building ZMusic $ZM_REF (static) for Android..."
  if [ ! -f "$ZM_SRC/source/CMakeLists.txt" ]; then
    rm -rf "$ZM_SRC"
    git clone --depth 1 --branch "$ZM_REF" https://github.com/ZDoom/ZMusic.git "$ZM_SRC" ||
      die "Could not fetch ZMusic $ZM_REF."
  fi
  bash "$ROOT/tools/patch-zmusic.sh" "$ZM_SRC" || die "patching ZMusic failed."
  rm -rf "$ZM_BUILD"
  cmake -S "$ZM_SRC" -B "$ZM_BUILD" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_COMPILER="$CC_BIN" \
    -DCMAKE_CXX_COMPILER="$CXX_BIN" \
    -DCMAKE_C_FLAGS="$EXTRA_C" \
    -DCMAKE_CXX_FLAGS="$EXTRA_C" \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DBUILD_SHARED_LIBS=OFF \
    -DCMAKE_DISABLE_FIND_PACKAGE_ALSA=ON \
    -DCMAKE_DISABLE_FIND_PACKAGE_SndFile=ON \
    -DCMAKE_DISABLE_FIND_PACKAGE_MPG123=ON || die "ZMusic configure failed."
  ninja -C "$ZM_BUILD" -j"$JOBS" zmusic || die "ZMusic build failed."
  # zmusic's helper libs (adl, oplsynth, opn, timidity, wildmidi, ...) are separate .a files: link them all.
  ( cd "$ZM_BUILD" && find . -name '*.a' ! -name 'libzmusiclite.a' | sort | sed "s#^\./#$ZM_BUILD/#" ) > "$ZM_LIBS_FILE"
  grep -q 'libzmusic\.a$' "$ZM_LIBS_FILE" || die "libzmusic.a was not produced."
  echo "$ZM_REF" > "$WORK_DIR/.zmusic-ref"
fi
# Only the archive files go into ZMUSIC_LIBRARIES.
ZM_LIBS="$(paste -sd';' "$ZM_LIBS_FILE")"
# Wrap them with --start-group/--end-group via the linker flags instead.
ZM_GROUP_FLAGS="-Wl,--start-group $(tr '\n' ' ' < "$ZM_LIBS_FILE") -Wl,--end-group"
echo "ZMusic static libs: $(wc -l < "$ZM_LIBS_FILE") files"

# -----------------------------------------------------------------------------
# 6c. Build OpenAL Soft (static, OpenSL ES backend). ZDoom-family engines have NO other sound backend: with
#     OpenAL disabled (the old -DCMAKE_DISABLE_FIND_PACKAGE_OpenAL=ON) CMake sets NO_OPENAL and the engine
#     runs completely silent. Linked statically so there is no libopenal.so.1 name for dlopen to miss.
# -----------------------------------------------------------------------------
AL_REF="${OPENAL_REF:-1.23.1}"
AL_SRC="$WORK_DIR/openal-src"
AL_BUILD="$WORK_DIR/build-openal-$ABI"
AL_INSTALL="$WORK_DIR/openal-install-$ABI"
if [ ! -f "$AL_INSTALL/lib/libopenal.a" ]; then
  say "Building OpenAL Soft $AL_REF (static, OpenSL ES) for Android..."
  if [ ! -f "$AL_SRC/CMakeLists.txt" ]; then
    rm -rf "$AL_SRC"
    git clone --depth 1 --branch "$AL_REF" https://github.com/kcat/openal-soft.git "$AL_SRC" ||
      die "Could not fetch OpenAL Soft $AL_REF."
  fi
  rm -rf "$AL_BUILD" "$AL_INSTALL"
  cmake -S "$AL_SRC" -B "$AL_BUILD" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_COMPILER="$CC_BIN" \
    -DCMAKE_CXX_COMPILER="$CXX_BIN" \
    -DCMAKE_C_FLAGS="$EXTRA_C" \
    -DCMAKE_CXX_FLAGS="$EXTRA_C" \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DANDROID=ON \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DALSOFT_RTKIT=OFF -DALSOFT_REQUIRE_RTKIT=OFF \
    -DLIBTYPE=STATIC \
    -DALSOFT_UTILS=OFF -DALSOFT_EXAMPLES=OFF -DALSOFT_TESTS=OFF -DALSOFT_INSTALL=ON \
    -DALSOFT_BACKEND_OPENSL=ON -DALSOFT_REQUIRE_OPENSL=ON \
    -DALSOFT_BACKEND_ALSA=OFF -DALSOFT_BACKEND_PULSEAUDIO=OFF -DALSOFT_BACKEND_PIPEWIRE=OFF \
    -DALSOFT_BACKEND_JACK=OFF -DALSOFT_BACKEND_OSS=OFF -DALSOFT_BACKEND_PORTAUDIO=OFF \
    -DALSOFT_BACKEND_SNDIO=OFF -DALSOFT_BACKEND_SDL2=OFF -DALSOFT_BACKEND_WAVE=OFF \
    -DCMAKE_INSTALL_PREFIX="$AL_INSTALL" || die "OpenAL Soft configure failed - see the CMake error above (OpenSL ES headers come from: pkg install ndk-sysroot)."
  ninja -C "$AL_BUILD" -j"$JOBS" || die "OpenAL Soft build failed."
  cmake --install "$AL_BUILD" >/dev/null || die "OpenAL Soft install failed."
fi
[ -f "$AL_INSTALL/lib/libopenal.a" ] || die "libopenal.a was not produced."
# static OpenAL needs the Android audio + log libraries at the engine link step.
# OPENAL_LIBRARY must be the archive ONLY (CMake treats its value as a file path list;
# putting "OpenSLES"/"log" here makes Ninja look for files named OpenSLES/log).
AL_LIBS="$AL_INSTALL/lib/libopenal.a"
AL_EXTRA_LIBS="-lOpenSLES -llog"
echo "OpenAL Soft: $AL_INSTALL/lib/libopenal.a (+ $AL_EXTRA_LIBS)"

# -----------------------------------------------------------------------------
# 7. Configure & Compile Engine
# -----------------------------------------------------------------------------
say "Configuring CMake for $ENGINE..."
BUILD_DIR="$WORK_DIR/build-$ENGINE-$REF_SLUG-$ABI"
mkdir -p "$BUILD_DIR"

# libvpx: prefer the static archive so the engine has no libvpx.so dependency.
# If only libvpx.so is installed, the engine will link it and the bad_needed check
# below will fail the build ("still needs libraries Android does not have: libvpx.so").
# That is intentional -- fix it with: pkg install libvpx-static (or rebuild the .a).
VPX_ARGS=()
if [ -f "$PREFIX_DIR/lib/libvpx.a" ]; then
  VPX_ARGS=(-DVPX_INCLUDE_DIR="$PREFIX_DIR/include" -DVPX_LIBRARIES="$PREFIX_DIR/lib/libvpx.a")
fi

# Do not add --undefined pins: they can preserve a nonexistent entry symbol and
# conflict with the version script. i_main.cpp marks the real entry as used.
ENTRY_UNDEF_FLAGS=""
CMAKE_OPTS=(
  -G Ninja
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_C_COMPILER="$CC_BIN"
  -DCMAKE_CXX_COMPILER="$CXX_BIN"
  -DCMAKE_C_FLAGS="$EXTRA_C"
  -DCMAKE_CXX_FLAGS="$EXTRA_C $CXX_LINK"
  -DCMAKE_SHARED_LINKER_FLAGS="$LIBDIRS $ZM_GROUP_FLAGS -rdynamic $AL_EXTRA_LIBS $ENTRY_UNDEF_FLAGS"
  -DCMAKE_MODULE_LINKER_FLAGS="$LIBDIRS $ZM_GROUP_FLAGS -rdynamic $AL_EXTRA_LIBS $ENTRY_UNDEF_FLAGS"
  -DCMAKE_EXE_LINKER_FLAGS="$LIBDIRS $ZM_GROUP_FLAGS -rdynamic $AL_EXTRA_LIBS $ENTRY_UNDEF_FLAGS"
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DBUILD_SHARED_LIBS=OFF
  -DNO_ASM=ON
  -DNO_OPENMP=ON
  -DHAVE_GLES2=ON
  -DHAVE_VULKAN=OFF
  -DNO_GTK=ON
  -DDYN_OPENAL=OFF
  -DFORCE_INTERNAL_ZLIB=OFF
  -DSDL2_INCLUDE_DIR="$SDL_INSTALL/include"
  -DSDL2_LIBRARY="$SDL_LIB"
  -DZMUSIC_INCLUDE_DIR="$ZM_SRC/include"
  -DZMUSIC_LIBRARIES="$ZM_LIBS"
  -DCMAKE_IGNORE_PATH="$PREFIX_DIR/lib;$PREFIX_DIR/include"
  -DOPENAL_LIBRARY="$AL_LIBS"
  -DOPENAL_INCLUDE_DIR="$AL_INSTALL/include/AL"
  "${VPX_ARGS[@]}"
)

# Entry symbols were healed above (step 5 / 5b). Just scrub stale link rules and configure fresh.
find "$BUILD_DIR" -name link.txt -delete 2>/dev/null || true
rm -f "$BUILD_DIR/src/$LIB_NAME" 2>/dev/null || true
# Clear cached linker flags from older builds that pinned main/_Z4mainiPPc.
rm -f "$BUILD_DIR/CMakeCache.txt" "$BUILD_DIR/CMakeFiles/cmake.check_cache"
cmake -S "$SRC_DIR" -B "$BUILD_DIR" "${CMAKE_OPTS[@]}"
if grep -iE '^ZMUSIC_(LIBRARY|LIBRARIES|DIR):' "$BUILD_DIR/CMakeCache.txt" | grep -qE '\.so|'"$PREFIX_DIR"''; then
  grep -iE '^ZMUSIC_' "$BUILD_DIR/CMakeCache.txt"
  die "CMake resolved ZMusic to a shared/system library. Remove $PREFIX_DIR/lib/libzmusic.so* or fix ZMUSIC_* vars."
fi

say "Compiling $ENGINE (Ninja -j$JOBS)..."
ninja -C "$BUILD_DIR" -j"$JOBS" || die "Compilation failed."

SO_PATH="$BUILD_DIR/$LIB_NAME"
if [ ! -f "$SO_PATH" ]; then
  SO_PATH="$(find "$BUILD_DIR" -maxdepth 3 -name "$LIB_NAME" | head -n1 || true)"
  # A fork may rename the target (ZDOOM_EXE_NAME): accept any lib*zdoom.so the build produced.
  [ -n "$SO_PATH" ] || SO_PATH="$(find "$BUILD_DIR" -maxdepth 3 -name 'lib*zdoom*.so' | head -n1 || true)"
  [ -z "$SO_PATH" ] || [ "$(basename "$SO_PATH")" = "$LIB_NAME" ] || { warn "build produced $(basename "$SO_PATH") instead of $LIB_NAME"; LIB_NAME="$(basename "$SO_PATH")"; }
fi
[ -n "$SO_PATH" ] && [ -f "$SO_PATH" ] || die "$LIB_NAME was not produced by the build."

# Hard requirement: SDL's nativeRunMain dlsym()s this symbol. If it is missing, the engine loads,
# returns immediately and the activity closes -> black screen with no dialog.
SYMS="$("$READELF" --dyn-syms -W "$SO_PATH" 2>/dev/null || true)"
if ! printf '%s\n' "$SYMS" | awk '$4=="FUNC" && ($5=="GLOBAL"||$5=="WEAK") && $8=="SDL_main"{f=1} $4=="FUNC" && ($5=="GLOBAL"||$5=="WEAK") && ($8=="main"||$8=="_Z4mainiPPc"){f=1} END{exit !f}'; then
  printf '%s\n' "$SYMS" | grep -iE 'main' | head -20
  die "$LIB_NAME exports neither SDL_main nor main (globally). Rebuild with patch-engine.sh applied and --undefined pins."
fi

# Nothing desktop-only may remain: libX11, libwayland, libzmusic.so, libasound.so ... would not load on Android.
BAD="$(bad_needed "$SO_PATH" | tr '\n' ' ')"
[ -z "$BAD" ] || die "$LIB_NAME still depends on libraries Android does not have: [$BAD] (inspect with: readelf -d $SO_PATH | grep NEEDED)"

# Dynamic ZMusic/ALSA MUST be gone: a system libzmusic.so (desktop, needs libasound.so) makes the engine
# die at music init with "Failed to exec debug process". Fail the build instead of shipping it.
if "$READELF" -d "$SO_PATH" 2>/dev/null | grep -E 'NEEDED.*lib(zmusic|asound)'; then
  "$READELF" -d "$SO_PATH" | grep NEEDED
  die "$LIB_NAME still links a dynamic libzmusic/libasound. Remove any system libzmusic from $PREFIX_DIR or fix ZMUSIC_* variables (see CMAKE_IGNORE_PATH)."
fi
echo "OK: $LIB_NAME only needs Android system libraries + libSDL2.so (static ZMusic, no ALSA)"

# -----------------------------------------------------------------------------
# 8. Package Distribution ZIP & Bundle Shared Library Dependencies
# -----------------------------------------------------------------------------
say "Packaging for DoomLauncher..."
STAGE_DIR="$WORK_DIR/stage-$ENGINE-$ABI"
rm -rf "$STAGE_DIR"
mkdir -p "$STAGE_DIR"

# Copy primary artifacts
cp "$SO_PATH" "$STAGE_DIR/$LIB_NAME"
cp "$SDL_LIB" "$STAGE_DIR/libSDL2.so"


# Bundle dynamic library dependencies (so DoomLauncher can dlopen them safely)
SYSTEM_LIBS=" libc.so libm.so libdl.so liblog.so libandroid.so libEGL.so libGLESv1_CM.so libGLESv2.so libGLESv3.so libOpenSLES.so libz.so libjnigraphics.so libstdc++.so libvulkan.so libmediandk.so libnativewindow.so libaaudio.so libcamera2ndk.so libbinder_ndk.so libsync.so libOpenMAXAL.so "
# libc++_shared.so is NOT an Android system lib: it must ship next to liblzdoom.so.
# (Handled by the normal dependency walk below; just don't list it as system.)
needed_of() { "$READELF" -d "$1" 2>/dev/null | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'; }

queue=()
for so in "$STAGE_DIR"/*.so; do
  [ -f "$so" ] && queue+=("$so")
done
seen=" "

while [ ${#queue[@]} -gt 0 ]; do
  cur="${queue[0]}"
  queue=("${queue[@]:1}")
  for dep in $(needed_of "$cur"); do
    case "$SYSTEM_LIBS" in *" $dep "*) continue ;; esac
    case "$seen" in *" $dep "*) continue ;; esac
    seen="$seen$dep "
    
    src=""
    if [ -f "$STAGE_DIR/$dep" ]; then
      continue
    elif [ -f "$PREFIX_DIR/lib/$dep" ]; then
      src="$PREFIX_DIR/lib/$dep"
    elif [ -f "$WORK_DIR/$dep" ]; then
      src="$WORK_DIR/$dep"
    else
      # Search the entire build directory for internal libs like libzmusic.so.1
      src="$(find "$BUILD_DIR" -name "$dep" -type f | head -n1 || true)"
    fi

    if [ -n "$src" ]; then
      cp -L "$src" "$STAGE_DIR/$dep"
      echo "  -> Bundled dependency: $dep"
      queue+=("$STAGE_DIR/$dep")
    else
      # If it asks for libSDL2.so.0, just copy our libSDL2.so to that name
      if [ "$dep" = "libSDL2.so.0" ] && [ -f "$STAGE_DIR/libSDL2.so" ]; then
        cp -L "$STAGE_DIR/libSDL2.so" "$STAGE_DIR/libSDL2.so.0"
        echo "  -> Bundled dependency: libSDL2.so.0 (copy of libSDL2.so)"
      else
        warn "Dependency '$dep' required by $(basename "$cur") was not found in system paths."
      fi
    fi
  done
done

# Android only loads plain "libname.so". Rename any libfoo.so.N to libfoo.so and rewrite the versioned
# DT_NEEDED/DT_SONAME entries inside the ELFs so they match (fixes: library "libzmusic.so.1" not found).
python3 - "$STAGE_DIR" <<'PYEOF'
import os, re, struct, sys
d = sys.argv[1]
ver = re.compile(r'^(.*\.so)\.[0-9]+(\.[0-9]+)*$')
for n in sorted(os.listdir(d)):
    m = ver.match(n)
    if m and not os.path.exists(os.path.join(d, m.group(1))):
        os.rename(os.path.join(d, n), os.path.join(d, m.group(1))); print("  -> renamed", n, "->", m.group(1))
def fix(path):
    b = bytearray(open(path, 'rb').read())
    if b[:4] != b'\x7fELF': return
    is64 = b[4] == 2
    u = lambda f, o: struct.unpack_from('<' + f, b, o)[0]
    if is64: phoff, phes, phn = u('Q', 32), u('H', 54), u('H', 56)
    else:    phoff, phes, phn = u('I', 28), u('H', 42), u('H', 44)
    loads, dyn = [], None
    for i in range(phn):
        o = phoff + i * phes; t = u('I', o)
        if is64: off, va, fs = u('Q', o+8), u('Q', o+16), u('Q', o+32)
        else:    off, va, fs = u('I', o+4), u('I', o+8), u('I', o+16)
        if t == 1: loads.append((va, off, fs))
        if t == 2: dyn = (off, fs)
    if not dyn: return
    es = 16 if is64 else 8; strva = None; ents = []
    for o in range(dyn[0], dyn[0] + dyn[1], es):
        tag, val = (struct.unpack_from('<qQ', b, o) if is64 else struct.unpack_from('<iI', b, o))
        if tag == 0: break
        if tag == 5: strva = val
        if tag in (1, 14): ents.append((tag, val))
    stroff = next((va_off + strva - va for va, va_off, fs in loads if va <= strva < va + fs), None) if strva is not None else None
    if stroff is None: return
    for tag, val in ents:
        at = stroff + val; end = b.index(0, at); name = b[at:end].decode()
        m = ver.match(name)
        if not m: continue
        base = m.group(1)
        if tag == 14 and base != os.path.basename(path): continue
        if tag == 1 and not os.path.exists(os.path.join(d, base)) and base not in ("libc.so","libm.so","libdl.so","liblog.so","libandroid.so","libz.so","libstdc++.so","libEGL.so","libGLESv2.so","libGLESv1_CM.so","libGLESv3.so","libOpenSLES.so"): continue
        b[at + len(base)] = 0; print("  -> %s: %s %s -> %s" % (os.path.basename(path), "SONAME" if tag == 14 else "NEEDED", name, base))
    open(path, 'wb').write(b)
for n in sorted(os.listdir(d)):
    if n.endswith('.so'): fix(os.path.join(d, n))
PYEOF

# Drop leftover versioned copies (the ELFs now reference the plain names)
for f in "$STAGE_DIR"/*.so.[0-9]*; do
  [ -e "$f" ] || continue
  base="${f%.so.*}.so"
  [ -f "$base" ] && rm -f "$f"
done

# Keep an UNSTRIPPED copy next to the stage dir (not inside it, so it is never imported into the app). Crash logs show
# only "liblzdoom.so+0xOFFSET"; tools/where.sh turns those offsets into function names using this file.
cp "$STAGE_DIR/$LIB_NAME" "$WORK_DIR/$LIB_NAME.unstripped" 2>/dev/null \
  && echo "Unstripped copy for crash symbolication: $WORK_DIR/$LIB_NAME.unstripped (use: tools/where.sh $WORK_DIR/$LIB_NAME.unstripped 0xOFFSET ...)"

# Strip all staged ELF shared libraries
if [ -n "$STRIP_BIN" ]; then
  find "$STAGE_DIR" -maxdepth 1 -name "*.so" -exec "$STRIP_BIN" --strip-unneeded {} + 2>/dev/null || true
fi

# OpenAL Soft is linked statically (DYN_OPENAL=OFF), so no libopenal.so has to ship. Verify it really got in:
# if CMake silently fell back to NO_OPENAL the engine would be completely silent.
if ! grep -aq 'OpenAL Soft' "$SO_PATH"; then
  warn "OpenAL Soft not found inside $LIB_NAME: the engine was built WITHOUT OpenAL and will have NO SOUND."
else
  echo "OK: OpenAL Soft is linked into $LIB_NAME"
fi

# ---- Android 6.0+ (API 23) compatibility check (informational, never fails the build) ------------------------
# 1) native ELF TLS (PT_TLS) does not load on Android < 9.  2) libc functions added after API 23 are missing on
# Android 6 and make dlopen fail with 'cannot locate symbol'. The list is the common offenders, not exhaustive.
if [ "${SKIP_API_CHECK:-0}" != 1 ]; then
  if "$READELF" -lW "$STAGE_DIR/$LIB_NAME" 2>/dev/null | grep -q ' TLS '; then
    if grep -aq '__emutls_get_address' "$STAGE_DIR/$LIB_NAME"; then
      echo "OK: $LIB_NAME uses emulated TLS (loads on Android 6+)"
    else
      warn "$LIB_NAME has a native TLS segment: it will NOT load on Android 6-8. Rebuild with: EMULATED_TLS=1 ./build-android.sh $ENGINE"
    fi
  fi
  NEW_API_SYMS=" getifaddrs freeifaddrs fseeko ftello aligned_alloc posix_spawn posix_spawnp posix_spawn_file_actions_init iconv iconv_open iconv_close glob globfree getentropy getrandom reallocarray memfd_create nl_langinfo strchrnul pthread_getname_np pthread_cond_clockwait pthread_mutex_clocklock mallinfo2 timespec_get "
  FOUND_NEW=""
  for sym in $("$READELF" --dyn-syms -W "$STAGE_DIR/$LIB_NAME" 2>/dev/null | awk '$7=="UND"{print $8}' | sed 's/@.*//'); do
    case "$NEW_API_SYMS" in *" $sym "*) FOUND_NEW="$FOUND_NEW $sym" ;; esac
  done
  if [ -n "$FOUND_NEW" ]; then
    warn "$LIB_NAME imports libc functions that need Android 7+ / 9+:$FOUND_NEW"
    warn "On Android 6 it fails to load ('cannot locate symbol'). Fine if you only target Android 8+; otherwise avoid/replace those calls."
  else
    echo "OK: no known post-API-23 libc imports in $LIB_NAME"
  fi
fi

# Collect PK3 resources
find "$BUILD_DIR" "$SRC_DIR" -name "*.pk3" -exec cp -u {} "$STAGE_DIR/" \; 2>/dev/null || true
PK3_COUNT="$(find "$STAGE_DIR" -name "*.pk3" | wc -l)"
if [ "$PK3_COUNT" -eq 0 ]; then
  warn "No .pk3 files discovered in build output! DoomLauncher requires engine resource PK3s."
fi

# The launcher only ever loads "liblzdoom.so" (EngineHostActivity), whatever engine it holds. The ELF name is
# irrelevant to the engine itself (it only needs the SDL_main export), so ship every engine under that name.
STAGE_LIB_NAME="${STAGE_LIB_NAME:-liblzdoom.so}"
if [ "$LIB_NAME" != "$STAGE_LIB_NAME" ]; then
  mv "$STAGE_DIR/$LIB_NAME" "$STAGE_DIR/$STAGE_LIB_NAME"
  echo "Renamed $LIB_NAME -> $STAGE_LIB_NAME inside the zip (name the launcher loads)."
fi

# Generate engine descriptor metadata
cat > "$STAGE_DIR/engine.json" <<EOF
{
  "kind": "$ENGINE",
  "ref": "$REF",
  "ref_type": "$REF_KIND",
  "repo": "${REPO_URL}",
  "sha": "$COMMIT_SHA",
  "abi": "$ABI"
}
EOF

# Create release zip archive
ZIP_NAME="engine-${ENGINE}-${REF_SLUG}-${COMMIT_SHA}-${ABI}.zip"
OUT_ZIP="$DIST_DIR/$ZIP_NAME"

(
  cd "$STAGE_DIR"
  zip -9 -r "$OUT_ZIP" ./*
)

SHA256_HASH="$(sha256sum "$OUT_ZIP" | awk '{print $1}')"

say "Build Complete!"
echo "Package : $OUT_ZIP"
echo "Size    : $(du -h "$OUT_ZIP" | cut -f1)"
echo "SHA-256 : $SHA256_HASH"
echo
echo "To test with this launcher on device:"
echo "1. Transfer or copy $ZIP_NAME to your device."
echo "2. Extract the files into:"
echo "   /sdcard/Android/data/com.raylib.zdoom.launcher/files/engine/"
echo "   (then open the app, ENGINE tab -> Re-check)"