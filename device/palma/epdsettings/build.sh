#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# E-Ink Settings for the Palma: the shared source at the frozen commit plus patches/ in name order (left and power button
# rows; no refresh profile switch).   device/palma/epdsettings/build.sh -> downloads/palma-inputs/EpdSettings.apk.<sha12>
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../../.." && pwd)"
SHARED="${BOOKEDOS_SHARED:-$ROOT/downloads/shared}"; BASE_COMMIT="${BOOKEDOS_BASE:-5e4e01d}"   # docs/BUILD.md
W="$ROOT/downloads/palma-src"
rm -rf "$W/apps/epdsettings"; mkdir -p "$W"; git -C "$SHARED" archive $BASE_COMMIT apps/epdsettings libs | tar -x -C "$W"
for p in "$HERE"/patches/*.patch; do patch -s -p1 -d "$W/apps/epdsettings" < "$p"; echo "applied $(basename "$p")"; done
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ANDROID_HOME="$HOME/Library/Android/sdk"
(cd "$W/apps/epdsettings" && ./gradlew -q assembleDebug 2>&1 | grep -v '^w:' || true)
A="$W/apps/epdsettings/app/build/outputs/apk/debug/app-debug.apk"; H=$(shasum -a 256 "$A" | cut -c1-12)
mkdir -p "$ROOT/downloads/palma-inputs"
cp "$A" "$ROOT/downloads/palma-inputs/EpdSettings.apk.$H"; echo "$ROOT/downloads/palma-inputs/EpdSettings.apk.$H"
