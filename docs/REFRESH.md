# How the screen refreshes

E-Ink Settings > Refresh, or the Quick Panel. A tap in the Quick Panel sets the app in front for now; a hold saves it for that
app.

| Choice | What it is for |
|---|---|
| Auto | The default. Draws new screens the way HD does and scrolls fast; the full grays come back about a second after you lift your finger. One full clean, a flash, after about 10 scrolls or app changes. |
| Regal, HD | Boox's own modes for reading, sent the way Boox's software sends them. |
| Speed | Boox's mode for motion, and the one for video. The picture stays in the display's own dots, which stand in for grays. |
| Fast | Like Auto, for everything that moves, not only scrolling. |
| Quality | Full grays for every change. |
| Page by page | Scrolls a page at a time. |
| Web | For websites. Offered for a single app only. |

## What the display does by itself

The Palma's display chip can redraw a moving picture on its own. BookedOS switches that on when something starts to move, and
off just before the grays come back. While it is on, it draws grays as fine dots, so a video or a photo you scroll past keeps
its shading.

It cannot erase a gray picture that is already on the screen. That is why the Camera flashes once when it opens and when you
move on after holding still: the flash clears the old picture, so it does not stay behind as a ghost.

A full clean always flashes the whole screen, whatever part of it needed one. So Reader uses it only when it opens, when you ask for
it, and after the number of page turns set in Auto Clean Screen.

Auto, Regal, HD and Speed work the same in the Light and the Dark theme.

## Contrast

Home, Settings and system pages are drawn in strong black and white. Every other app gets a softer contrast that keeps the
grays in pictures.

The code: `device/palma/epdbridge/` here, on top of the shared
[display engine](https://github.com/bookedos/bookedos-go7/tree/main/docs/refresh-engine).
