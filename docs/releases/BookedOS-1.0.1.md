# BookedOS 1.0.1 for the Boox Palma

The first public release for the Boox Palma, first generation. A test release. Build 2026122704, LineageOS 24 base (Android 17),
no Google. Installer 0.1. Built 2026-12-27.

Kit: `palma1-bookedos-1.0.1-installer.zip`, 1,099,731,091 bytes,
sha256 `e8eefc67731c21fb5c95367699c929e7b6ba8e9b2525fa7d053bbd03b8d040a3`. Download it from the
[release](https://github.com/bookedos/bookedos-palma/releases/tag/v1.0.1).

## Which devices

The first Boox Palma, on Boox firmware 4.2, starting from system slot b, with an unlocked bootloader. Not the Palma 2 or the
Palma 2 Pro.

## What is in it

- **Refresh choices.** Auto, Boox's own Regal, HD and Speed, and Fast, Quality, Page by page and Web, for the device or one
  app. Scrolling and video are drawn by the display chip itself, with grays. See [REFRESH.md](../REFRESH.md).
- **Camera.** Photos, and scans that are straightened and cleaned like a flatbed scan's, saved as a PDF with searchable text or
  as an EPUB that keeps headings, bold text and pictures. It works upright and on its side. English text for now.
- **Buttons.** Volume up, volume down, the left button and power: a tap and a hold for each.
- **Everyday apps.** Reader, Notes, Keyboard, Feeds, Weather, Clock, Calculator, Files, Blocker and a browser, laid out for the
  Palma's narrow screen.
- **Sleep.** A cover's wake-up, and sleep with the sensors off: about half the standby drain measured before that.
- **Installer.** Checks the Palma, backs up all of it, installs, and puts a backup back.

## Known limits

- There is no updater on the device. A newer version is installed with the computer, and that erases the Palma again.
- The camera's live picture can still show a faint trace of what was there before when you move after holding still.
- Unlocking a locked Palma has never been tried. More under
  [Not proven yet](../../installer/README.md#not-proven-yet).
