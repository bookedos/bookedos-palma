# Installing BookedOS on a Boox Palma

Read this page to the end before you start. Installing replaces the Palma's software and erases what is on it. The
installer backs up the whole Palma first, and that backup is the way back.

This is a test release. Everything here was done on one Palma, from a Mac. The installer's own guide lists
[what nobody has tried yet](../installer/README.md#not-proven-yet).

## What you need

- The first Boox Palma, on Boox firmware 4.2. Not the Palma 2 or the Palma 2 Pro: the installer stops on anything else,
  with nothing written.
- It has to run from system slot b: `adb shell getprop ro.boot.slot_suffix` answers `_b`. With `_a` the installer stops, and
  there is no way around that yet.
- Its bootloader unlocked: see [Is it unlocked?](#2-is-it-unlocked)
- A computer with Python 3.10 or newer ([python.org](https://www.python.org/downloads/)), plugged in, lid open. Linux also
  needs libusb-1.0 and a USB rule, and Windows needs the WinUSB driver: both are in
  [the installer's guide](../installer/README.md#the-computer-cannot-open-the-palma).
- `adb`, part of Google's
  [Android platform tools](https://developer.android.com/tools/releases/platform-tools).
- A USB cable that carries data, straight into the computer, no hub.
- Room for the backup on the computer's own drive: about 12 GB for a nearly empty Palma, much more for a full one.
- The Palma charged to at least half.
- An internet connection the first time. The installer asks, then fetches the chip maker's loader file from a public
  collection, and uses it only if its checksum matches.

## 1. Get the installer

Download `palma1-bookedos-1.0.3-installer.zip` from the
[releases page](https://github.com/bookedos/bookedos-palma/releases). The release notes give its SHA-256. To check it:

    shasum -a 256 palma1-bookedos-1.0.3-installer.zip

On Windows: `certutil -hashfile palma1-bookedos-1.0.3-installer.zip SHA256`. Unpack it onto the computer's own drive, not a
USB stick.

- **macOS:** double-click `Start on Mac.command`. If macOS cannot check the file: System Settings > Privacy & Security >
  Open Anyway, then double-click it again.
- **Windows:** double-click `Start on Windows.bat`.
- **Linux:** run `sh start-on-linux.sh` in the folder.

To look around first, without a Palma: `python3 palma.py --dry-run`.

## 2. Is it unlocked?

Turn on USB debugging in the Palma's settings, connect the cable, and allow the computer when the Palma asks. Then:

    adb shell getprop ro.boot.verifiedbootstate

`orange` means unlocked. Remember the answer: Install asks for it. Anything else means locked, and BookedOS does not start on
a locked Palma. The installer has an **Unlock the bootloader** choice, but **nobody has tried it on a locked Palma**, it
loses everything on the device, and no way back is proven if Boox's system does not start afterwards. Read
[the installer's guide](../installer/README.md#is-it-unlocked) first.

## 3. Connect it for the installer

    adb reboot edl

This puts the Palma into EDL mode, the mode the installer uses to read and write its storage. The screen keeps its last
picture: that is normal.

## 4. Check and back up

1. **Check the Palma** says whether this Palma and its firmware are the ones BookedOS was made for, and changes nothing. If it
   says no, stop here.
2. **Back up the whole Palma** copies every byte: about half an hour for a nearly empty Palma, up to three hours for a full
   one.

Keep the whole backup folder somewhere safe and private. It holds everything on the Palma and its factory calibration, and it
fits only the Palma it was taken from.

## 5. Install

Choose **Install BookedOS**, answer `orange` if it asks, and type `ERASE`. The installer writes BookedOS, reads all of it back,
and offers to restart the Palma.

The first start takes several minutes, and the screen may keep its old picture for a while. Setup then asks for language and
Wi-Fi.

## If something goes wrong

Leave the cable in, do not hold the power button, and choose the same job again: a stopped install is finished, or
**Restore a backup** puts the old system back. A partly written Palma does not start, on purpose. More in
[the installer's guide](../installer/README.md#if-a-job-was-interrupted) and [RECOVERY.md](RECOVERY.md).

## Send a log

If the installer or the first start goes wrong, please report it: open an
[Installer problem](https://github.com/bookedos/bookedos-palma/issues/new?template=installer.yml) and attach the newest
`session-....log` from the `logs` folder inside the installer's folder. A new one is written each time the installer starts.
Serial numbers and your user name are taken out; read it through before you post it. **Never send anything from the `backups`
folder:** it holds everything on your Palma.

For a problem after the install, use
[Bug report](https://github.com/bookedos/bookedos-palma/issues/new?template=bug.yml). With USB debugging on, this saves the
system's log right after it happens:

    adb logcat -d > palma-log.txt

That one is not cleaned: it can hold app, file and Wi-Fi names, so read it before you post it.

## Not known yet

BookedOS has been installed from this kit on **one Palma**, already unlocked, from a Mac. Not tried yet, so expect surprises and
send the log:

- Any other Palma.
- Unlocking a locked Palma.
- Windows or Linux with a real Palma connected.
- Carrying on after the cable was pulled in the middle of a write.
- Getting into EDL mode when the Palma does not start.
