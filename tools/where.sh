#!/usr/bin/env bash
# Resolve "liblzdoom.so+0xOFFSET" crash offsets to function names.
# usage: tools/where.sh <unstripped liblzdoom.so> 0x3dfaa4 0x9f3fbc ...
set -u
SO="${1:?usage: where.sh <unstripped liblzdoom.so> 0xOFFSET...}"; shift
if command -v llvm-addr2line >/dev/null; then
  llvm-addr2line -f -C -i -e "$SO" "$@"
elif command -v addr2line >/dev/null; then
  addr2line -f -C -i -e "$SO" "$@"
else
  NM="$(command -v llvm-nm || command -v nm)"; [ -n "$NM" ] || { echo "need llvm-nm/nm (pkg install binutils)"; exit 1; }
  "$NM" -nC --defined-only "$SO" > /tmp/where.syms
  for a in "$@"; do
    awk -v t="$((a))" 'BEGIN{b=""} { v=strtonum("0x"$1); if (v<=t) b=$0; else {print b; exit} }' /tmp/where.syms
  done
fi
