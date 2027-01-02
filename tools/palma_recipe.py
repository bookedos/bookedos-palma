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
    #    (2026-12-27) And the network service may read the plainly labelled bpf maps. This kernel gives everything under
    #    /sys/fs/bpf the one label fs_bpf; Android 17 expects net_shared, tethering and netd_shared to have their own and
    #    allows the network service only those, while netd and system_server may use fs_bpf too. Refused, it died with
    #    "EACCES map_netd_configuration_map" some seconds after Wi-Fi came up, and Android restarted with it ("Lost network
    #    stack", at most once in 6 hours, seen on test system 41 as a restart while the refresh modes were being changed).
    #    Read only, which is all that path asks for: writing would also turn on the hotspot's bpf offload, never tried here.
    ('    "(allow su ebc_device (chr_file (open read write ioctl getattr)))",\n',
     '    "(allow network_stack fs_bpf (file (read getattr)))",\n'
     # (2026-12-27) 37 of the 146 wake-up counters carry the plain sysfs label here: the reader was refused, wrote some 380
     # lines into the log each time and left them out of Android's battery statistics. Read only.
     '    "(allow system_suspend sysfs (file (read open getattr)))",\n'
     '    "(allow system_suspend sysfs_net (file (read open getattr)))",\n'),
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
     f'        bridge_bin, settings_apk = "{ROOT}/downloads/palma-inputs/epdbridge.a59056334409", '
     f'"{ROOT}/downloads/palma-inputs/EpdSettings.apk.1867e827b4e4"'),
    # 8. (2026-12-26) Weather 1.1.8 and Feeds 0.1.2: the shared apps with the Palma's narrow-screen fixes (device/palma/apps)
    ('(f"{BASE}/apps/weather/dist/bookedweather-1.1.7.apk", "BookedWeather", "1c2047bd40a6")',
     f'("{ROOT}/downloads/palma-inputs/weather.apk.d4bb81161b39", "BookedWeather", "d4bb81161b39")'),
    ('(f"{BASE}/apps/feeds/dist/bookedfeeds-0.1.1.apk", "BookedFeeds", "5d9621499c81")',
     f'("{ROOT}/downloads/palma-inputs/feeds.apk.f13899bdcbb1", "BookedFeeds", "f13899bdcbb1")'),
    # 10. (2026-12-28) Reader 0.1.4: its Theme starts at System default (was Light); 0.1.5 (2026-12-31): one flash panel; device/palma/apps/reader
    ('            apk = f"{CP4A_INPUTS}/{name}.apk"   # pinned in CP4A_INPUT_PINS\n',
     '            apk = f"{CP4A_INPUTS}/{name}.apk"   # pinned in CP4A_INPUT_PINS\n'
     f'        if lineage and name == "BookedReader": apk = "{ROOT}/downloads/palma-inputs/reader.apk.e57921ecd3a9"\n'),
    # 11. (2026-12-31) the status bar leaves a full-screen page again after a pop-up notification: tools/patch-systemui-headsup.py.
    #     (2027-01-02) a finger left down a little longer no longer turns the notification list into an empty page: tools/patch-systemui-longpress.py
    ('SYSTEMUI_TOOLS + ("patch-systemui-keyguardbar.py", "patch-systemui-immersive.py")',
     f'SYSTEMUI_TOOLS + ("patch-systemui-keyguardbar.py", "patch-systemui-immersive.py", "{ROOT}/tools/patch-systemui-headsup.py", "{ROOT}/tools/patch-systemui-longpress.py")'),
    ('[sys.executable, "-I", f"{BASE}/tools/{t}", local]', '[sys.executable, "-I", t if t.startswith("/") else f"{BASE}/tools/{t}", local]'),
    # 13. (2027-01-01) the early boot guard can undo a small update: it takes init's read-only mark off the system's device first
    # (device/palma/apps/updater/03-undo-at-early-init.patch). Without it a bad update restarted for ever
    ('EARLYGUARD = f"{UPDATER_SYS}/earlyguard/bookedos-earlyguard"', f'EARLYGUARD = "{ROOT}/downloads/palma-inputs/earlyguard.1f5da79e33ca"'),
    # 12. (2027-01-01) the updater, built here from the frozen source plus device/palma/apps/updater/*.patch: it goes on with the
    # screen off. The layer names the Palma's own update lists and keeps it in the image
    ('UPDATER_APK = f"{BASE}/apps/updater/dist/bookedupdater-1.4.6.apk"', f'UPDATER_APK = "{ROOT}/downloads/palma-inputs/updater.apk.f6497fbaa2c8"'),
    ('UPDATER_PIN = "f9d73a6d1b29"', 'UPDATER_PIN = "f6497fbaa2c8"'),
    # 9. (2026-12-27) the contrast of the stock refresh modes: see palma_colour_matrix
    ('    patch_cgroup2_mount(img, cmds, work)\n',
     '    patch_cgroup2_mount(img, cmds, work)\n    palma_colour_matrix(img, cmds, work, debugfs, put)\n'),
]
# pins of the Palma inputs above (sha256, first 16): checked before the recipe runs
PINS = {f"{ROOT}/downloads/palma-base/modules2/boox-tethering-ginkgo.capex": "d69e5c742045a4af",
        f"{ROOT}/downloads/palma-base/inputs/Jelly.apk": "9564d5b07d30",
        f"{ROOT}/downloads/palma-inputs/epdbridge.a59056334409": "a59056334409",
        f"{ROOT}/downloads/palma-inputs/EpdSettings.apk.1867e827b4e4": "1867e827b4e4",
        f"{ROOT}/downloads/palma-inputs/reader.apk.e57921ecd3a9": "e57921ecd3a9",
        f"{ROOT}/downloads/palma-inputs/updater.apk.f6497fbaa2c8": "f6497fbaa2c8",
        f"{ROOT}/downloads/palma-inputs/earlyguard.1f5da79e33ca": "1f5da79e33ca"}

