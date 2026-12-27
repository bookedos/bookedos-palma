#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Run the BookedOS recipe (the shared source's scripts/gsi/patch-aosp17.py, the Go 7's) on the Palma's ginkgo base, with the
Palma's additions applied in memory. The recipe file itself is never edited: it belongs to the Go 7 work. Each
addition replaces one exact piece of the recipe's source and must match exactly once, so a recipe change that moves
or removes it stops this tool instead of silently skipping the addition.

Additions (each derived from ginkgo's own binaries):
  1. services.jar: HostingRecord.usesNativeAppZygote in LineageOS 24.0 ginkgo 20261118 is at classes.dex 0x376948,
     bytes 5500 9245 0f00 (iget-boolean v0,v0,mIsNativeService field@4592 ; return v0); callers: the same two
     ProcessList sites as the Go 7's (dexdump, 2026-11-19).

  python3 -I tools/palma_recipe.py SRC.img OUT.img [the base recipe's own switches, such as --release: tools/build_release.py]
"""
import os, sys

# The base recipe is frozen at shared source commit 5e4e01d since 2026-12-26 (asked for, with everything adapted
# to the Palma). It moves only on purpose, for newer shared work.
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RECIPE = f"{ROOT}/tools/base_recipe_2026-12-26.py"
RECIPE_HOME = f"{ROOT}/downloads/base-src-5e4e01d/scripts/gsi/patch-aosp17.py"   # git archive of that commit; its downloads/ is linked to the shared one

ADDITIONS = [
    ('0x36baa8: ("55001c450f00", "LineageOS 24.0 CP2A.260605.016 usesNativeAppZygote")}',
     '0x36baa8: ("55001c450f00", "LineageOS 24.0 CP2A.260605.016 usesNativeAppZygote"),\n'
     '                    0x376948: ("550092450f00", "LineageOS 24.0 ginkgo 20261118 usesNativeAppZygote")}'),
    # 2. Jelly in the Booked look, made from ginkgo's own Jelly 0c2367404db7 by tools/palma_jelly.py (same version 17
    #    as the Go 7's; only the three styled layouts and the signature differ from ginkgo's, checked 2026-11-19)
    ('LINEAGE_JELLY_APK = f"{BASE}/downloads/gsi/lineage-inputs/Jelly.apk"',
     f'LINEAGE_JELLY_APK = "{ROOT}/downloads/palma-base/inputs/Jelly.apk"'),
    ('LINEAGE_JELLY_PIN = "7382843050cd"', 'LINEAGE_JELLY_PIN = "9564d5b07d30"'),
    ('LINEAGE_JELLY_BASE = "7bc7b0e14bcf"', 'LINEAGE_JELLY_BASE = "0c2367404db7"'),
    # 3. tethering and virt from ginkgo's own modules: the Go 7's are rebuilt from the Pixel build, whose native code
    #    (libnetd_resolv, libutils, libhttpengine ...) is ARMv8.2-only (tools/armv8_check.py, 2026-11-19).
    #    tethering: tools/palma_tethering.py (build-tethering.py + the ClatCoordinator abort branch nop) on ginkgo's capex;
    #    virt: ginkgo's own module unchanged (already an ext4 payload, the slim no-VM set; the Go 7 rebuilt only to
    #    leave the Pixel build's EROFS payload behind).
    ('TETHER_CAPEX_LINEAGE = f"{BASE}/downloads/gsi/lineage-m3/modules/com.android.tethering.capex"',
     f'TETHER_CAPEX_LINEAGE = "{ROOT}/downloads/palma-base/modules2/boox-tethering-ginkgo.capex"'),
    ('VIRT_APEX_LINEAGE = f"{BASE}/downloads/gsi/lineage-m3/modules/com.android.virt.apex"',
     f'VIRT_APEX_LINEAGE = "{ROOT}/downloads/palma-base/modules/com.android.virt.apex"'),
    # 4. SELinux: the recipe's su rule for /dev/ebc names ebc_device, a type only the Go 7's vendor policy defines.
    #    The Palma's vendor (30.0) has no such type, so secilc fails ("Failed to resolve allow statement") and
    #    first-stage init reboots to the bootloader: the first ginkgo DSU boot, 2026-11-19. Without the rule the
    #    split policy compiles with the Palma's vendor policy, -c 30 and 31 (tools/palma_policy_check.py).
    ('    "(allow su ebc_device (chr_file (open read write ioctl getattr)))",\n', ''),
    # 5. The Palma HAS a camera (REQUIREMENTS: the camera must work; plan P4.2: Aperture kept). The Go 7 recipe drops
    #    LineageOS's camera app and the extensions proxy; the Palma keeps both. The vendor's own Snapcam cannot build a
    #    session on Android 17 (it reflects on a removed hidden method: "createCameraSessionWithSessionConfiguration
    #    method is not exist", black preview, no picture; guest 7, 2026-11-19).
    ('LINEAGE_REMOVE_DIRS = [\n    "/system/product/app/Aperture", "/system/product/app/ApertureLensLauncher",   # camera (the Go 7 has none)\n'
     '    "/system/app/CameraExtensionsProxy",\n',
     'LINEAGE_REMOVE_DIRS = [\n    # Palma: Aperture, ApertureLensLauncher and CameraExtensionsProxy kept (tools/palma_recipe.py addition 5)\n'),
    # 6. (2026-11-20 to 11-22) the daemon and E-Ink Settings with the Palma profile came from downloads/palma-inputs; since
    #    the shared line was merged into the Go 7 work (2026-11-22) the recipe's own pinned inputs are those builds.
    # 7. (2026-11-29, test systems 29 and 30) the cover's "After any sleep" switch (cover_open_any) and, from test system
    #    30, the camera finder's live mode (MODE_LIVE): daemon and E-Ink Settings 0.1.5
    #    built from the shared source, taken from downloads/palma-inputs so the shared recipe's pins (the Go 7's
    #    release work) stay as they are. Drop this addition once the shared recipe pins builds that include it.
    #    Test system 33 (2026-12-02): the left button and power button slots (daemon = test system 31's plus only that change) on the Buttons page (E-Ink Settings 0.1.6).
    ('        bridge_bin, settings_apk = f"{CP4A_INPUTS}/epdbridge", f"{CP4A_INPUTS}/EpdSettings.apk"',
     f'        bridge_bin, settings_apk = "{ROOT}/downloads/palma-inputs/epdbridge.3b59988d6d58", '
     f'"{ROOT}/downloads/palma-inputs/EpdSettings.apk.843aef45638b"'),
    # 8. (2026-12-26) Weather 1.1.8 and Feeds 0.1.2: the shared apps with the Palma's narrow-screen fixes (device/palma/apps)
    ('(f"{BASE}/apps/weather/dist/bookedweather-1.1.7.apk", "BookedWeather", "1c2047bd40a6")',
     f'("{ROOT}/downloads/palma-inputs/weather.apk.d4bb81161b39", "BookedWeather", "d4bb81161b39")'),
    ('(f"{BASE}/apps/feeds/dist/bookedfeeds-0.1.1.apk", "BookedFeeds", "5d9621499c81")',
     f'("{ROOT}/downloads/palma-inputs/feeds.apk.f13899bdcbb1", "BookedFeeds", "f13899bdcbb1")'),
]
# pins of the Palma inputs above (sha256, first 16): checked before the recipe runs
PINS = {f"{ROOT}/downloads/palma-base/modules2/boox-tethering-ginkgo.capex": "d69e5c742045a4af",
        f"{ROOT}/downloads/palma-base/inputs/Jelly.apk": "9564d5b07d30",
        f"{ROOT}/downloads/palma-inputs/epdbridge.3b59988d6d58": "3b59988d6d58",
        f"{ROOT}/downloads/palma-inputs/EpdSettings.apk.843aef45638b": "843aef45638b"}


def main():
    if len([a for a in sys.argv if not a.startswith("--")]) < 3:
        sys.exit(__doc__)
    import hashlib
    for p, pin in PINS.items():
        if not os.path.exists(p) or not hashlib.sha256(open(p, "rb").read()).hexdigest().startswith(pin):
            sys.exit("Palma input missing or not its pin %s: %s" % (pin, p))
    src = open(RECIPE).read()
    for old, new in ADDITIONS:
        n = src.count(old)
        if n != 1:
            sys.exit("recipe changed: an addition's anchor matches %d times:\n  %s" % (n, old[:100]))
        src = src.replace(old, new)
    sys.argv = [RECIPE] + sys.argv[1:]
    code = compile(src, RECIPE, "exec")
    exec(code, {"__name__": "__main__", "__file__": RECIPE_HOME})   # its inputs are found from the shared source's root


if __name__ == "__main__":
    main()
