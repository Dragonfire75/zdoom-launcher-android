#!/usr/bin/env bash
# Patches a standalone ZDoom/ZMusic checkout so it builds for Android with Termux clang:
# FluidSynth (needs GLib) is replaced by a stub; everything else (OPL, Timidity, WildMidi, libxmp, ...) stays.
# Safe to run twice.   usage: patch-zmusic.sh <zmusic-src-dir>
set -euo pipefail
Z="${1:?usage: patch-zmusic.sh <zmusic-src-dir>}"
[ -f "$Z/source/CMakeLists.txt" ] || { echo "ERROR: $Z is not a ZMusic checkout" >&2; exit 1; }
if [ -f "$Z/source/mididevices/music_fluidsynth_stub.cpp" ]; then echo "ZMusic already patched"; exit 0; fi
sed -i 's/add_library(zmusic SHARED/add_library(zmusic STATIC/; s/add_library(zmusiclite SHARED/add_library(zmusiclite STATIC/' "$Z/source/CMakeLists.txt"
sed -i '/add_subdirectory(fluidsynth\/src)/d' "$Z/thirdparty/CMakeLists.txt"
sed -i 's#mididevices/music_fluidsynth_mididevice\.cpp#mididevices/music_fluidsynth_stub.cpp#' "$Z/source/CMakeLists.txt"
sed -i -E '/^target_link_libraries_hidden\(zmusic/ s/[[:space:]]+fluidsynth([[:space:]]*\))/\1/' "$Z/source/CMakeLists.txt"
cat > "$Z/source/mididevices/music_fluidsynth_stub.cpp" <<'CPP'
#include <stdexcept>
#include "zmusic/zmusic_internal.h"
#include "mididevice.h"
// The real definition lived in the FluidSynth device file that was dropped; configuration.cpp still uses it.
FluidConfig fluidConfig;
MIDIDevice *CreateFluidSynthMIDIDevice(int samplerate, const char *Args)
{
    throw std::runtime_error("FluidSynth is not available in this Android build");
}
CPP
if grep -n -i fluidsynth "$Z/source/CMakeLists.txt" "$Z/thirdparty/CMakeLists.txt" | grep -v stub; then
  echo "ERROR: FluidSynth references remain after patch" >&2; exit 1
fi
echo "patched ZMusic (static, no FluidSynth)"
