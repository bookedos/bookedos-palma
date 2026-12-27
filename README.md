<p align="center">
  <img src="branding/wordmark.png" alt="BookedOS" width="420">
</p>
<p align="center"><b>Community Driven Android E-Ink Experience</b></p>
<p align="center">
  <a href="https://bookedos.dev">bookedos.dev</a> &middot;
  <a href="docs/INSTALL.md">Install</a> &middot;
  <a href="docs/BUILD.md">Build</a> &middot;
  <a href="https://ko-fi.com/bookedos">Donate</a> &middot;
  <a href="https://github.com/sponsors/bookedos">Sponsor</a>
</p>

BookedOS is a free, open source Android 17 system for e-ink devices, built on LineageOS. **This repository is BookedOS
for the first Boox Palma**, the phone-sized one with a camera. It is not for the Palma 2 or the Palma 2 Pro: those are
different devices, and the installer refuses them.

**Status: in testing.** BookedOS runs on one Palma, installed on its own storage with the installer in this repository.
There is no download yet. What has and has not been tried on a real Palma is listed in
[the installer's guide](installer/README.md#not-proven-yet).

## What is inside

| Part | What it does |
|---|---|
| Display engine | Picks the e-ink waveform for every change, app by app: Auto, Fast, Quality, Page by page. Clears residue when you pause. |
| Camera | Photos, and scans: finds the page, straightens it, cleans it like a flatbed scan, and saves a PDF with searchable text or an EPUB. Everything happens on the device. English text for now. |
| Buttons | Volume up, volume down, the left button and power: what a tap or a hold does, for each. |
| Reader, Notes, Keyboard | An EPUB reader with catalogs and library loans, notes, and a keyboard that redraws only what you typed. |
| Feeds, Weather, Clock, Calculator, Files, Blocker | Everyday apps, laid out for the Palma's narrow screen. |
| E-Ink Settings and Quick Panel | Refresh, light, warmth, buttons and sleep, for the device or per app. |
| Installer | Backs up the whole device first, installs BookedOS, and puts a backup back. It can also set the bootloader's lock mark to unlocked; nobody has tried that on a locked Palma yet. |

There is no Google software in the image, and no Google account is needed.

## Screens

Screenshots from a Palma running a BookedOS test build. The news feeds are made up.

<table>
  <tr>
    <td align="center"><img src="docs/images/home.png" width="230" alt="Home screen: a line drawing and three apps in the dock"><br><sub>Home</sub></td>
    <td align="center"><img src="docs/images/eink-settings.png" width="230" alt="E-Ink Settings: brightness, warmth, refresh, buttons and scrolling"><br><sub>E-Ink Settings</sub></td>
    <td align="center"><img src="docs/images/buttons.png" width="230" alt="Buttons: a tap and a hold action for each button"><br><sub>Buttons</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/feeds-list.png" width="230" alt="Feeds, Unread: a page of articles with summaries, 1 of 6"><br><sub>Feeds, a list</sub></td>
    <td align="center"><img src="docs/images/feeds-article.png" width="230" alt="Feeds: an article set like a book page, 2 of 5"><br><sub>Feeds, an article</sub></td>
    <td align="center"><img src="docs/images/files.png" width="230" alt="Files: storage, folders, Recent, Bookmarks and Trash"><br><sub>Files</sub></td>
  </tr>
</table>

## How this repository is laid out

| Folder | What is in it |
|---|---|
| `installer/` | Check, back up, install, restore, unlock. Python, with its tests and a pretend Palma. |
| `device/palma/` | What makes the shared system fit the Palma: patches to the display engine and apps, pictures, start-up scripts. |
| `apps/camera/`, `libs/booked-ui/` | The Camera app and the shared look it uses. |
| `tools/` | Builds the system image and the installer's image folder. |

The display engine and the other apps are shared by all BookedOS devices. Their source is in
[bookedos-go7](https://github.com/bookedos/bookedos-go7); [docs/BUILD.md](docs/BUILD.md) says which version this is
built from.

## Contributing

Issues and pull requests are welcome: read [CONTRIBUTING.md](CONTRIBUTING.md). Security problems go to
[SECURITY.md](SECURITY.md), not to issues.

## Support the work

BookedOS is free and has no ads. If you want to help pay for its development, the quickest way is
[a donation on Ko-fi](https://ko-fi.com/bookedos). With a GitHub account you can also
[sponsor on GitHub](https://github.com/sponsors/bookedos).

## Licence

BookedOS is free software: you can redistribute it and modify it under the terms of the GNU Affero General Public
License, version 3 only ([LICENSE](LICENSE)). Third-party components keep their own licences: see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The BookedOS name and logo are trademarks: see
[TRADEMARKS.md](TRADEMARKS.md).

BookedOS is an independent project. It is not made by, endorsed by or affiliated with Onyx International (Boox),
Google, or the LineageOS project.
