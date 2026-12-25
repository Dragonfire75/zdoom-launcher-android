#!/usr/bin/env bash
# Patches a ZDoom-family source tree so it builds as an Android shared library (libzdoom.so exporting SDL_main).
# Same fixes the CI workflow used inline; safe to run twice.
set -euo pipefail
SRC="${1:?usage: patch-engine.sh <engine-src-dir>}"
cd "$SRC"

# ZMusic bundles FluidSynth, which hard-requires GLib (not available on Android). Build ZMusic static, without it.
Z=libraries/ZMusic
if [ -d "$Z" ] && [ ! -f "$Z/source/mididevices/music_fluidsynth_stub.cpp" ]; then
  sed -i 's/add_library(zmusic SHARED/add_library(zmusic STATIC/' $Z/source/CMakeLists.txt
  sed -i 's/add_library(zmusiclite SHARED/add_library(zmusiclite STATIC/' $Z/source/CMakeLists.txt
  sed -i '/add_subdirectory(fluidsynth\/src)/d' $Z/thirdparty/CMakeLists.txt
  sed -i 's#mididevices/music_fluidsynth_mididevice\.cpp#mididevices/music_fluidsynth_stub.cpp#' $Z/source/CMakeLists.txt
  sed -i -E '/^target_link_libraries_hidden\(zmusic/ s/[[:space:]]+fluidsynth([[:space:]]*\))/\1/' $Z/source/CMakeLists.txt
  cat > $Z/source/mididevices/music_fluidsynth_stub.cpp <<'CPP'
#include <stdexcept>
#include "zmusic/zmusic_internal.h"
#include "mididevice.h"
// The real definition lived in the FluidSynth device file we just dropped.
// configuration.cpp still reads/writes it, so keep a plain global here.
FluidConfig fluidConfig;
MIDIDevice *CreateFluidSynthMIDIDevice(int samplerate, const char *Args)
{
    throw std::runtime_error("FluidSynth is not available in this Android build");
}
CPP
  if grep -n -i fluidsynth $Z/source/CMakeLists.txt $Z/thirdparty/CMakeLists.txt | grep -v stub; then
    echo "ERROR: FluidSynth references remain after patch"; exit 1
  fi
  echo "patched ZMusic"
else
  echo "ZMusic: nothing to patch"
fi

# Android has no libpthread (it lives in libc): a literal "-lpthread" fails at link.
F=libraries/discordrpc/src/CMakeLists.txt
if [ -f "$F" ]; then
  sed -i -E 's/(target_link_libraries\(discord-rpc PUBLIC) pthread\)/\1)/' "$F"
  if grep -n -E 'discord-rpc.*[ (]pthread' "$F"; then echo "ERROR: pthread link still present in discord-rpc"; exit 1; fi
  echo "patched discord-rpc"
fi

# ZWidget falls into its X11 branch on anything that is not Windows/macOS. Give Android its own branch.
F=libraries/ZWidget/CMakeLists.txt
if [ -f "$F" ] && ! grep -q 'elseif(ANDROID)' "$F"; then
  python3 - "$F" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
marker = "elseif(APPLE)"
assert s.count(marker) >= 1, "elseif(APPLE) not found in ZWidget CMakeLists"
android = (
    "elseif(ANDROID)\n"
    "\tset(ZWIDGET_LIBS ${CMAKE_DL_LIBS})\n"
    "\tset(ZWIDGET_DEFINES -DUNIX -D_UNIX)\n"
    "\tset(ZWIDGET_LINK_OPTIONS -pthread)\n"
    "\tset(SDL2_FOUND TRUE)\n"
)
open(p, "w").write(s.replace(marker, android + marker, 1))
PY
  echo "patched ZWidget"
fi

