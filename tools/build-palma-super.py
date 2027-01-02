#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Build the Palma's super image and vbmeta_b for the first BookedOS install (plan P4.3), host only. Nothing here touches
the device; the install itself is a separate, approved step.

Layout (slot b, the Palma's active slot), from the stock super's own geometry (lpdump of the verified backup,
metadata slot 1, 2026-11-19): super 4,294,967,296 bytes, 4 KiB blocks, alignment 524,288, alignment offset 491,520,
metadata 65,536 x 3 slots, group qti_dynamic_partitions_b capped at 4,290,772,992 bytes.
  system_b      BookedOS (tools/palma_device_layer.py output), resized to SYSTEM_SIZE; product and system_ext are
                folders inside it and skip_mount.cfg tells first-stage init not to mount the partitions
  vendor_b      the EXACT stock 4.2 vendor_b bytes from the verified backup (sha256 pinned; its /data line has no
                dirsync, unlike the Go 7's)
  product_b, system_ext_b   4 MiB empty ext4 placeholders: the vendor fstab lists them as first_stage_mount
                without nofail, so they exist even though skip_mount.cfg keeps them unmounted (as the Go 7's M3 layout)
system_b is not marked read-only (2027-01-01): Android mounts it read-only all the same, and only the updater, as root, makes
it writable while it replaces files. Unmarked, nothing depends on how a kernel treats writes to a map marked read-only.
Plan P4.3: no odm, no second system, no COW, no virtual A/B flag.
vbmeta_b: avbtool make_vbmeta_image --flags 2 (verification disabled), padded to the 65,536-byte partition: the
Go 7's proven way of booting a rebuilt system on an unlocked unit (the vendor fstab mounts system/system_ext/product
with avb=vbmeta_system; with top-level verification off, first-stage init sets up no dm-verity).

Checks: every partition cut back out of the finished super equals its source byte for byte; lpdump of metadata slot 1
shows exactly these partitions in that group; vbmeta_b is the partition size and avbtool reads its flags as 2.

  python3 -I tools/build-palma-super.py SYSTEM.img OUTDIR
"""
import hashlib, json, os, re, shutil, subprocess, sys, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
E2 = "/opt/homebrew/opt/e2fsprogs/sbin"
AVBTOOL = f"{ROOT}/downloads/shared/downloads/tools/avbtool"
VENDOR = f"{ROOT}/backups/palma-whole-2026-11-19/parts-4.2/vendor_b.img"
VENDOR_SHA = None            # filled from the backup's manifest below (the verified copy is the pin)
SUPER_SIZE, ALIGN, ALIGN_OFF = 4294967296, 524288, 491520
GROUP, GROUP_CAP = "qti_dynamic_partitions_b", 4290772992
SYSTEM_SIZE = 3072 * 1048576          # ~3 GiB budget (plan), about 1 GiB free inside after the BookedOS files
PLACEHOLDER = 4 * 1048576
VBMETA_PART = 65536
OK, BAD = "[ok]  ", "[!!]  "


def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1 << 22), b""):
            h.update(b)
    return h.hexdigest()


def docker(args, mount):
    env = dict(os.environ, PATH="/opt/homebrew/bin:" + os.environ["PATH"])
    return subprocess.run(["docker", "run", "--rm", "-v", f"{mount}:/w", "-u", f"{os.getuid()}:{os.getgid()}",
                           "boox-tools:1"] + args, capture_output=True, text=True, env=env)


def placeholder(path, label):
    if os.path.exists(path):
        os.unlink(path)
    r = subprocess.run([f"{E2}/mke2fs", "-q", "-F", "-t", "ext4", "-b", "4096", "-m", "0",
                        "-O", "^has_journal,^metadata_csum,^64bit,^orphan_file", "-L", label,
                        "-U", "b00c0ed0-0000-4000-8000-000000000001", "-E", "hash_seed=b00c0ed0-0000-4000-8000-000000000002",
                        "-T", "default", path, "4M"], capture_output=True, text=True,
                       env=dict(os.environ, E2FSPROGS_FAKE_TIME="1230768000"))
    if r.returncode:
        sys.exit(BAD + "mke2fs placeholder: " + r.stderr)


def main(src, out):
    t0 = time.time()
    os.makedirs(out, exist_ok=True)
    out = os.path.abspath(out)
    # the vendor pin: the stock vendor_b exactly as cut from the twice-verified backup
    vsha = sha(VENDOR)
    rec = f"{ROOT}/backups/palma-whole-2026-11-19/parts-4.2/vendor_b.img.sha256"
    if os.path.exists(rec) and open(rec).read().split()[0] != vsha:
        sys.exit(BAD + "vendor_b.img differs from its recorded sha256")
    if os.path.getsize(VENDOR) != 537362432:
        sys.exit(BAD + "vendor_b.img is not the stock vendor_b size")
    fst = subprocess.run([f"{E2}/debugfs", "-R", "cat /etc/fstab.default", VENDOR], capture_output=True, text=True).stdout
    data = [l for l in fst.splitlines() if re.match(r"^\S*userdata\s+/data\s", l)]
    if len(data) != 1 or "dirsync" in data[0]:
        sys.exit(BAD + "vendor /data line missing or carries dirsync")
    print(OK + f"vendor_b: stock 4.2 bytes (sha256 {vsha[:16]}), /data mounted without dirsync")

    # system_b: a copy of the device-layer image, checked and resized to the slot size
    sysimg = f"{out}/system_b.img"
    shutil.copyfile(src, sysimg)
    with open(sysimg, "rb") as f:
        f.seek(1080)
        if f.read(2) != b"\x53\xef":
            sys.exit(BAD + "system image is not ext4")
    r = subprocess.run([f"{E2}/e2fsck", "-f", "-y", sysimg], capture_output=True, text=True)
    if r.returncode not in (0, 1):
        sys.exit(BAD + "e2fsck before resize: " + r.stdout[-400:])
    r = subprocess.run([f"{E2}/resize2fs", sysimg, f"{SYSTEM_SIZE // 1048576}M"], capture_output=True, text=True)
    if r.returncode:
        sys.exit(BAD + "resize2fs: " + (r.stderr or r.stdout)[-400:])
    with open(sysimg, "r+b") as f:
        f.truncate(SYSTEM_SIZE)
    r = subprocess.run([f"{E2}/e2fsck", "-f", "-n", sysimg], capture_output=True, text=True)
    if r.returncode:
        sys.exit(BAD + "e2fsck after resize: " + r.stdout[-400:])
    df = subprocess.run([f"{E2}/dumpe2fs", "-h", sysimg], capture_output=True, text=True).stdout
    bc = int(re.search(r"Block count:\s+(\d+)", df).group(1)); fb = int(re.search(r"Free blocks:\s+(\d+)", df).group(1))
    print(OK + f"system_b: {SYSTEM_SIZE:,} bytes, ext4 clean, {fb * 4096 / 1048576:,.0f} MiB free of {bc * 4096 / 1048576:,.0f}")

    ph = {n: f"{out}/{n}.img" for n in ("product_b", "system_ext_b")}
    for n, p in ph.items():
        placeholder(p, n[:-2])
    parts = [("system_b", sysimg), ("vendor_b", VENDOR), ("product_b", ph["product_b"]),
             ("system_ext_b", ph["system_ext_b"])]
    # vendor_b lives in backups/: give the container one folder holding all four sources
    vlink = f"{out}/vendor_b.img"
    if os.path.exists(vlink):
        os.unlink(vlink)
    shutil.copyfile(VENDOR, vlink)
    parts[1] = ("vendor_b", vlink)
    sizes = {n: os.path.getsize(p) for n, p in parts}
    total = sum(sizes.values())
    for n, b in sizes.items():
        print("      %-13s %14s bytes" % (n, f"{b:,}"))
    print((OK if total <= GROUP_CAP else BAD) + f"total {total:,} of the group cap {GROUP_CAP:,} "
          f"(headroom {(GROUP_CAP - total) / 1048576:,.0f} MiB)")
    if total > GROUP_CAP:
        return 1

    super_img = f"{out}/super.img"
    if os.path.exists(super_img):
        os.unlink(super_img)
    cmd = ["lpmake", "--metadata-size", "65536", "--metadata-slots", "3", "--super-name", "super",
           "--device", f"super:{SUPER_SIZE}:{ALIGN}:{ALIGN_OFF}", "--group", f"{GROUP}:{GROUP_CAP}"]
    for n, p in parts:
        cmd += ["--partition", f"{n}:{'none' if n == 'system_b' else 'readonly'}:{sizes[n]}:{GROUP}", "--image", f"{n}=/w/{os.path.basename(p)}"]
    cmd += ["--output", "/w/super.img"]
    r = docker(cmd, out)
    if r.returncode or not os.path.exists(super_img):
        print(BAD + "lpmake failed: " + (r.stdout + r.stderr)[-1500:]); return 1
    if os.path.getsize(super_img) > SUPER_SIZE:
        print(BAD + "larger than super"); return 1
    print(OK + f"super.img {os.path.getsize(super_img):,} bytes (the partition is {SUPER_SIZE:,})")

    d = docker(["lpdump", "-s", "1", "/w/super.img"], out).stdout
    flags = re.search(r"Header flags:\s*(.*)", d)
    print("      metadata slot 1: " + "; ".join(l.strip() for l in d.splitlines()
                                              if any(k in l for k in ("Metadata max size", "Metadata slot count", "Header flags"))))
    if flags and "virtual_ab" in flags.group(1):
        print(BAD + "virtual A/B flag set"); return 1
    ext, cur, inside, attr = {}, None, False, {}
    for l in d.splitlines():
        if l.startswith("Partition table"):
            inside = True; continue
        if inside and re.match(r"^[A-Z]", l):
            inside = False
        if not inside:
            continue
        m = re.match(r"\s*Name:\s*(\S+)", l)
        if m:
            cur = m.group(1); ext[cur] = []; continue
        m = re.match(r"\s*Group:\s*(\S+)", l)
        if m and m.group(1) != GROUP:
            print(BAD + f"{cur} in group {m.group(1)}"); return 1
        m = re.match(r"\s*Attributes:\s*(\S+)", l)
        if m:
            attr[cur] = m.group(1)
        m = re.match(r"\s*(\d+) \.\. (\d+) linear super (\d+)", l)
        if m and cur:
            ext[cur].append((int(m.group(3)), int(m.group(2)) - int(m.group(1)) + 1))
    ok = set(ext) == {n for n, _ in parts}
    print((OK if ok else BAD) + f"slot 1 partitions: {sorted(ext)}")
    good = [n for n, a in attr.items() if a == "none"] == ["system_b"]
    print((OK if good else BAD) + f"only system_b can be written by the updater: {attr}")
    ok &= good
    with open(super_img, "rb") as f:
        for n, p in parts:
            h, got = hashlib.sha256(), 0
            for start, count in ext.get(n, []):
                f.seek(start * 512); left = count * 512
                while left:
                    b = f.read(min(left, 1 << 22)); h.update(b); left -= len(b); got += len(b)
            good = got == sizes[n] and h.hexdigest() == sha(p)
            ok &= good
            print((OK if good else BAD) + f"{n:13s} {len(ext.get(n, []))} extent(s), {got:,} bytes, "
                  f"{'= source' if good else '!= source'}")
    if not ok:
        return 1

    vb = f"{out}/vbmeta_b-disabled.img"
    r = subprocess.run(["python3", AVBTOOL, "make_vbmeta_image", "--flags", "2", "--padding_size", str(VBMETA_PART),
                        "--output", vb], capture_output=True, text=True)
    info = subprocess.run(["python3", AVBTOOL, "info_image", "--image", vb], capture_output=True, text=True).stdout
    vok = r.returncode == 0 and os.path.getsize(vb) == VBMETA_PART and re.search(r"Flags:\s+2\b", info)
    print((OK if vok else BAD) + f"vbmeta_b-disabled.img {os.path.getsize(vb):,} bytes, flags 2 (verification disabled)")
    if not vok:
        return 1
    os.unlink(vlink)            # the vendor bytes are the backup's; the super carries them
    man = {"built": time.strftime("%Y-%m-%d %H:%M"), "system_source": os.path.abspath(src), "system_source_sha256": sha(src),
           "vendor_source": VENDOR, "vendor_sha256": vsha, "geometry": {"super": SUPER_SIZE, "alignment": ALIGN,
           "alignment_offset": ALIGN_OFF, "group": GROUP, "group_cap": GROUP_CAP, "metadata": "65536 x 3", "virtual_ab": False},
           "logical": sizes,
           "images": {"super": {"file": super_img, "size": os.path.getsize(super_img), "sha256": sha(super_img)},
                      "vbmeta_b": {"file": vb, "size": VBMETA_PART, "sha256": sha(vb)}}}
    json.dump(man, open(f"{out}/manifest.json", "w"), indent=1)
    print(OK + f"manifest {out}/manifest.json; done in {int(time.time() - t0)} s")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    sys.exit(main(sys.argv[1], sys.argv[2]))
