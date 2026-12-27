#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# BookedOS installer for the Boox Palma, on Linux. Run:  sh start-on-linux.sh   (the Mac starter runs it too)
cd "$(dirname "$0")" || exit 1
for c in python3.14 python3.13 python3.12 python3.11 python3.10 python3; do
  if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import sys; sys.exit(0 if sys.version_info >= (3,10) else 1)' 2>/dev/null; then
    exec "$c" -I -W ignore palma.py "$@"
  fi
done
echo "Python 3.10 or newer is needed. On a Mac, get it from python.org. On Linux, use your package manager:"
echo "  sudo apt install python3      (Debian, Ubuntu, Mint)"
echo "  sudo dnf install python3      (Fedora)"
echo "  sudo pacman -S python         (Arch)"
echo "Then start this again."
exit 1
