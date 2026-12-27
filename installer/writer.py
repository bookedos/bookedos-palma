# SPDX-License-Identifier: AGPL-3.0-only
"""Everything that writes to a Palma: the install and the restore. Adapted from the shared installer's install.py and
the project's restoreplan.py. Both follow the same rules:

- The whole set of ranges is known, checked against the never-write list and recorded before the first write. The
  session refuses any write outside them (Session.program).
- The table at the start of super is cleared first and written last. Until the last write is done the Palma has no
  valid table, so it cannot start half-written, and any later run sees what happened, on any computer.
- Every write is announced in a durable log before it is sent, read back in full and compared.
- A stopped job is carried on by comparing: what is already right is left alone, the rest is written.

What an install writes, and why that is enough to start clean:
  super            the system, whole.
  vbmeta_b         the same with verification off, so the rebuilt system is accepted on an unlocked bootloader.
  metadata         a fresh, empty file system. The key that all of /data is encrypted with lives in it
                   (the vendor fstab: metadata_encryption=...,keydirectory=/metadata/vold/metadata_encryption), so with
                   it gone nothing of the old data can be read again. It is written formatted, not blank: on another
                   Boox model the first stage of the start could not cope with a blank one.
  userdata, start  1 MiB of zeros. The fstab marks /data "formattable"; Android's fs_mgr formats such a partition when
                   it does not mount and its first 4096 bytes are all zeros (partition_wiped). 1 MiB also covers both
                   copies of the old f2fs superblock (blocks 0 and 1), so nothing of the old file system is recognised.
"""
import gzip
import hashlib
import json
import struct
import time
from pathlib import Path

import device
import txlog
from device import HEAD, USER_START

STEP = 16 << 20
TABLE = "super's table"            # the last piece of an install
CLEAR = "clear the start of super"  # the first of both
FRESH_METADATA = Path(__file__).resolve().parent / "metadata-empty.img.gz"


class WriteError(Exception):
    pass


class Payload:
    """The BookedOS image folder: manifest.json, super.img.gz and vbmeta_b.img.

    Boox's own hardware files (the vendor partition) are not ours to hand out, so the image has zeros in their place and
    says where they go and what they must be. They come from the owner's own backup (use_vendor), byte for byte."""

    def __init__(self, folder):
        self.folder = Path(folder)
        try:
            self.m = json.loads((self.folder / "manifest.json").read_text())
            self.name, self.build, files = self.m["name"], self.m["build"], self.m["files"]
            self.super, self.vbmeta = files["super"], files["vbmeta_b"]
            if self.m["device"] != "palma1":
                raise WriteError("the BookedOS image in this folder is for another device")
            self.sizes = {"super": self.super["size"], "vbmeta_b": self.vbmeta["size"]}
            self.vendor, self.shipped = self.super["vendor"], self.super["shipped_sha256"]
            self.holes = [(int(at), int(n)) for at, n in self.vendor["at"]]
            self.id = hashlib.sha256((self.super["sha256"] + self.vbmeta["sha256"]).encode()).hexdigest()
        except (OSError, ValueError, KeyError, TypeError) as e:
            raise WriteError(f"there is no BookedOS image in this folder ({type(e).__name__})")
        self._f, self._pos, self._vendor = None, 0, None

    def verify(self, parts):
        """Every byte against the manifest, and the images against what a Palma can take."""
        txlog.check_bound(self.folder, [self.super["file"], self.vbmeta["file"]])
        for name, size in self.sizes.items():
            if size != parts[name]["size"]:
                raise WriteError(f"the BookedOS image does not fit this device ({name})")
        v = (self.folder / self.vbmeta["file"]).read_bytes()
        h, n = hashlib.sha256(), 0
        with gzip.open(self.folder / self.super["file"], "rb") as f:
            head = f.read(HEAD)
            block = head
            while block:
                h.update(block)
                n += len(block)
                block = f.read(8 << 20)
        if (n, h.hexdigest()) != (self.super["size"], self.shipped) or (len(v), hashlib.sha256(v).hexdigest()) != (
                self.vbmeta["size"], self.vbmeta["sha256"]):
            raise WriteError("the BookedOS image in this folder is damaged; get the folder again")
        if not device.super_table_ok(head) or not device.table_alone(head) or device.vbmeta_flags(v) != 2:
            raise WriteError("the BookedOS image in this folder is not a complete one")

    def use_vendor(self, read, whose):
        """Take Boox's hardware files from a super that has them, the Palma's or its backup's: read(offset, length) inside
        it. Refused unless they are exactly the ones this image was made for."""
        there, h = device.logical(read, "vendor_b"), hashlib.sha256()
        for at, size in there:
            for pos in range(0, size, STEP):
                h.update(read(at + pos, min(STEP, size - pos)))
        if h.hexdigest() != self.vendor["sha256"] or sum(n for _, n in there) != sum(n for _, n in self.holes):
            raise WriteError(f"Boox's own software in {whose} is not the version this BookedOS image was made for (Boox 4.2). Nothing was written")

        def vendor(off, n):
            out = b""
            for at, size in there:
                if off < size and n:
                    out += read(at + off, min(n, size - off))
                    n, off = n - min(n, size - off), size
                off -= size
            return out
        self._vendor = vendor

    def check_whole(self):
        """The image with Boox's files in it, once through, before the first write."""
        h = hashlib.sha256()
        for pos in range(0, self.super["size"], STEP):
            h.update(self.read_super(pos, min(STEP, self.super["size"] - pos)))
        if h.hexdigest() != self.super["sha256"]:
            raise WriteError("the BookedOS image does not come together with the files from the backup; nothing was written")

    def read_super(self, off, n) -> bytes:
        """The image as it goes onto the Palma."""
        data, first = self._read(off, n), 0
        for at, size in self.holes:
            a, z = max(off, at), min(off + n, at + size)
            if a < z:
                if self._vendor is None:
                    raise WriteError("Boox's own files were not taken from the backup yet")
                data = data[:a - off] + self._vendor(first + a - at, z - a) + data[z - off:]
            first += size
        return data

    def _read(self, off, n) -> bytes:
        if self._f is None or off < self._pos:
            self.close()
            self._f = gzip.open(self.folder / self.super["file"], "rb")
        self._f.seek(off)
        data = self._f.read(n)
        self._pos = off + len(data)
        if len(data) != n:
            raise WriteError("the BookedOS image ended early")
        return data

    def close(self):
        if self._f:
            self._f.close()
        self._f, self._pos = None, 0


