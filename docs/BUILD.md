# Building BookedOS for the Boox Palma

**What you can build from this repository today: the installer, the Camera, and the display engine, E-Ink Settings, Weather,
Feeds, Reader and System update with the shared source. The whole system image cannot be rebuilt from here yet**: "The system image" below lists
what is missing.

The build runs on macOS, where it was developed; the scripts name Homebrew's tools by path.

## What you need

- Python 3.10 or newer, JDK 21 and the Android SDK build tools (Android Studio's own work).
- Docker, for the display engine.
- `e2fsprogs` and `llvm` from Homebrew.
- About 60 GB free.

## The shared source

The display engine, the other apps and the base recipe come from
[bookedos-go7](https://github.com/bookedos/bookedos-go7). Clone it to `downloads/shared` in this repository:

```sh
git clone https://github.com/bookedos/bookedos-go7 downloads/shared
export BOOKEDOS_BASE=f871f35e47ffbc081518c927daf0b61b09b098ae
```

`BOOKEDOS_BASE` is the exact version the Palma's patches are made for. A different one may not take them.

## The parts

The display engine is built in a small Alpine container. Make it once:

```sh
docker build -t boox-bridge-builder:1 -f downloads/shared/tools/epdbridge/builder.Dockerfile downloads/shared/tools/epdbridge
```

Then:

```sh
device/palma/epdbridge/build.sh          # the display engine, from the shared source plus the Palma's patches
device/palma/epdsettings/build.sh        # E-Ink Settings
device/palma/apps/build.sh weather       # and feeds, reader, updater
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ANDROID_HOME="$HOME/Library/Android/sdk"
(cd apps/camera && ./gradlew assembleRelease test)
```

## The system image

How it is made, so the steps can be read and checked:

1. `tools/assemble_ginkgo.py` puts together the base from a LineageOS 24 build for a phone with the same class of
   processor (the Palma's is ARMv8.0, so builds for newer phones do not run on it).
2. `tools/build_release.py VERSION BUILD` runs the shared recipe on that base with the Palma's additions
   (`tools/palma_recipe.py`), adds the Palma's own files (`tools/palma_device_layer.py`), signs every BookedOS app with the
   release key (`tools/sign_apps.py`), checks the security policy
   against the Palma's, and packs the image folder the installer takes.

An update for a Palma that already runs BookedOS holds only what changed: `tools/make_update.py NEW OLD` compares finished
images and hands the files to the shared release tool, which packs and signs them. See [UPDATES.md](UPDATES.md).

These steps do not run for you yet. They need, and this repository does not have:

- the LineageOS build, and Boox's own system for the policy check and the partition table: not ours to hand out
- the base recipe's other inputs: the packed apps and overlays, each pinned to the exact file that was tested, so an app
  you build yourself does not match its pin
- code the Palma compiled on its own first start, kept so that later first starts are shorter
- the keys that sign the update lists, which stay private; the image carries the public half
- the release key the apps are signed with, which stays private: with a key of your own, change `CERT` in that tool, and
  know that Android will not put your build of an app over ours
- the container for the Android tools (`boox-tools:1`), the tethering builder, and the list of private words the finished
  image is searched for

Making this possible for others is on the list. The installer never carries Boox's files; it takes them from the owner's
own backup.

## The installer

```sh
python3 installer/tests/parallel.py      # all tests; no device, no network
python3 installer/palma.py --dry-run     # the menu with a pretend Palma
```
