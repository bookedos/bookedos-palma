#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# A shared app built for the Palma: the frozen shared source plus device/palma/apps/APP/*.patch, in name order.
#   device/palma/apps/build.sh weather|feeds|reader|updater   -> downloads/palma-inputs/APP.apk.<sha12>
set -euo pipefail
A=$1; HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../../.." && pwd)"
SHARED="${BOOKEDOS_SHARED:-$ROOT/downloads/shared}"; BASE_COMMIT="${BOOKEDOS_BASE:-5e4e01d}"   # docs/BUILD.md
W="$ROOT/downloads/palma-src"
rm -rf "$W/apps/$A"; mkdir -p "$W"; git -C "$SHARED" archive $BASE_COMMIT apps/$A libs apps/reader | tar -x -C "$W"
for p in "$HERE/$A"/*.patch; do patch -s -p1 -d "$W/apps/$A" < "$p"; echo "applied $(basename "$p")"; done
if [ -d "$HERE/$A/files" ]; then cp -R "$HERE/$A/files/" "$W/apps/$A/"; fi      # what a patch cannot carry (pictures)
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ANDROID_HOME="$HOME/Library/Android/sdk"
(cd "$W/apps/$A" && ./gradlew -q assembleDebug 2>&1 | grep -v '^w:' || true)
F="$W/apps/$A/app/build/outputs/apk/debug/app-debug.apk"; H=$(shasum -a 256 "$F" | cut -c1-12)
mkdir -p "$ROOT/downloads/palma-inputs"
cp "$F" "$ROOT/downloads/palma-inputs/$A.apk.$H"; echo "$A $H"
if [ "$A" = updater ]; then      # its early boot guard too: static, in the display daemon's build image (docs/BUILD.md)
  G="$W/apps/updater/system/earlyguard"; docker run --rm -v "$G":/w -w /w boox-bridge-builder:1 sh -c 'gcc -O2 -Wall -Werror -static-pie -o bookedos-earlyguard bookedos-earlyguard.c && strip bookedos-earlyguard'
  H=$(shasum -a 256 "$G/bookedos-earlyguard" | cut -c1-12); cp "$G/bookedos-earlyguard" "$ROOT/downloads/palma-inputs/earlyguard.$H"; echo "earlyguard $H"
fi