# 7-Zip's Sha256Opt.c: ARM32 crypto intrinsics are not available; use portable C on arm32 (arm64 keeps the HW path).
F=libraries/lzma/C/Sha256Opt.c
if [ -f "$F" ] && ! grep -q 'MY_CPU_ARM_OR_ARM64) && !defined(__arm__)' "$F"; then
  n=$(grep -c '^#elif defined(MY_CPU_ARM_OR_ARM64)$' "$F" || true)
  [ "$n" = "1" ] || { echo "ERROR: expected exactly 1 ARM branch in $F, found $n"; exit 1; }
  sed -i 's/^#elif defined(MY_CPU_ARM_OR_ARM64)$/#elif defined(MY_CPU_ARM_OR_ARM64) \&\& !defined(__arm__)/' "$F"
  echo "patched lzma Sha256Opt"
fi

# Same for Sha1Opt.c (ARM32 crypto intrinsics), when the file has that branch.
F=libraries/lzma/C/Sha1Opt.c
if [ -f "$F" ] && grep -q '^#elif defined(MY_CPU_ARM_OR_ARM64)$' "$F"; then
  sed -i 's/^#elif defined(MY_CPU_ARM_OR_ARM64)$/#elif defined(MY_CPU_ARM_OR_ARM64) \&\& !defined(__arm__)/' "$F"
  echo "patched lzma Sha1Opt"
fi

# ZMusic statically linked provides FModule (i_module.cpp). The engine compiling its own copy
# causes duplicate symbols at link time (ld.lld: duplicate symbol FModule::Load/Open/GetSym/...).
# Drop the engine's i_module.cpp so only ZMusic's copy is linked.
F=src/CMakeLists.txt
if [ -f "$F" ] && grep -q 'common/utility/i_module\.cpp' "$F"; then
  python3 - "$F" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
# Match the i_module.cpp token with any of the forms it appears as:
#   common/utility/i_module.cpp
#   ${CMAKE_CURRENT_SOURCE_DIR}/common/utility/i_module.cpp
#   $<...>/common/utility/i_module.cpp
# Only the token is removed; the line is deleted if it becomes empty/whitespace.
pat = re.compile(
    r'^[ \t]*'
    r'(?:\$\{CMAKE_CURRENT_SOURCE_DIR\}|\$<[^>]*>|\$\{?[A-Za-z_][A-Za-z0-9_]*\}?)?/?'
    r'common/utility/i_module\.cpp[ \t]*$',
    re.M)
new, n = pat.subn('', s)
if n == 0:
    # Fallback: strip just the token anywhere on a line, then drop now-empty lines.
    tok = re.compile(r'(?:\$\{CMAKE_CURRENT_SOURCE_DIR\}|\$<[^>]*>)?/?common/utility/i_module\.cpp')
    new = tok.sub('', s)
    new = re.sub(r'^[ \t]*\n', '', new, flags=re.M)
    if 'common/utility/i_module.cpp' in new:
        sys.exit("ERROR: could not remove i_module.cpp from " + p)
open(p, 'w').write(new)
print("patched engine: dropped duplicate i_module.cpp (ZMusic provides FModule)")
PY
fi

# Export the entry point: under -fvisibility=hidden and --gc-sections, SDL_main/main can be dropped from
# .dynsym, so dlopen/dlsym cannot find it. Insert the attribute BETWEEN the return type and the function
# name of the ACTUAL definition. Nothing is duplicated; the body is untouched.
F=src/common/platform/posix/sdl/i_main.cpp
if [ -f "$F" ] && ! grep -q 'ZDOOM_ENTRY_ATTR' "$F"; then
  python3 - "$F" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
pat = re.compile(
    r'^(?P<indent>[ \t]*)'
    r'(?P<ret>int)\s+'
    r'(?P<name>SDL_main|main)\s*\(',
    re.M)
m = pat.search(s)
if not m:
    sys.exit("ERROR: no main()/SDL_main() definition found in " + p)
s = s[:m.start()] + (
    m.group('indent') + m.group('ret') + ' ZDOOM_ENTRY_ATTR ' + m.group('name') + '('
) + s[m.end():]
define = (
    '#ifndef ZDOOM_ENTRY_ATTR\n'
    '# define ZDOOM_ENTRY_ATTR __attribute__((visibility("default"), used))\n'
    '#endif\n'
)
s = define + s
open(p, 'w').write(s)
print("patched i_main.cpp: entry attr on", m.group('name'))
PY
fi

