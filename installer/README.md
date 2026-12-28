# BookedOS installer for the Boox Palma

One folder that checks a Boox Palma, backs up everything on it, installs BookedOS (Android 17), and puts a backup
back. It is for the first Boox Palma only, not the Palma 2 and not any other model: anything else is refused before
a single write.

**State, 2026-12-27: Check, Back up, Install and Restore have each been done on one real Palma. Unlock never has.**
What has not been tried on a real one is listed under "Not proven yet".

## What it erases

- **Check** and **Back up** change nothing on the Palma.
- **Install BookedOS** erases everything: Boox's system, and all apps, books, notes, accounts and settings.
- **Restore** replaces what is on the Palma by the backup you choose.
- **Unlock the bootloader** writes only the lock mark, but Boox's system then cannot open its old data: expect everything on
  the Palma to be lost at its next start.

Install, Restore and Unlock start only after you type a word. Install and Unlock need a finished backup of the same Palma first, and
offer to make it.

## What you need

- A Boox Palma with Boox's software 4.2, starting from system slot "b". `adb shell getprop ro.boot.slot_suffix` says which
  slot: `_b` is right, and with `_a` this installer stops. BookedOS needs some of Boox's own hardware files. They are not in
  this folder: the installer takes them from your own backup, and they must be exactly the ones it was made for. **Check**
  says so before you change anything, and Unlock and Install stop if they are not.
- Boox's own recovery still on it: with another one, Check says so, and Install and Unlock stop.
- Its bootloader unlocked. BookedOS does not start on a locked Palma. See "Is it unlocked?".
- A computer with Python 3.10 or newer: a Mac, Linux or Windows. On a laptop: plugged in, lid open. Linux also needs
  libusb-1.0, from its own packages.
- `adb` on that computer. It is part of Google's Android platform tools.
- A USB cable that carries data, straight into the computer, no hub.
- Free space on the computer's own drive for the backup. The installer estimates it first and stops if it is too little.
- The Palma's battery at least half full. Whether it charges in EDL mode is not known.
- The loader: one small file from the chip's maker that lets a computer read and write the Palma in EDL mode. It may
  not be included here. The installer offers to fetch it from a public collection, or you put it into this folder
  yourself; either way it is used only if it is exactly the known file.

## Is it unlocked?

With the Palma's system running, USB debugging on and the cable in, run this on the computer:

    adb shell getprop ro.boot.verifiedbootstate

`orange` means unlocked. Do this before you put the Palma into EDL mode: Install asks for the answer.

Any other answer means locked. The Palma's bootloader has no unlock command, so **Unlock the bootloader** in the menu sets the
lock mark in its storage, two bytes. The bootloader goes by what this installer writes there: that was seen on a real Palma
with another setting in the same place. **But nobody has tried it on a locked Palma.** If Boox's system does not start afterwards,
nobody has proven a way back. **Keep the backup made before Unlock**: a later one holds only the emptied Palma. It can put
Boox's system back, but your old data opens only on a Palma that is locked again (type `devinfo` when Restore asks about it),
and nobody has tried that. When Boox's system does start, let it reset itself, turn on USB debugging again and ask it once more: go on
to Install only if it now says `orange`.

## EDL mode

The installer works while the Palma is in EDL mode, the chip's own service mode.

1. On the Palma, turn on USB debugging, connect the cable, and allow the computer when the Palma asks.
2. On the computer, run `adb reboot edl` (after "Is it unlocked?" above, if you are going to install).
3. The screen keeps its last picture. That is normal: e-paper shows it without power.

At the end the installer offers to restart the Palma. On the Palma this was developed with, Boox's system was back
about 24 seconds after such a restart.

Not proven on a Palma: getting into EDL mode when it does not start. A special USB cable with an EDL button does it on
another Boox model with the same chip; nobody has tried it on a Palma for this project.

## Start

- Mac: double-click `Start on Mac.command`. If macOS cannot check the file: System Settings > Privacy & Security >
  Open Anyway, then double-click again.
- Windows: double-click `Start on Windows.bat`. Nobody has connected a real Palma to it on Windows yet (see below).
- Linux: run `sh start-on-linux.sh` in this folder.

To look around without a Palma, add `--dry-run`: the same menu with a pretend one.

## The menu

1. **Check the Palma.** Says whether this is a Palma it knows, whether Boox's software in it is the version BookedOS was made
   for, whether Install could start, and which backups are here.
2. **Back up the whole Palma.** Every byte, into the `backups` folder. About half an hour for a mostly empty Palma, up to three hours for a full one. A backup that was stopped
   carries on where it was if the Palma was not used in between. The files are checked before it counts as finished.