# ------------------------------------------------------------------ the log of a job
class Job:
    """One install or restore on one unit, in a file of its own under `folder`."""

    def __init__(self, folder, kind, unit, **about):
        txlog.make_dir(folder)
        self.path = Path(folder) / f"{time.time_ns():020d}-{kind}.jsonl"
        self.log = txlog.Log(self.path)
        self.log.add(phase="begin", kind=kind, unit=unit, **about)
        self.op, self.table_sent, self.keep_data = 0, False, False

    @classmethod
    def carry_on(cls, path):
        self = cls.__new__(cls)
        self.path, self.log = Path(path), txlog.Log(path)
        recs = txlog.Log.load(path)
        self.op = max((r.get("op", 0) for r in recs), default=0)
        self.table_sent = any(r.get("what") == TABLE for r in recs)      # then all the rest was written and read back
        self.keep_data = any(r.get("phase") == "keep data" for r in recs)
        self.log.add(phase="carry on")
        return self

    def close(self):
        self.log.close()


def unfinished(folder, unit=None):
    """The newest job on this unit (or on any) that announced a write and did not complete: {"path", "kind", ...} or None."""
    for f in sorted(Path(folder).glob("*.jsonl"), reverse=True):
        recs = txlog.Log.load(f)
        if recs and unit in (None, recs[0].get("unit")) and any(r.get("phase") == "intent" for r in recs):
            if recs[-1].get("phase") == "complete":
                return None
            wrote = [r for r in recs if r.get("phase") == "intent"]              # sent: the table was cleared, and then written again
            head = {(r["lun"], r["offset"]) for r in wrote if r["what"] == CLEAR}
            return dict(recs[0], path=f, failed=any(r.get("phase") == "failed" for r in recs), sent=any((r["lun"], r["offset"]) in head and r["what"] != CLEAR for r in wrote))
    return None


def settle(left, by):
    """Close the record of a job that has nothing left to do."""
    old = Job.carry_on(left["path"])
    old.log.add(phase="complete", by=by)
    old.close()


def begun(left) -> set:
    """What a stopped restore had begun to put back, by name: it may be half written, so it can no longer be left as it is."""
    if not left or left["kind"] != "restore":
        return set()
    return {r["what"] for r in txlog.Log.load(left["path"]) if r.get("phase") == "intent"} | set(left.get("begun", []))


# ------------------------------------------------------------------ writing
def forbid(ranges, classes, may=()):
    """A last look at a write set: no range may touch an excluded one, nor a protected one that was not named."""
    for lun, off, n in ranges:
        for l, o, k, cls, name in classes:
            if l == lun and o < off + n and off < o + k and (cls == "excluded" or cls == "protected" and name not in may):
                raise WriteError(f"{name} must not be written")


