# Third-party notices

BookedOS for the Boox Palma includes or builds on the following works. Each keeps its own licence. The licence texts
come with the work: in `LICENSES/` for what is in this repository, in `payload/runtime/licenses` for the installer's USB
tool, and in Settings > About BookedOS Device > Legal information for the system. The shared apps have their own notices in
[bookedos-go7](https://github.com/bookedos/bookedos-go7/blob/main/THIRD_PARTY_NOTICES.md).

## Operating system base
- **Android Open Source Project** and **LineageOS**: Apache License 2.0 (and other licences listed in the image's
  Settings > About BookedOS Device > Legal information).
- **Jelly**, LineageOS's browser: Apache License 2.0. Changed here: page-by-page scrolling for e-ink
  (`tools/palma_jelly.py`).
- **resetprop**, from Magisk (https://github.com/topjohnwu/Magisk), as LineageOS-based builds carry it: GNU GPL v3,
  unchanged. Its source: https://github.com/topjohnwu/Magisk (native/src/core/resetprop).
- **The first page of setup** (`device/palma/welcome`): its layout is LineageOS's, changed: Apache License 2.0.
- **musl libc** (in the statically built display engine): MIT.

## Camera
- **Tesseract**, its English model (`tessdata_fast`) and its glyphless PDF font: Apache License 2.0.
- **Tesseract4Android**: Apache License 2.0. **Leptonica**: BSD 2-Clause.
- **AndroidX, Kotlin**: Apache License 2.0.

## Installer
- **edl** by Bjoern Kerler: GNU GPL v3 (source shipped with the installer).
- **libusb**: GNU LGPL v2.1. **pyusb**, **pyserial**, **colorama**: BSD 3-Clause. **docopt**: MIT.
