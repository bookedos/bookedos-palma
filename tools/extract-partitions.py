#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Cut named partitions out of whole-LUN backup images using each image's own primary GPT (host only, read-only on the
backup). Checks the GPT header CRC and the entry-array CRC, and refuses a partition that runs past the image.

usage: python3 -I tools/extract-partitions.py PASSDIR OUTDIR [name ...]     (no names: list every partition)
       PASSDIR holds lun0.img .. lun5.img (4096-byte sectors)
"""
import os, struct, sys, zlib, hashlib

BS = 4096


def gpt(img):
    with open(img, "rb") as f:
        f.seek(BS)
        hdr = f.read(92)
        if hdr[:8] != b"EFI PART":
            raise SystemExit("%s: no GPT signature at LBA 1" % img)
        hsize = struct.unpack_from("<I", hdr, 12)[0]
        f.seek(BS)
        h = bytearray(f.read(hsize))
        want = struct.unpack_from("<I", h, 16)[0]
        h[16:20] = b"\0\0\0\0"
        if zlib.crc32(bytes(h)) != want:
            raise SystemExit("%s: GPT header CRC mismatch" % img)
        ent_lba, n, esz, ecrc = struct.unpack_from("<QIII", hdr, 72)
        f.seek(ent_lba * BS)
        arr = f.read(n * esz)
        if zlib.crc32(arr) != ecrc:
            raise SystemExit("%s: GPT entry array CRC mismatch" % img)
    out = []
    for i in range(n):
        e = arr[i * esz:(i + 1) * esz]
        if e[:16] == b"\0" * 16:
            continue
        first, last = struct.unpack_from("<QQ", e, 32)
        name = e[56:128].decode("utf-16-le").rstrip("\0")
        out.append((name, first, last - first + 1))
    return out


def main():
    a = sys.argv[1:]
    if len(a) < 2:
        raise SystemExit(__doc__)
    src, dst, names = a[0], a[1], set(a[2:])
    found = {}
    for lun in range(6):
        img = os.path.join(src, "lun%d.img" % lun)
        size = os.path.getsize(img)
        for name, first, count in gpt(img):
            if (first + count) * BS > size:
                raise SystemExit("%s on LUN %d runs past the image" % (name, lun))
            found[name] = (lun, first, count)
            if not names:
                print("LUN %d  %-20s first %-10d blocks %-10d %8.1f MiB" % (lun, name, first, count, count * BS / 2**20))
    if not names:
        return
    missing = names - set(found)
    if missing:
        raise SystemExit("not in any GPT: %s" % sorted(missing))
    os.makedirs(dst, exist_ok=True)
    for name in sorted(names):
        lun, first, count = found[name]
        h = hashlib.sha256()
        with open(os.path.join(src, "lun%d.img" % lun), "rb") as f, open(os.path.join(dst, name + ".img"), "wb") as o:
            f.seek(first * BS)
            left = count * BS
            while left:
                b = f.read(min(left, 64 << 20))
                if not b:
                    raise SystemExit("short read in %s" % name)
                o.write(b); h.update(b); left -= len(b)
        print("%s  LUN %d  %d bytes  sha256 %s" % (name, lun, count * BS, h.hexdigest()))


if __name__ == "__main__":
    main()