class Writer:
    """Writes one ordered set of pieces [(what, lun, offset, length, bytes())], the last of them super's table."""

    def __init__(self, s, job, state):
        self.s, self.job, p = s, job, state["parts"]["super"]
        self.head = (p["lun"], p["offset"], HEAD)
        self.marked = False

    def put(self, what, lun, off, data):
        want = hashlib.sha256(data).hexdigest()
        self.job.op += 1
        self.job.log.add(op=self.job.op, phase="intent", what=what, lun=lun, offset=off, length=len(data), sha256=want)
        self.s.program(lun, off, data)
        if self.s.read(lun, off, len(data)) != data:
            self.job.log.add(phase="failed", what=what)          # until the job is finished, nothing offers a restart
            raise WriteError(f"{what} did not read back as it was written")
        self.job.log.add(op=self.job.op, phase="verified")

    def run(self, pieces, compare_first, progress):
        for k, (what, lun, off, n, data) in enumerate(pieces):
            data = data()
            last = (lun, off, n) == self.head
            if not (compare_first and not (last and self.marked) and same(self.s, lun, off, data)):
                if not self.marked:
                    self.put(CLEAR, *self.head[:2], bytes(HEAD))
                    self.marked = True
                self.put(what, lun, off, data)
            progress(k + 1, len(pieces), what)
        if not last:
            raise WriteError("super's table must be the last piece")


def same(s, lun, off, data: bytes) -> bool:
    said = s.digest(lun, off, len(data))
    return hashlib.sha256(data).hexdigest() == said if said else s.read(lun, off, len(data)) == data


# ------------------------------------------------------------------ the install
def install_ranges(parts) -> dict:
    """The write set of an install: {name: (lun, offset, length)}, and nothing else, ever."""
    out = {n: (parts[n]["lun"], parts[n]["offset"], parts[n]["size"]) for n in ("super", "vbmeta_b", "metadata")}
    out["userdata"] = (parts["userdata"]["lun"], parts["userdata"]["offset"], USER_START)
    return out


def install_pieces(payload, parts):
    r = install_ranges(parts)
    meta = gzip.decompress(FRESH_METADATA.read_bytes())
    if len(meta) != r["metadata"][2]:
        raise WriteError("the fresh metadata image does not fit")
    lun, base, size = r["super"]
    head = payload.read_super(0, HEAD)
    out = [("system", lun, base + pos, min(STEP, size - pos), lambda pos=pos: payload.read_super(pos, min(STEP, size - pos)))
           for pos in range(HEAD, size, STEP)]
    out.append(("vbmeta_b", *r["vbmeta_b"], (payload.folder / payload.vbmeta["file"]).read_bytes))
    out.append(("metadata", *r["metadata"], lambda: meta))
    out.append(("start of userdata", *r["userdata"], lambda: bytes(USER_START)))
    out.append((TABLE, lun, base, HEAD, lambda: head))
    return out