# Only list symbols that the tree actually defines: ld.lld errors on version-script entries
# for undefined symbols ("version script assignment of 'global' to symbol 'X' failed: symbol not defined").
IMAIN=src/common/platform/posix/sdl/i_main.cpp
ENTRY_SYMS=""
if [ -f "$IMAIN" ]; then
  # SDL2's SDL_main.h rewrites source-level `main` to `SDL_main` on Android.
  # Accept the project's ZDOOM_ENTRY_ATTR between the return type and name.
  if grep -qE '^[[:space:]]*(extern[[:space:]]+"C"[[:space:]]+)?(int|auto)[[:space:]]+(ZDOOM_ENTRY_ATTR[[:space:]]+)?(SDL_main|main)[[:space:]]*\(' "$IMAIN"; then
    ENTRY_SYMS="SDL_main"
  else
    echo "ERROR: no main()/SDL_main() definition found in $IMAIN; refusing to guess export symbols" >&2
    exit 1
  fi
fi
[ -n "$ENTRY_SYMS" ] || { echo "ERROR: missing $IMAIN" >&2; exit 1; }
echo "detected entry symbol(s) in $IMAIN: $ENTRY_SYMS"

WANT_MAP=$'{\n  global:'
for s in $ENTRY_SYMS; do WANT_MAP+=$'\n    '"$s;"$'\n'; done
WANT_MAP+=$'  local:\n    *;\n};\n'
if [ ! -f export-entry.map ] || [ "$(cat export-entry.map)" != "$WANT_MAP" ]; then
  printf '%s' "$WANT_MAP" > export-entry.map
  echo "wrote export-entry.map for entry symbol(s): $ENTRY_SYMS"
else
  echo "export-entry.map already correct ($ENTRY_SYMS)"
fi

# The launcher loads lib<engine>.so via SDL, so the engine must be a SHARED library, not an executable.
F=src/CMakeLists.txt
if ! grep -q 'add_library( zdoom SHARED' "$F"; then
  python3 - "$F" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
pat = re.compile(r'add_executable\(\s*zdoom\b[^)]*\)')
assert len(pat.findall(s)) == 1, "expected exactly one add_executable(zdoom ...) in " + p
m = pat.search(s)
srcs = re.search(r'\$\{[A-Z_]*SOURCES\}', m.group(0))
assert srcs, "could not find sources variable in: " + m.group(0)
s = s[:m.start()] + "add_library( zdoom SHARED " + srcs.group(0) + " )" + s[m.end():]
# Only export the entry points; keeps the dynamic symbol table small and guarantees SDL_main is visible.
s += '\ntarget_link_options(zdoom PRIVATE "LINKER:--version-script=${CMAKE_CURRENT_SOURCE_DIR}/../export-entry.map")\n'
open(p, "w").write(s)
PY
  echo "patched engine target -> shared library (with entry export map)"
fi

# Guarantee the entry point survives --gc-sections and hidden visibility.
# The marker comment is written into the file so this block is idempotent; without it the
# guard never matches and every run appends another (eventually unbalanced) copy.
python3 - "$F" <<'PY'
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
print("stripped all --undefined pins from src/CMakeLists.txt (entry pins come from CMAKE_SHARED_LINKER_FLAGS)")
PY

# Android has no gdb/lldb: LZDoom's crashcatcher (cc_install_handlers) catches SIGSEGV/SIGILL/SIGFPE/SIGBUS,
# tries to exec a debugger and prints "*** Fatal Error *** / !!! Failed to exec debug process". That hides the
# REAL crash (and replaces the launcher's libcrashlog.so signal handlers). Do not install it on Android, so the
# signal reaches libcrashlog.so (backtrace in crash.log) / the Android tombstone.
# seteuid(getuid()) is also dropped: it is a no-op for an app and the setresuid syscall is filtered by seccomp.
F=src/common/platform/posix/sdl/i_main.cpp
if [ -f "$F" ] && ! grep -q 'ANDROID_NO_CRASHCATCHER' "$F"; then
  python3 - "$F" <<'PYEND'