3. **Install BookedOS.** Checks the image, the Palma and the backup, asks whether the Palma said `orange`, asks you to type
   ERASE, writes, and checks all of it.
4. **Restore a backup.** Checks the backup, compares every byte of the Palma with it, and writes only what differs. Then
   it compares everything once more.
   - Parts that belong to your one Palma (calibration, keys, the lock state) are asked about one by one when they
     differ. Type the part's name to put it back, or KEEP to leave it as it is. If a stopped restore had already begun one
     of them, it is put back without asking: half of one part and half of another would be worse than either.
   - A backup of BookedOS does not go onto a Palma that would be locked with it: it could not start.
   - If the start-up software, the radio software or the partition tables differ from the backup, it stops and writes
     nothing. Those are never written by this installer.
   - The bootloader keeps notes about past starts in the partition table. A failed start changes them. Those do not stop
     a restore: it goes on, leaves them alone and says so. If the bootloader has moved the Palma over to slot "a", though,
     this installer cannot restore it.
5. **Unlock the bootloader.** Only for a locked Palma, and never tried on one. See "Is it unlocked?".
6. **Quit.** Offers to restart the Palma. It does not offer it, and leaves the Palma in EDL mode, when the Palma is only
   partly written, its lock mark is damaged, or its bootloader has given up on starting its system: a Palma that does not
   start has no proven way back into EDL mode.

## If a job was interrupted

- Leave the cable in and do not hold the power button. Choose the same job again: a stopped install is finished, or
  Restore puts the backup back. It never starts over on a partly written Palma.
- Until then a partly written Palma does not start. That is on purpose: a half-written system must not run.
- Stopped before the first write: nothing is changed, and the installer treats it like any other Palma.
- Stopped in the last check: everything is written and it can start. Choose the job again before you use it. If you have used
  it since, a restore puts the backup over that too, as always.
- Keep the backup in the `backups` folder: finishing needs it too. Give it to nobody: it is a copy of the whole Palma, with its
  keys and everything you had on it, and this installer does not lock it with a password.
- If the installer no longer finds the Palma, it has left EDL mode, and `adb reboot edl` needs a Palma that starts. See
  "EDL mode" for what is not proven there.

## The computer cannot open the Palma

- Linux: save `SUBSYSTEMS=="usb", ATTRS{idVendor}=="05c6", ATTRS{idProduct}=="9008", TAG+="uaccess"` as
  `/etc/udev/rules.d/51-edl.rules`, then unplug and plug in again.
- Windows: the device "QHSUSB_BULK" needs the WinUSB driver (the free tool Zadig sets it). Not tried with a Palma.
- Close other tools that use the Palma over USB.

## Not proven yet

- Unlocking a locked Palma. The one Palma all of this was done on was already unlocked.
- Any Palma other than that one.
- Carrying on after the cable was pulled in the middle of a write.
- Getting into EDL mode when the Palma does not start.
- Windows and Linux with a real Palma connected.

If something goes wrong, please send the newest file in the `logs` folder with an
[Installer problem](https://github.com/bookedos/bookedos-palma/issues/new?template=installer.yml). Serial numbers and your user
name are taken out. Never send anything from the `backups` folder: it holds everything on your Palma.

## What is left out on purpose

Placeholders, so nobody looks for them: **Update this installer** · **Send a log** from the menu ·
**First-start check** · **Install from the web browser** · **Fastboot**. None of these is in this kit.

## For the maintainer

In the source repository, not in the kit people download:

    python3 make_payload.py OUTDIR --name "BookedOS ..." --build NUMBER     the image folder, from build-palma-super.py's output
    python3 make_payload.py --runtime DIR                                   the USB tool, from a BookedOS kit's payload/runtime
    python3 tests/parallel.py                                               all tests; no device, no network

The write set of an install, found in the partition tables of a real Palma (4096-byte blocks):

| part | storage area | first byte | bytes |
|---|---|---|---|
| super | 0 | 35,684,352 | 4,294,967,296 |
| metadata | 0 | 4,532,109,312 | 16,777,216 |
| userdata, start only | 0 | 4,574,052,352 | 1,048,576 |
| vbmeta_b | 4 | 769,220,608 | 65,536 |

Why clearing only the start of userdata is enough is explained at the top of `writer.py`.

Licence: AGPL-3.0-only. The USB tool (B. Kerler's edl) is GPL-3.0; its licences come with it in `payload/runtime/licenses`.
