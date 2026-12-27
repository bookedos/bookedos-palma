#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Maintainer's tool: turn build-palma-super.py's output folder into this kit's payload folder. No device, no network.

    python3 make_payload.py OUTDIR --name "BookedOS 1.1 for the Boox Palma" --build 2026122601 [--to DIR]
    python3 make_payload.py --runtime DIR [--to DIR]

The first form writes super.img.gz, vbmeta_b.img and manifest.json (name, build, sizes, hashes, device "palma1"). Boox's
vendor partition is left out of super.img.gz (zeros): the installer puts it in from the owner's own backup. All after checking OUTDIR's images against its own manifest and against what the installer accepts.
The second copies the EDL tool and its USB packages (site, macos and licenses of a BookedOS kit's payload/runtime),
which the installer needs and which are not kept in this folder. Both may be given at once. --to: default payload/.
"""
import argparse
import gzip
import hashlib
import json
import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import device    # noqa: E402
import writer    # noqa: E402


def make(src: Path, dest: Path, name: str, build: str, profile=device.PROFILE):
    images = json.loads((src / "manifest.json").read_text())["images"]
    if (dest / "manifest.json").exists():
        sys.exit(f"{dest} already holds an image; remove it first")
    dest.mkdir(parents=True, exist_ok=True)
    files = {}
    for part, out in (("super", "super.img.gz"), ("vbmeta_b", "vbmeta_b.img")):
        f, h, n, shipped, vendor = src / Path(images[part]["file"]).name, hashlib.sha256(), 0, hashlib.sha256(), hashlib.sha256()
        with open(f, "rb") as i:
            def read(at, size):
                i.seek(at)
                return i.read(size)
            holes = device.logical(read, "vendor_b") if part == "super" else []
            for at, size in holes:
                for pos in range(at, at + size, 8 << 20):
                    vendor.update(read(pos, min(8 << 20, at + size - pos)))
        with open(f, "rb") as i, open(dest / out, "wb") as raw:
            o = gzip.GzipFile(filename="", fileobj=raw, mode="wb", compresslevel=6, mtime=0) if out.endswith(".gz") else raw
            for block in iter(lambda: i.read(8 << 20), b""):
                h.update(block)
                for at, size in holes:
                    a, z = max(n, at), min(n + len(block), at + size)
                    if a < z:
                        block = block[:a - n] + bytes(z - a) + block[z - n:]
                n += len(block)
                shipped.update(block)
                o.write(block)
            if o is not raw:
                o.close()
        if (n, h.hexdigest()) != (images[part]["size"], images[part]["sha256"]):
            sys.exit(f"{f.name} does not match {src}/manifest.json")
        files[part] = {"file": out, "size": n, "sha256": h.hexdigest()}
        if holes:
            files[part].update(shipped_sha256=shipped.hexdigest(), vendor={"at": holes, "sha256": vendor.hexdigest()})
    text = json.dumps({"device": "palma1", "name": name, "build": build, "files": files}, indent=1)
    (dest / "manifest.json").write_text(text + "\n")
    parts = {p[0]: {"size": p[2] * device.BLOCK} for area in profile["luns"] for p in area["partitions"]}
    try:
        writer.Payload(dest).verify(parts)                       # the installer's own check, on what is now on disk
    except writer.WriteError as e:
        (dest / "manifest.json").unlink()
        sys.exit(f"not a payload the installer takes: {e}")
    print(text)


def main(argv=None):
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("outdir", nargs="?", type=Path)
    a.add_argument("--name")
    a.add_argument("--build")
    a.add_argument("--runtime", type=Path)
    a.add_argument("--to", type=Path, default=HERE / "payload")
    o = a.parse_args(argv)
    if not o.outdir and not o.runtime or o.outdir and not (o.name and o.build):
        a.error("give OUTDIR with --name and --build, or --runtime DIR, or both")
    if o.runtime:
        for d in ("site", "macos", "licenses"):
            shutil.copytree(o.runtime / d, o.to / "runtime" / d, dirs_exist_ok=True, ignore=shutil.ignore_patterns("__pycache__", ".DS_Store"))
        print(f"copied the USB tool to {o.to / 'runtime'}")
    if o.outdir:
        make(o.outdir, o.to, o.name, o.build)


if __name__ == "__main__":
    main()
