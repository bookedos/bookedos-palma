#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Assemble the Palma's LineageOS base system image from the official LineageOS 24 ginkgo nightly (ARMv8.0, the Palma's
CPU class). The Palma counterpart of the shared source's tools/gsi/assemble_lineage.py, which
does the same for the Go 7 from the Pixel Tablet build (whose ARMv8.2-only code cannot run on the Palma).

ginkgo already carries product and system_ext as real directories inside one system image, the shape the recipe
wants. So instead of copying KEEP items in, this tool decides every file under /system/product and /system/system_ext
by rule (first match wins) and removes the DROP and SWAP ones inside a copy of the image:

  DROP  Xiaomi/Qualcomm device parts (radio, IMS, DPM, FM, alarm HAL clients), the phone apps the Go 7 build does not
        have (Dialer, Contacts, messaging, ...), ginkgo's device overlays, the payments wallet panel
  SWAP  the LineageOS parts BookedOS replaces (DeskClock, Updater), as on the Go 7
  KEEP  everything else: open-source Android and LineageOS

/system itself (boot classpath, libraries, binaries) stays whole, as on the Go 7. Then, as the Go 7 tool does:
product and system_ext build.prop written neutral from the June GSI with LineageOS's build values, and the June
GSI's skip_mount.cfg (so the Palma's own product/system_ext partitions are not mounted over ours) with its
/system/etc/init/config link. Every read and write is by exact path inside the images (debugfs): the Mac's disk is
case-insensitive. Writes reports/ginkgo-base/allowlist.tsv. Nothing in the source images changes.

  python3 -I tools/assemble_ginkgo.py OUT.img
