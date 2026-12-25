#!/usr/bin/env bash
# check-engine.sh - does tools/patch-engine.sh apply to this engine version? (no NDK / compiler needed)
#   tools/check-engine.sh <gzdoom|lzdoom|uzdoom> [branch|tag|commit]
#   tools/check-engine.sh <engine> -d /path/to/source      (checks a copy of a local folder)
# Downloads a shallow copy into a temp folder, runs patch-engine.sh twice (second run proves it is idempotent)
# and reports the library name the build will produce. Exit code 0 = patches apply.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENGINE="$(echo "${1:-}" | tr '[:upper:]' '[:lower:]')"; shift || true
case "$ENGINE" in
  gzdoom) URL=https://github.com/ZDoom/gzdoom.git;      DEF=master ;;
  lzdoom) URL=https://github.com/drfrag666/lzdoom.git;  DEF=master ;;
  uzdoom) URL=https://github.com/UZDoom/UZDoom.git;     DEF=trunk ;;
  *) echo "usage: $0 <gzdoom|lzdoom|uzdoom> [ref | -d folder]" >&2; exit 2 ;;
esac
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
if [ "${1:-}" = "-d" ]; then
  [ -d "${2:-}" ] || { echo "folder '${2:-}' not found" >&2; exit 2; }
  cp -a "$2"/. "$T/src"; WHAT="folder $2"
else
  REF="${1:-$DEF}"; WHAT="$ENGINE $REF"
  git clone -q --depth 1 --branch "$REF" "$URL" "$T/src" 2>/dev/null || {
    mkdir -p "$T/src" && git -C "$T/src" init -q && git -C "$T/src" remote add origin "$URL" \
      && git -C "$T/src" fetch -q --depth 1 origin "$REF" && git -C "$T/src" checkout -q FETCH_HEAD; } \
    || { echo "FAIL: cannot download $WHAT"; exit 1; }
fi
echo "== checking $WHAT"
bash "$HERE/patch-engine.sh" "$T/src" >"$T/p1.log" 2>&1 || { tail -15 "$T/p1.log"; echo "FAIL: patch-engine.sh does not apply to $WHAT"; exit 1; }
bash "$HERE/patch-engine.sh" "$T/src" >"$T/p2.log" 2>&1 || { tail -15 "$T/p2.log"; echo "FAIL: second run failed (not idempotent) on $WHAT"; exit 1; }
sed 's/^/   /' "$T/p1.log" | grep -E "patched|detected|wrote|nothing" | head -20
NAME="$(sed -n 's/.*set( *ZDOOM_EXE_NAME *"\([^"]*\)".*/\1/p' "$T/src/CMakeLists.txt" | head -1)"
grep -q 'add_library( *zdoom *SHARED' "$T/src/src/CMakeLists.txt" || { echo "FAIL: engine target is not a shared library after patching"; exit 1; }
[ -f "$T/src/export-entry.map" ] || { echo "FAIL: export-entry.map missing"; exit 1; }
echo "OK: patches apply (twice). Build output will be lib${NAME:-?}.so, entry: $(tr -d '\n' < "$T/src/export-entry.map" | grep -o 'SDL_main\|main' | head -1)"
