#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds the firmware emulator from the pinned OpenOSC firmware (FIRMWARE_SHA) and prints the
# binary's path. OPENOSC_FIRMWARE=/path/to/openosc uses an existing checkout instead;
# OPENOSC_BOARD=706 builds the ZT706S (default 703, the ZT703S).
#   tools/firmware-emulator/build.sh [build-dir]
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
build=${1:-$here/../../build/firmware-emulator}
mkdir -p "$build"
build=$(cd "$build" && pwd)
firmware=${OPENOSC_FIRMWARE:-$build/firmware}
sha=$(tr -d '[:space:]' < "$here/FIRMWARE_SHA")
if [ -z "${OPENOSC_FIRMWARE:-}" ] && [ "$(git -C "$firmware" rev-parse HEAD 2>/dev/null || true)" != "$sha" ]; then
  rm -rf "$firmware"
  git init -q "$firmware"
  git -C "$firmware" fetch -q --depth 1 https://github.com/smokkelaar/openosc "$sha"
  git -C "$firmware" checkout -q FETCH_HEAD
fi
cmake -S "$here" -B "$build/out" -DOPENOSC_FIRMWARE="$firmware" -DOPENOSC_BOARD="${OPENOSC_BOARD:-703}" -DCMAKE_BUILD_TYPE=Release >&2
cmake --build "$build/out" -j "$(nproc 2>/dev/null || echo 4)" >&2
echo "$build/out/openosc-emulator"