"""
import csv, hashlib, os, re, shutil, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
E2 = "/opt/homebrew/opt/e2fsprogs/sbin"
SRC = f"{ROOT}/downloads/lineage-ginkgo/src/system.img"
ZIP_SHA = "7c2e82c2b2246c6531cc3a4ae2097a76982169db28a739ab55f5e3f2eea84e00"
JUNE = f"{ROOT}/downloads/shared/downloads/gsi/a17/system.img"
REPORT = f"{ROOT}/reports/ginkgo-base"
SIZE = "4400M"                 # the recipe's working size, as on the Go 7

sys.path.insert(0, f"{ROOT}/downloads/shared/tools/gsi")
import assemble_lineage as GO7  # noqa: E402  (shared helpers: neutral_buildprop, walk, meta, run_debugfs)
GO7.DEBUGFS = f"{E2}/debugfs"

PHONE_APPS = r"Dialer|Contacts|messaging|WAPPushManager|PhotoTable|CarrierConfig|ImsServiceEntitlement|PowerOffAlarm"
QCOM_APPS = r"FM2|QtiTelephonyService|qcrilmsgtunnel|ims|dpmserviceapp"
QCOM_JARS = r"com\.qti\.dpmframework|dpmapi|qcrilhook|qti-telephony-hidl-wrapper|qti-telephony-utils|vendor\.qti\.[\w.@-]+|ims-ext-common"
RULES = [
    (r"^(app|priv-app)/(" + PHONE_APPS + r")(/|$)", "DROP", "phone app the Go 7 build does not carry"),
    (r"^(app|priv-app)/(" + QCOM_APPS + r")(/|$)", "DROP", "Qualcomm device app (radio, IMS, DPM, FM)"),
    (r"^framework/(oat/[^/]+/)?(" + QCOM_JARS + r")\.", "DROP", "Qualcomm framework library (radio, IMS, DPM, alarm)"),
    (r"^lib(64)?/(vendor\.qti\.|com\.qualcomm\.|libqcomfm|libims|lib-imsv|libdpm)", "DROP", "Qualcomm native library"),
    (r"^(bin/dpmd|etc/init/dpmd\.rc|etc/dpm(/|$))", "DROP", "Qualcomm DPM service"),
    (r"^etc/permissions/(com\.qti\.|dpmapi|qcrilhook|qti_|telephony_system-ext_privapp-permissions-qti|ims_ext_common|"
     r"com\.android\.(contacts|dialer|imsserviceentitlement|carrierconfig)\.xml|privapp_whitelist_com\.android\.dialer)",
     "DROP", "permissions for dropped parts"),
    (r"^etc/sysconfig/(qti_|com\.android\.messaging)", "DROP", "system config for dropped parts"),
    (r"^overlay/(.*__lineage_ginkgo__.*|LineageSDKGinkgo\.apk|ApertureGinkgo(/|$))", "DROP",
     "ginkgo device overlay (our own overlays set the Palma's values)"),
    (r"^priv-app/QuickAccessWallet(/|$)", "DROP", "payments wallet panel; no use without Google Wallet"),
    (r"^(app|priv-app)/DeskClock(/|$)|^etc/sysconfig/.*deskclock", "SWAP", "BookedClock replaces it"),
    (r"^(priv-app/Updater(/|$)|etc/init/init\.lineage-updater\.rc|etc/permissions/Updater\.xml|"
     r"etc/default-permissions/default-permissions_org\.lineageos\.updater\.xml)", "SWAP", "BookedUpdater replaces it"),
    (r".", "KEEP", "open-source Android or LineageOS"),
]


def decide(rel):
    for rx, d, why in RULES:
        if re.search(rx, rel):
            return d, why


def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 24), b""):
            h.update(b)
    return h.hexdigest()


def main(out):
    zipf = f"{ROOT}/downloads/lineage-ginkgo/lineage-24.0-20261118-nightly-ginkgo-signed.zip"
    if sha(zipf) != ZIP_SHA:
        sys.exit("the ginkgo zip is not the verified 20261118 nightly")
    rows, drop = [], []
    trees = {}
    for part in ("product", "system_ext"):
        tree = GO7.walk(SRC, f"/system/{part}")
        trees[part] = tree
        for p, (kind, *_r) in sorted(tree.items()):
            if kind == "d":
                continue
            rel = p[len(f"/system/{part}/"):]
            d, why = decide(rel)
            rows.append((part, rel, d, why))
            if d != "KEEP":
                drop.append(p)
    # directories left empty by the drops go too (deepest first)
    gone = set(drop)
    dirs = []
    for part, tree in trees.items():
        ds = sorted((p for p, v in tree.items() if v[0] == "d"), key=lambda x: -x.count("/"))
        for d in ds:
            kids = [p for p in tree if os.path.dirname(p) == d]
            if kids and all(k in gone for k in kids):
                gone.add(d)
                dirs.append(d)
    os.makedirs(REPORT, exist_ok=True)
    with open(f"{REPORT}/allowlist.tsv", "w", newline="") as f:
        w = csv.writer(f, delimiter="\t", lineterminator="\n")
        w.writerow(["partition", "path", "decision", "reason"])
        w.writerows(rows)
    count = {}
    for _, _, d, _ in rows:
        count[d] = count.get(d, 0) + 1
    print("decided %d files: %s; empty directories removed: %d" % (len(rows), count, len(dirs)))

    shutil.copyfile(SRC, out)
    subprocess.run([f"{E2}/e2fsck", "-f", "-y", out], capture_output=True)
    r = subprocess.run([f"{E2}/resize2fs", out, SIZE], capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit("resize2fs: " + (r.stderr or r.stdout))
    cmds = ['rm "%s"' % p for p in drop] + ['rmdir "%s"' % d for d in dirs]

    # neutral build.prop for product and system_ext (June identity, LineageOS build values), as on the Go 7
    work = tempfile.mkdtemp(prefix="assemble-ginkgo-")
    cat = lambda img, path: "\n".join(l for l in GO7.run_debugfs(img, ['cat "%s"' % path]).splitlines()
                                      if not l.startswith("debugfs"))
    for part in ("product", "system_ext"):
        p = f"/system/{part}/etc/build.prop"
        kind, mode, uid, gid = trees[part][p]
        label = GO7.meta(SRC, [p])[p][0]
        local = f"{work}/buildprop-{part}"
        open(local, "w").write(GO7.neutral_buildprop(cat(JUNE, p), cat(SRC, p), part))
        cmds += ['rm "%s"' % p, 'write "%s" "%s"' % (local, p), 'set_inode_field "%s" mode 0%s' % (p, mode),
                 'set_inode_field "%s" uid %s' % (p, uid), 'set_inode_field "%s" gid %s' % (p, gid),
                 'ea_set "%s" security.selinux %s' % (p, label)]

    # skip_mount.cfg and the /system/etc/init/config link, from the June GSI
    cfg = "/system/system_ext/etc/init/config/skip_mount.cfg"
    jw = GO7.walk(JUNE, "/system/system_ext/etc/init")
    jm = GO7.meta(JUNE, ["/system/system_ext/etc/init/config", cfg, "/system/etc/init/config"])
    _, dm, du, dg = jw["/system/system_ext/etc/init/config"]
    _, fm, fu, fg = jw[cfg]
    local = f"{work}/skip_mount.cfg"
    GO7.run_debugfs(JUNE, ['dump "%s" "%s"' % (cfg, local)])
    if not os.path.exists(local):
        sys.exit("cannot read skip_mount.cfg from the June GSI")
    d = "/system/system_ext/etc/init/config"
    cmds += ['mkdir "%s"' % d, 'set_inode_field "%s" mode 0%s' % (d, dm), 'set_inode_field "%s" uid %s' % (d, du),
             'set_inode_field "%s" gid %s' % (d, dg), 'ea_set "%s" security.selinux %s' % (d, jm[d][0]),
             'write "%s" "%s"' % (local, cfg), 'set_inode_field "%s" mode 0%s' % (cfg, fm),
             'set_inode_field "%s" uid %s' % (cfg, fu), 'set_inode_field "%s" gid %s' % (cfg, fg),
             'ea_set "%s" security.selinux %s' % (cfg, jm[cfg][0]),
             'symlink "/system/etc/init/config" "%s"' % jm["/system/etc/init/config"][1],
             'ea_set "/system/etc/init/config" security.selinux %s' % jm["/system/etc/init/config"][0]]

    log = GO7.run_debugfs(out, cmds, write=True)
    open(out + ".assemble.log", "w").write(log)
    shutil.rmtree(work, ignore_errors=True)
    bad = [l for l in log.splitlines() if re.search(r"rror|No such|ailed|not found|exists|not empty", l)]

    # verify inside the result: every DROP/SWAP path gone, every KEEP file present, the new files read back
    after = {}
    for part in ("product", "system_ext"):
        after.update(GO7.walk(out, f"/system/{part}"))
    left = [p for p in drop if p in after]
    missing = [f"/system/{pt}/{rel}" for pt, rel, dd, _ in rows if dd == "KEEP" and f"/system/{pt}/{rel}" not in after]
    skip = cat(out, cfg)
    link = GO7.meta(out, ["/system/etc/init/config"])["/system/etc/init/config"][1]
    fsck = subprocess.run([f"{E2}/e2fsck", "-f", "-n", out], capture_output=True, text=True)
    print("debugfs complaints %d; dropped still present %d; kept missing %d; skip_mount.cfg %s; config link -> %s; "
          "e2fsck %s" % (len(bad), len(left), len(missing), skip.split(), link,
                         "clean" if fsck.returncode == 0 else "ERRORS"))
    for l in (bad + left + missing)[:20]:
        print("  " + l)
    ok = not bad and not left and not missing and fsck.returncode == 0 and "/product" in skip
    if ok:
        print("%s sha256 %s" % (out, sha(out)))
    return 0 if ok else 1


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    sys.exit(main(sys.argv[1]))
