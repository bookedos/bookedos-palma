# SPDX-License-Identifier: AGPL-3.0-only
"""The whole-device backup: every byte of every storage area, compressed, resumable, checked, and read back as if it
were the device. Adapted from the shared installer's takecapture.py and capture.py (one area).

A backup is a folder: areaN.PPP.img.gz (1 GiB of one area each) and manifest.json. Every piece is proved by the Palma's
own checksum, or, where that is not to be relied on, by a second read that must agree. It carries a marker file until
every file was reopened from the disk and matched. A backup that stopped carries on only when the Palma was not used in
between (device.check's witness), so it is always one moment in time.
"""
import functools
import gzip
import hashlib
import json
import os
import queue
import threading
import time
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import txlog

KIND = "palma-whole-device"
CHUNK = 1 << 30            # one file
PIECE = 16 << 20           # what one read or checksum covers
SAMPLES = 960              # pieces compressed to guess a backup's size
MARKER = "INCOMPLETE-do-not-restore.txt"


class BackupError(Exception):
    pass


def part_name(lun, i):
    return "area%d.%03d.img.gz" % (lun, i)


@functools.lru_cache(maxsize=4)
def _blank(n) -> dict:
    """What an empty piece of n bytes can be (all zeros or all ones), by its SHA-256."""
    return {hashlib.sha256(b).hexdigest(): b for b in (bytes(n), b"\xff" * n)}


def _read_part(s, lun, start, length, path):
    """Read one part, prove every piece of it and save it compressed, the computer's work beside the reading. The first
    empty piece is read all the same. Returns (the part's SHA-256, how it was proved)."""
    again, proved, blanks = [], 0, 0
    h, q, failed = hashlib.sha256(), queue.Queue(maxsize=2), []

    def save():
        try:
            with open(path, "wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", compresslevel=1, mtime=0) as gz:
                while (data := q.get()) is not None:
                    h.update(data)
                    gz.write(data)
        except BaseException as e:  # noqa: BLE001 raised again on the reading side
            failed.append(e)
            while q.get() is not None:      # the reading side must never wait on a full queue
                pass

    t = threading.Thread(target=save, daemon=True)
    t.start()
    try:
        for pos in range(0, length, PIECE):
            if failed:
                break
            n = min(PIECE, length - pos)
            said = s.digest(lun, start + pos, n)
            data = _blank(n).get(said) if said else None
            blanks += data is not None
            if data is None or blanks == 1:
                data = s.read(lun, start + pos, n)
                sha = hashlib.sha256(data).hexdigest()
                if sha != said:
                    again.append((pos, n, sha))
            proved += 1
            q.put(data)
        for pos, n, sha in again:
            if failed:
                break
            if hashlib.sha256(s.read(lun, start + pos, n)).hexdigest() != sha:
                raise BackupError("two reads of the same place differ; try another cable or USB port")
    finally:
        q.put(None)
        t.join()
    if failed:
        raise failed[0]
    return h.hexdigest(), "read twice" if len(again) == proved else "checksum" if not again else "checksum, some read twice"


def _sha(path, opener=open):
    h = hashlib.sha256()
    with opener(path, "rb") as f:
        for block in iter(lambda: f.read(8 << 20), b""):
            h.update(block)
    return h.hexdigest()