def ours(s, parts, payload) -> bool:
    """Whether the table on the Palma is this image's. Its front copies decide: a last write that was cut off after them
    leaves a system that may start."""
    head = payload.read_super(0, HEAD)
    most, slots = struct.unpack("<II", head[4096 + 40:4096 + 48])
    n = min(HEAD, (12288 + most * slots + device.BLOCK - 1) // device.BLOCK * device.BLOCK)
    return same(s, parts["super"]["lun"], parts["super"]["offset"], head[:n])


def install(s, state, payload, job, fresh, progress=lambda *_: None):
    """Write BookedOS, or finish a stopped install (fresh=False), then check all of it once more."""
    ranges = list(install_ranges(state["parts"]).values())
    forbid(ranges, device.classify(state["parts"], state["sizes"], state["profile"]))
    pieces = install_pieces(payload, state["parts"])
    if job.keep_data or job.table_sent and ours(s, state["parts"], payload):
        # everything was on it, only the last check was missed, and it may have been started since: then the new system
        # has set up metadata and userdata as its own, and clearing them again would lose what was done on it
        pieces = [p for p in pieces if p[0] not in ("metadata", "start of userdata")]
        job.log.add(phase="keep data")                                       # also when this try is cut off after clearing the table
    job.log.add(phase="set", ranges=[p[:4] for p in pieces])                 # the whole set, before the first write
    s.allowed = ranges
    try:
        Writer(s, job, state).run(pieces, compare_first=not fresh, progress=progress)
    finally:
        s.allowed = []
    for k, (what, lun, off, n, data) in enumerate(pieces):
        if not same(s, lun, off, data()):
            job.log.add(phase="failed", what=what)
            raise WriteError(f"the last check found {what} changed")
        progress(k + 1, len(pieces), "last check")
    if device.check(s, state["profile"], known=True)["layout"] != state["layout"]:
        raise WriteError("the partition tables changed")
    job.log.add(phase="complete")


# ------------------------------------------------------------------ the restore
def compare(s, backup, classes, keep=(), progress=lambda *_: None, flags=None):
    """Every byte of the device against the backup, reads only: [(name, class, lun, offset, length)] that differ.
    keep: protected partitions left as they are, so neither compared nor written.
    flags: a set that gets the areas whose partition table differs only in its start-up flags. Those are left as they
    are and are no difference: a failed start changes them, and a restore must not be refused for that."""
    todo = []
    for lun, off, n, cls, name in classes:
        if name in keep and cls == "protected":
            continue
        cut = [HEAD] if name == "super" else []              # super's table is a piece of its own: written last
        pos = 0
        while pos < n:
            k = min(cut.pop() if cut else STEP, n - pos)
            todo.append((name, cls, lun, off + pos, k))
            pos += k
    out = []
    for k, (name, cls, lun, off, n) in enumerate(todo):
        was = backup.read(lun, off, n)
        if not same(s, lun, off, was):
            now = s.read(lun, off, n) if name == "<layout>" else None
            if now is not None and device.without_flags(s.read, lun, off, now) == device.without_flags(s.read, lun, off, was):
                if flags is not None:
                    flags.add(lun)
            else:
                out.append((name, cls, lun, off, n))
        progress(k + 1, len(todo), "comparing")
    return out


def stop_if_excluded(diff):
    names = sorted({d[0] for d in diff if d[1] == "excluded"})
    if names:
        words = ["the partition tables or the space between partitions" if n == "<layout>" else n for n in names]
        raise WriteError("parts of this Palma that are never written differ from the backup: " + ", ".join(words))


def restore(s, state, backup, job, diff, keep=(), approved=(), progress=lambda *_: None):
    """Write what differs, protected partitions only when named in `approved`, then compare everything again."""
    stop_if_excluded(diff)
    bad = sorted({d[0] for d in diff if d[1] == "protected" and d[0] not in approved})
    if bad:
        raise WriteError("not confirmed: " + ", ".join(bad))
    classes = device.classify(state["parts"], state["sizes"], state["profile"])
    if diff:
        w = Writer(s, job, state)
        body = [d for d in diff if d[2:] != w.head]
        todo = sorted(body, key=lambda d: d[1] != "protected") + [("super", "ordinary", *w.head)]
        ranges = [d[2:] for d in todo]
        forbid(ranges, classes, approved)
        job.log.add(phase="set", ranges=[[name, lun, off, n] for name, _, lun, off, n in todo])      # before the first write
        s.allowed = ranges
        try:
            w.run([(name, lun, off, n, lambda lun=lun, off=off, n=n: backup.read(lun, off, n)) for name, _, lun, off, n in todo],
                  compare_first=False, progress=progress)
        finally:
            s.allowed = []
    left = compare(s, backup, classes, keep, progress) if diff else []
    if left:
        job.log.add(phase="failed", what="last check")
        raise WriteError("the last check found differences: " + ", ".join(sorted({d[0] for d in left})))
    job.log.add(phase="complete")


# ------------------------------------------------------------------ the lock mark
def unlocked(block: bytes) -> bytes:
    return block[:13] + b"\1\1" + block[15:]


def unlock(s, state, was=None):
    """Set the two lock bytes in devinfo, where this bootloader keeps them: 0 is locked, 1 is unlocked. One block, read
    back. Nothing else is changed; the caller has asked, and has a backup that holds the block as it was: `was`, given when
    an earlier try was cut off and the block on the Palma may be damaged."""
    p = state["parts"]["devinfo"]
    old = was or s.read(p["lun"], p["offset"], device.BLOCK)
    if old[:13] != b"ANDROID-BOOT!" or old[13] or old[14] > 1:
        raise WriteError("the lock mark is not in a form this installer knows; nothing was written")
    new = unlocked(old)
    s.allowed = [(p["lun"], p["offset"], device.BLOCK)]
    try:
        s.program(p["lun"], p["offset"], new)
    finally:
        s.allowed = []
    if s.read(p["lun"], p["offset"], device.BLOCK) != new:
        raise WriteError("the lock mark did not read back as it was written. Do not restart the Palma: choose this again, or Restore a backup")
