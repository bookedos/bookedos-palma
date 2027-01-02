# BookedOS 1.0.6 for the Boox Palma

For the Boox Palma, first generation. A test release. Build 2027010102, LineageOS 24 base (Android 17),
no Google. Installer 0.1. Built 2027-01-01.

Kit: `palma1-bookedos-1.0.6-installer.zip`, 1,100,605,853 bytes,
sha256 `d2598f180c9087f821e1958dbe6cbfb6cf9a2418052c262e12de1a4360285f1d`. Download it from the
[release](https://github.com/bookedos/bookedos-palma/releases/tag/v1.0.6).

## New since 1.0.5

- **Reader stops flashing.** In 1.0.4 and 1.0.5 the whole screen flashed for menus, lists and many page turns. Now Reader flashes when
  it opens, when you ask for a clean, and after the number of page turns set in Auto Clean Screen.
- **Faster page turns.** A new page is on its way to the screen about 0.15 seconds after the tap. It was between 0.2 and 1.1 seconds.
- **Refresh choices work in the Dark theme.** Auto, Regal, HD and Speed used to give way to an older method there.
- **Auto is quicker.** It draws a new screen the way HD does, without a flash, in Light and Dark. One full clean follows after about
  10 scrolls or app changes. See [REFRESH.md](../REFRESH.md).

- **Updates on the device.** Settings > System > System updates looks for a new version, downloads it and installs it, also with
  the screen off. If the new version does not start well, the Palma goes back to the one before. A Palma has
  since gone from 1.0.6 to 1.0.7 this way, over Wi-Fi. Going back was tried with practice updates only. See [UPDATES.md](../UPDATES.md).
- **The status bar stays off a full-screen page.** After a notification popped up, the bar could stay on top of a book.

Installing this version erases the Palma once more, as the first install did. Later versions arrive as updates and keep everything.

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
- Coming from 1.0.5 or older needs the computer, and that erases the Palma.
- A swipe down for notifications can now and then show an empty page. Close it and swipe again. Fixed in 1.0.7.
- The Quick Panel can still say an update is available right after you installed it. It is gone the next time you open the panel. Fixed in
  1.0.7.
- Brave and other browsers based on Chromium can show blank pages while USB debugging is off. Fixed in 1.0.7.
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