def estimate(s, sizes, size=256 << 10) -> int:
    """About how many bytes a backup takes on this computer: pieces from all over the storage, compressed as the backup
    compresses them."""
    total = sum(sizes.values())
    raw = packed = 0
    for lun, disk in sizes.items():
        count = max(4, SAMPLES * disk // total)
        step = max(disk // count // 4096 * 4096, 4096)
        for off in range(0, disk, step):
            data = s.read(lun, off, min(size, step, disk - off))
            raw, packed = raw + len(data), packed + len(zlib.compress(data, 1))
    return packed * total // raw


def _save_manifest(dest, m):
    txlog.publish(dest / "manifest.json", json.dumps(m, indent=1, sort_keys=True).encode())


def take(s, dest, state, tool, free=None, progress=lambda *_: None) -> dict:
    """Make the backup in dest, or carry on with the unfinished one there. state: device.check()'s answer. Raises on any
    failure; the folder then keeps its marker and is never offered as a backup."""
    dest = Path(dest)
    txlog.make_dir(dest)
    txlog.require_qualified(dest, "the backup folder")
    m = load(dest) if (dest / "manifest.json").exists() else None
    if m is None:
        txlog.publish(dest / MARKER, b"This backup did not finish. Do not restore from it.\n")
        m = {"kind": KIND, "device": "palma1", "tool": tool, "unit": s.unit, "witness": state["witness"], "chunk": CHUNK,
             "system": state["system"], "loader_sha256": s.loader_sha, "sizes": {str(k): v for k, v in state["sizes"].items()},
             "started": time.strftime("%Y-%m-%d %H:%M"), "parts": {}}
        _save_manifest(dest, m)
    elif not resumable(dest, m, s.unit, state):
        raise BackupError("this unfinished backup is from another device, or the Palma was used since")
    todo = [(lun, i, off, min(m["chunk"], size - off)) for lun, size in sorted(state["sizes"].items())
            for i, off in enumerate(range(0, size, m["chunk"]))]
    done = {n for n, p in m["parts"].items() if (dest / n).is_file() and _sha(dest / n) == p["gz_sha256"]}
    left = [t for t in todo if part_name(t[0], t[1]) not in done]
    if free is not None and left:
        share = sum(t[3] for t in left) / sum(state["sizes"].values())
        need = int(estimate(s, state["sizes"]) * share * 1.1) + (1 << 30)
        if free < need:
            raise BackupError(f"this backup needs about {need >> 30 or 1} GB on this computer; {free >> 30} GB are free")
    t0, moved = time.time(), 0

    def finish(lun, i, off, n, raw_sha, how):
        f = dest / part_name(lun, i)
        if _sha(f, gzip.open) != raw_sha:
            raise BackupError(f"{f.name} does not hold what was read")
        txlog.flush_existing(f)
        return f.name, {"lun": lun, "offset": off, "size": n, "sha256": raw_sha, "gz_size": f.stat().st_size,
                        "gz_sha256": _sha(f), "proved": how}

    with ThreadPoolExecutor(1) as pool:                      # one part is checked while the next is read
        checking = []

        def settle(keep):
            while len(checking) > keep:
                name, rec = checking.pop(0).result()
                m["parts"][name] = rec
                _save_manifest(dest, m)
        try:
            for k, (lun, i, off, n) in enumerate(left):
                checking.append(pool.submit(finish, lun, i, off, n, *_read_part(s, lun, off, n, dest / part_name(lun, i))))
                settle(1)
                moved += n
                rest = sum(t[3] for t in left) - moved
                progress(len(done) + k + 1, len(todo), int((time.time() - t0) / moved * rest / 60) + 1 if rest else 0)
        finally:
            settle(0)                                        # also when the cable went: what is whole stays
    m["finished"] = time.strftime("%Y-%m-%d %H:%M")
    _save_manifest(dest, m)
    verify(dest, finished=False)                             # the marker goes only once the files on disk were checked
    txlog.remove(dest / MARKER)
    return m


def load(folder) -> dict:
    try:
        m = json.loads((Path(folder) / "manifest.json").read_text())
        if m["kind"] == KIND and m["device"] == "palma1" and m["unit"] and m["parts"] is not None:
            return m
    except (OSError, ValueError, KeyError, TypeError):
        pass
    raise BackupError("not a backup of a Boox Palma")


def resumable(folder, m, unit, state) -> bool:
    return ((Path(folder) / MARKER).exists() and m["unit"] == unit and m["witness"] == state["witness"]
            and m["sizes"] == {str(k): v for k, v in state["sizes"].items()})


def verify(folder, finished=True, progress=lambda *_: None) -> dict:
    """A fresh look from the disk: every part present once, in its place, a regular file, and holding what was read."""
    folder = Path(folder)
    m = load(folder)
    if finished and (folder / MARKER).exists() or "finished" not in m:
        raise BackupError("this backup did not finish")
    txlog.check_bound(folder, ["manifest.json", *m["parts"]])
    want = {part_name(int(lun), i): (int(lun), off, min(m["chunk"], size - off))
            for lun, size in m["sizes"].items() for i, off in enumerate(range(0, size, m["chunk"]))}
    if {n: (p["lun"], p["offset"], p["size"]) for n, p in m["parts"].items()} != want:
        raise BackupError("this backup is missing parts")

    def intact(item):
        name, p = item
        return name, _sha(folder / name) == p["gz_sha256"] and _sha(folder / name, gzip.open) == p["sha256"]
    with ThreadPoolExecutor(min(4, os.cpu_count() or 1)) as pool:
        for k, (name, good) in enumerate(pool.map(intact, m["parts"].items())):
            progress(k + 1, len(want), 0)
            if not good:
                pool.shutdown(wait=False, cancel_futures=True)
                raise BackupError(f"{name} in this backup is damaged")
    return m


def find(root, unit=None, finished=True) -> list:
    """[(folder, manifest)], newest first."""
    out = []
    for f in sorted(Path(root).glob("*/manifest.json")):
        try:
            m = load(f.parent)
        except BackupError:
            continue
        if (unit is None or m["unit"] == unit) and ((f.parent / MARKER).exists() or "finished" not in m) != finished:
            out.append((f.parent, m))
    return sorted(out, key=lambda x: x[1]["started"], reverse=True)


class Reader:
    """A finished backup read as if it were the device: read(lun, offset, length). Each part is read forward."""

    def __init__(self, folder):
        self.folder, self.m = Path(folder), load(folder)
        self._open = {}

    def read(self, lun, off, n) -> bytes:
        out = bytearray()
        while n:
            i, w = divmod(off, self.m["chunk"])
            name = part_name(lun, i)
            if name not in self.m["parts"]:
                raise BackupError("read outside the backup")
            f, pos = self._open.get(name, (None, 0))
            if f is None or pos > w:
                self.close()                                 # one part open at a time is enough: jobs read forward
                f = gzip.open(self.folder / name, "rb")
            f.seek(w)
            data = f.read(min(n, self.m["chunk"] - w))
            if not data:
                raise BackupError(f"{name} ended early")
            self._open[name] = (f, w + len(data))
            out += data
            off, n = off + len(data), n - len(data)
        return bytes(out)

    def close(self):
        for f, _ in self._open.values():
            f.close()
        self._open.clear()
