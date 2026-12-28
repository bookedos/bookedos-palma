# BookedOS 1.0.2 for the Boox Palma

The first public release for the Boox Palma, first generation. A test release. Build 2026122705, LineageOS 24 base (Android 17),
no Google. Installer 0.1. Built 2026-12-27.

Kit: `palma1-bookedos-1.0.2-installer.zip`, 1,099,721,370 bytes,
sha256 `73bdfce6cd28a7a913d878fcd1fd22daebb764c50df72af47a25807353522eb2`. Download it from the
[release](https://github.com/bookedos/bookedos-palma/releases/tag/v1.0.2).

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
- **Sleep.** Closing the cover puts it to sleep and opening it wakes it. After 30 minutes asleep it goes into deep sleep: the cover
  sensor, Wi-Fi and Bluetooth are off, and only the power button wakes it. The Quick Panel says so and shows how to turn it off.
- **Battery.** Android's idle mode is on. With the screen on and nothing happening, the system's own work fell from about 21% of
  one processor core to about 3.5%. Services for parts the Palma does not have, such as mobile calling and NFC, are stopped.
- **Quiet start.** Location and Bluetooth are off until you turn them on. The Palma has no GPS.
- **Installer.** Checks the Palma, backs up all of it, installs, and puts a backup back.

## Known limits

- Overnight battery use has not been measured on this version yet.
- Closing the cover takes about 4 seconds to put it to sleep.
- The screen cannot be mirrored to a TV.
- There is no updater on the device. A newer version is installed with the computer, and that erases the Palma again.
- The camera's live picture can still show a faint trace of what was there before when you move after holding still.
- Unlocking a locked Palma has never been tried. More under
  [Not proven yet](../../installer/README.md#not-proven-yet).
