#!/usr/bin/env bash
# Make SDL 2.30.0's CMake build for Android WITHOUT the NDK.
# Upstream pulls cpu-features.c / cpu-features.h out of ${ANDROID_NDK}/sources. SDL only includes that
# header on 32-bit ARM when getauxval() is missing, and getauxval exists on every API level we target
# (minSdk 26), so the NDK source is simply dropped.
set -euo pipefail
SDL="${1:?usage: patch-sdl.sh <sdl-src-dir>}"
python3 - "$SDL/CMakeLists.txt" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
if "ANDROID_NDK" not in s:
    print("SDL CMakeLists already NDK-free"); sys.exit(0)
# 1) the two cpu-features.c lines (previous attempt pointed these at a file that was never added)
s = re.sub(r'(list\(APPEND SOURCE_FILES \$\{ANDROID_CORE_SOURCES\})[^\n]*\)', r'\1)', s, count=1)
s = re.sub(r'\n[ \t]*set_property\(SOURCE "[^\n]*cpu-features\.c"[^\n]*\)', '', s, count=1)
# 2) the include dir for cpu-features.h
s = re.sub(r'\nif\(ANDROID\)\n[ \t]*target_include_directories\(sdl-build-options INTERFACE "[^\n]*cpufeatures"\)\nendif\(\)\n', '\n', s, count=1)
assert "ANDROID_NDK" not in s and "cpu-features" not in s, "SDL NDK references remain after patch"
open(p, "w").write(s)
print("patched SDL CMakeLists: NDK cpu-features removed")
PY

# Current Termux/NDK headers mark ALooper_pollAll as unavailable ("may ignore wakes, use ALooper_pollOnce").
# Same signature, so swap it everywhere in SDL's Android code.
{ grep -rl 'ALooper_pollAll' "$SDL/src" 2>/dev/null || true; } | while read -r f; do
  sed -i 's/ALooper_pollAll/ALooper_pollOnce/g' "$f"
  echo "patched ALooper_pollAll in ${f#$SDL/}"
done
echo "SDL patch step finished"