SF = "/system/bin/surfaceflinger"
SF_ORIG = "f968ef531a918741428b4b89f06df064d6dbdacd2018b4163ba1ed062834cbe2"
SF_PATCHED = "fbe81272c6d5a6ed2439571164224037c66a3a48992299dba2e549ddfcd0a1ab"


def palma_colour_matrix(img, cmds, work, debugfs, put):
    """Boox puts a contrast on every picture before the panel gets it. Here the daemon asks SurfaceFlinger for the same with
    its colour matrix (call 1015), but this display's driver says it applies the matrix itself, so the GPU skips it. Display::getSkipColorTransform() const (file offset 0x3c72c0) is made to answer no: the GPU then does it as well.
    The hardware applies it too (found 2026-12-27, docs/research/STOCK-REFRESH.md), so the glass gets the contrast twice; the
    look was approved that way.
    Only the pinned build of LineageOS 24.0 ginkgo 20261118 is patched. Tried live on test system 43, 2026-12-27."""
    import hashlib
    local = f"{work}/surfaceflinger"; debugfs(img, f"dump {SF} {local}"); d = bytearray(open(local, "rb").read())
    h = hashlib.sha256(d).hexdigest()
    if h == SF_PATCHED: print("surfaceflinger: colour matrix already on the GPU"); return
    if h != SF_ORIG: sys.exit(f"surfaceflinger: unread build {h[:12]}; refusing to patch")
    d[0x3c72c0:0x3c72c8] = bytes.fromhex("00008052c0035fd6")   # mov w0, #0; ret
    if hashlib.sha256(d).hexdigest() != SF_PATCHED: sys.exit("surfaceflinger: the patched bytes are not the expected ones")
    open(local, "wb").write(d); put(img, cmds, local, SF, "0100755", "u:object_r:surfaceflinger_exec:s0"); cmds.append(f"set_inode_field {SF} gid 2000")   # as shipped: root shell
    print("surfaceflinger: the colour matrix is applied by the GPU (Boox's contrast)")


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
    exec(code, {"__name__": "__main__", "__file__": RECIPE_HOME, "palma_colour_matrix": palma_colour_matrix})   # its inputs are found from the shared source's root


if __name__ == "__main__":
    main()