import sys
p = sys.argv[1]
s = open(p).read()
old = "#if !defined (__APPLE__)\n\t{\n\t\tint s[4] = { SIGSEGV, SIGILL, SIGFPE, SIGBUS };"
new = "#if !defined (__APPLE__) && !defined(__ANDROID__) /* ANDROID_NO_CRASHCATCHER */\n\t{\n\t\tint s[4] = { SIGSEGV, SIGILL, SIGFPE, SIGBUS };"
if old not in s:
    sys.exit("ERROR: cc_install_handlers block not found in " + p + " (engine source changed?)")
s = s.replace(old, new, 1)
old2 = "\tseteuid (getuid ());\n"
new2 = "#ifndef __ANDROID__\n\tseteuid (getuid ());\n#endif\n"
if old2 in s:
    s = s.replace(old2, new2, 1)
open(p, "w").write(s)
print("patched i_main.cpp: crashcatcher + seteuid disabled on Android")
PYEND
fi

# Joystick/haptics crash on Android (SIGSEGV fault addr 0x34 in Joy_ResetRumbleMapping, called from D_Cleanup):
# I_StartupJoysticks() requests SDL_INIT_HAPTIC together with the joystick subsystem; when that fails (common on
# Android) JoystickManager stays NULL, and I_Rumble() then dereferences it. Fix: init joystick/controller first,
# haptics optionally, and null-check the manager everywhere it is used.
F=src/common/platform/posix/sdl/i_joystick.cpp
if [ -f "$F" ] && ! grep -q 'ANDROID_JOY_NULLCHECK' "$F"; then
  python3 - "$F" <<'PYEND'
import sys
p = sys.argv[1]
s = open(p).read()
n = 0
old = "\tif(SDL_InitSubSystem(SDL_INIT_JOYSTICK | SDL_INIT_HAPTIC | SDL_INIT_GAMECONTROLLER) >= 0)\n\t\tJoystickManager = new SDLInputJoystickManager();\n"
new = ("\t/* ANDROID_JOY_NULLCHECK */\n"
       "\tif(SDL_InitSubSystem(SDL_INIT_JOYSTICK | SDL_INIT_GAMECONTROLLER) >= 0)\n"
       "\t{\n"
       "\t\tSDL_InitSubSystem(SDL_INIT_HAPTIC); /* optional: may fail on Android */\n"
       "\t\tJoystickManager = new SDLInputJoystickManager();\n"
       "\t}\n")
if old in s: s = s.replace(old, new, 1); n += 1
old = "\tif (!use_joystick) return;\n\n\tJoystickManager->Rumble("
new = "\tif (!use_joystick || !JoystickManager) return;\n\n\tJoystickManager->Rumble("
if old in s: s = s.replace(old, new, 1); n += 1
old = "\t\tdelete JoystickManager;\n\t\tSDL_QuitSubSystem(SDL_INIT_JOYSTICK | SDL_INIT_GAMECONTROLLER);\n"
new = "\t\tdelete JoystickManager;\n\t\tJoystickManager = nullptr;\n\t\tSDL_QuitSubSystem(SDL_INIT_JOYSTICK | SDL_INIT_GAMECONTROLLER);\n"
if old in s: s = s.replace(old, new, 1); n += 1
old = "\tJoystickManager->UpdateDeviceList();\n\treturn NULL;"
new = "\tif (JoystickManager) JoystickManager->UpdateDeviceList();\n\treturn NULL;"
if old in s: s = s.replace(old, new, 1); n += 1
# Newer trees (lzdoom 4.14.4+) have no SDL_INIT_HAPTIC / I_Rumble at all and already null-check
# JoystickManager everywhere, so the crash this patch fixes cannot happen there: nothing to do.
needs_fix = ("SDL_INIT_HAPTIC" in s) or ("Rumble" in s)
if n:
    open(p, "w").write(s)
    print("patched i_joystick.cpp: JoystickManager null-safe, haptics optional (%d sites)" % n)
