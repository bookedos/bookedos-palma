# BookedOS 1.0.5 for the Boox Palma

For the Boox Palma, first generation. A test release. Build 2026122901, LineageOS 24 base (Android 17),
no Google. Installer 0.1. Built 2026-12-29.

Kit: `palma1-bookedos-1.0.5-installer.zip`, 1,099,716,104 bytes,
sha256 `81cb596c5390e24922dca60d182af8b584aacb99fcbaa7fa9c4c1e3c3753e19f`. Download it from the
[release](https://github.com/bookedos/bookedos-palma/releases/tag/v1.0.5).

## New since 1.0.4

- **Cover sleep.** After you closed the cover, the Palma could wake by itself about a second later and go back to sleep, over and over.
  Unplugged, opening the cover could leave it asleep. Both are fixed.
- **The cover wakes it after any sleep.** Opening it now also wakes a Palma that fell asleep by its screen timeout or the power button.
  To turn that off: E-Ink Settings, Sleep & wake, "After any sleep".
- **30 minutes at most.** Off the charger, the cover is watched for the first 30 minutes of a sleep, whether deep sleep is on or not.
  After that the power button wakes the Palma.
- **Deep sleep note.** The Quick Panel's note says when deep sleep starts and that the power button wakes the Palma from it.

There is no updater yet: installing this version erases the Palma, as the first install did.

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
- **Quick Panel.** A swipe down on the right side opens it: light, refresh choices, rotation and switches. It is on the screen
  about a third of a second after the swipe.
- **Screen timeout.** One minute, until you change it.
- **Quiet start.** Location and Bluetooth are off until you turn them on. The Palma has no GPS.
- **Installer.** Checks the Palma, backs up all of it, installs, and puts a backup back.

## Known limits

- Closing the cover takes about 4 seconds to put it to sleep.
- The screen cannot be mirrored to a TV.
- There is no updater on the device. A newer version is installed with the computer, and that erases the Palma again.
- A photo of your own as wallpaper looks harsh in Light theme: nearly black and white.
- The camera's live picture can still show a faint trace of what was there before when you move after holding still.
- The 30 minutes before deep sleep, and before the cover stops waking it, have not been watched from start to finish on this
  version. Shorter settings were.

## Not known yet about the installer

This is a test release. It has been installed from this kit on one Palma, already unlocked, from a Mac. Not tried yet:

- Any other Palma.
- Unlocking a locked Palma.
- Windows or Linux with a real Palma connected.
- Carrying on after the cable was pulled in the middle of a write.
- Getting into EDL mode when the Palma does not start.

Make the whole backup first, and keep it.

## If something goes wrong, send the log

Open an [Installer problem](https://github.com/bookedos/bookedos-palma/issues/new?template=installer.yml) and attach the newest
`session-....log` from the `logs` folder inside the installer's folder. Serial numbers and your user name are taken out; read it
through before you post it. Never send anything from the `backups` folder: it holds everything on your Palma. More, also for
problems after the install: [INSTALL.md](../INSTALL.md#send-a-log).
