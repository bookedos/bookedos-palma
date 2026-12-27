#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Turn a block-based OTA's NAME.new.dat (already brotli-decompressed) plus NAME.transfer.list into a raw image.
Only the "new" and "erase"/"zero" commands of a full OTA are handled; anything else (a diff OTA) is refused.

usage: python3 -I tools/sdat2img.py system.transfer.list system.new.dat system.img
"""
import sys

BS = 4096


def ranges(s):
    v = [int(x) for x in s.split(",")]
    if v[0] != len(v) - 1:
        sys.exit("bad range list: %s" % s[:60])
    return list(zip(v[1::2], v[2::2]))


def main():
    tl, dat, out = sys.argv[1:4]
    lines = open(tl).read().splitlines()
    if int(lines[0]) < 3:
        sys.exit("transfer list version %s not supported" % lines[0])
    total = int(lines[1])
    cmds, zero_blocks = [], 0
    for l in lines[4:]:
        op, *rest = l.split(" ")
        if op == "new":
            cmds.append(ranges(rest[0]))
        elif op == "zero":                       # the file starts sparse (all zero); line 2 counts these too
            zero_blocks += sum(e - s for s, e in ranges(rest[0]))
        elif op == "erase":
            continue
        else:
            sys.exit("not a full OTA: command %s" % op)
    end = max(e for c in cmds for _, e in c)
    written = 0
    with open(dat, "rb") as src, open(out, "wb") as dst:
        dst.truncate(end * BS)
        for c in cmds:
            for s, e in c:
                dst.seek(s * BS)
                n = (e - s) * BS
                buf = src.read(n)
                if len(buf) != n:
                    sys.exit("new.dat ended early")
                dst.write(buf)
                written += e - s
        if src.read(1):
            sys.exit("new.dat has bytes left over")
    if written + zero_blocks != total:
        sys.exit("wrote %d blocks, transfer list says %d" % (written, total))
    print("%s: %d blocks written, image %d bytes" % (out, written, end * BS))


if __name__ == "__main__":
    main()
