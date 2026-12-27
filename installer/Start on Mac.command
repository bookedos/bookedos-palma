#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# BookedOS installer for the Boox Palma, on a Mac. Double-click this file. The first time, macOS may say it cannot
# check the file: open System Settings > Privacy & Security, scroll down, click "Open Anyway", then double-click again.
DIR="$(cd "$(dirname "$0")" && pwd -P)" || exit 1
# files that came in a download carry macOS's quarantine flag, which stops this folder's own USB library
chmod -R u+w "$DIR/payload/runtime" 2>/dev/null
xattr -dr com.apple.quarantine "$DIR" 2>/dev/null
sh "$DIR/start-on-linux.sh" "$@"
RC=$?
echo
read -r -p "Press Enter to close." || true
exit $RC