elif not needs_fix:
    print("i_joystick.cpp: no haptics/rumble code in this engine version, nothing to patch")
else:
    import re as _re
    for m in _re.finditer(r'.*(SDL_INIT_|Rumble).*', s):
        print("  found:", repr(m.group(0)))
    sys.exit("ERROR: joystick/haptics code present but patch matched 0 sites in %s (engine source changed?)" % p)
PYEND
fi

# 32-bit ARM Android: FAutoSeg::ForEach() skips every entry (all cvars, classes, action functions, properties ...).
# It guards with "intptr_t(ptr) > 0xffff". intptr_t is a SIGNED 32-bit int on armeabi-v7a, and Android maps libraries
# high in the address space (e.g. 0xc84e0000), so every address is "negative", the test fails, and nothing is registered.
# C_InitCVars() then leaves every cvar reference NULL and the engine crashes on the first one it reads
# (SIGSEGV fault addr 0x34 in FIWadManager::FIWadManager reading language->Value, ~1 s after start, empty console).
# Compare as unsigned instead.
F=src/common/objects/autosegs.h
if [ -f "$F" ] && grep -Eq '(^|[^u])intptr_t\(it\) > 0xffff' "$F"; then
  sed -i -E -e 's/(^|[^u])intptr_t\(it\) > 0xffff/\1uintptr_t(it) > 0xffff/g' -e 's/(^|[^u])intptr_t\(\*it\) > 0xffff/\1uintptr_t(*it) > 0xffff/g' "$F"
  grep -q 'uintptr_t(it) > 0xffff' "$F" || { echo "ERROR: autosegs.h patch did not apply" >&2; exit 1; }
  echo "patched autosegs.h: pointer sanity checks are now unsigned (fixes empty cvar/class registration on 32-bit Android)"
fi

# 32-bit ARM VM hardening (2026-10-23).
# (a) KonstF (double constants) follows int-sized arrays, so on 32-bit it is only 4-byte aligned. Align it to 8.
# (b) A fresh VM stack block is sized header+frame, but frames start at the next 16-byte boundary after the header,
#     so on 32-bit a frame of >4080 bytes could run 8 bytes past its block. Add 16 bytes of slack.
F=src/common/scripting/vm/vmframe.cpp
if [ -f "$F" ] && ! grep -q 'ARM32_KONSTF_ALIGN' "$F"; then
  python3 - "$F" <<'PYEND'
import sys
p = sys.argv[1]
s = open(p).read()
a = "numlinenumbers * sizeof(FStatementInfo));\n\tCode = (VMOP *)mem;"
b = "numlinenumbers * sizeof(FStatementInfo) + 8 /* ARM32_KONSTF_ALIGN */);\n\tCode = (VMOP *)mem;"
if a not in s: sys.exit("ERROR: VMScriptFunction::Alloc layout changed in " + p)
s = s.replace(a, b, 1)
a = "\tif (numkonstf > 0)\n\t{\n\t\tKonstF = (double *)mem;"
b = "\tmem = (void *)(((size_t)mem + 7) & ~(size_t)7);\n\tif (numkonstf > 0)\n\t{\n\t\tKonstF = (double *)mem;"
if a not in s: sys.exit("ERROR: KonstF block not found in " + p)
s = s.replace(a, b, 1)
a = "int blocksize = ((sizeof(BlockHeader) + 15) & ~15) + size;"
b = "int blocksize = ((sizeof(BlockHeader) + 15) & ~15) + 16 + size;"
if a not in s: sys.exit("ERROR: VMFrameStack block size line not found in " + p)
s = s.replace(a, b, 1)
open(p, "w").write(s)
print("patched vmframe.cpp: KonstF 8-byte aligned, VM stack block slack")
PYEND
fi
