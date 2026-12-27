# SPDX-License-Identifier: AGPL-3.0-only
"""A pretend Boox Palma: six storage areas with the real partition names, order and slot flags (palma1-profile.json),
smaller partitions, and a connection that can be made to misbehave. Used by --dry-run and by the tests; the installer's
own code runs against it from the first read to the restart. Nothing here can reach a real device."""
import copy
import gzip
import hashlib
import json
import random
import struct
import zlib

import session as sessmod
from device import BLOCK, HEAD, PROFILE

MIB = 1 << 20
ZERO = bytes(MIB)
CAPS = {"super": 10240, "metadata": 4096, "userdata": 5120, "misc": 256, "boot_a": 64, "boot_b": 64}      # blocks


class Disk:
    """Sparse storage: 1 MiB pieces, the all-zero ones not kept."""

    def __init__(self, size):
        self.size, self.b = size, {}

    def read(self, off, n):
        assert 0 <= off and off + n <= self.size, "read outside the storage"
        first, last = off // MIB, (off + n - 1) // MIB
        if not any(i in self.b for i in range(first, last + 1)):
            return bytes(n)
        out = b"".join(self.b.get(i, ZERO) for i in range(first, last + 1))
        return out[off - first * MIB:off - first * MIB + n]

    def write(self, off, data):
        assert 0 <= off and off + len(data) <= self.size, "write outside the storage"
        pos = 0
        while pos < len(data):
            i, w = divmod(off + pos, MIB)
            k = min(MIB - w, len(data) - pos)
            cur = bytearray(self.b.get(i, ZERO))
            cur[w:w + k] = data[pos:pos + k]
            if cur != ZERO:
                self.b[i] = bytes(cur)
            else:
                self.b.pop(i, None)
            pos += k


def small_profile(caps=CAPS, most=32, tail=64):
    """The real profile with every partition and every gap cut down; names, order, flags and gaps' existence stay."""
    p = copy.deepcopy(PROFILE)
    for area in p["luns"]:
        pos, old, out = 0, 0, []
        for name, first, count, attrs in area["partitions"]:
            pos += min(first - old, tail)
            old = first + count
            n = min(count, caps.get(name, most))
            out.append([name, pos, n, attrs])
            pos += n
        area["partitions"], area["blocks"] = out, pos + min(area["blocks"] - old, tail)
    return p


def write_gpt(disk, area, flags=lambda name, attrs: attrs):
    """Both copies, shaped as on the real Palma: 4096-byte blocks, entries at 2 and at the end minus 5."""
    total, n = disk.size // BLOCK, area["entries"]
    array = b"".join(bytes([7]) * 16 + hashlib.md5(name.encode()).digest() + struct.pack("<QQQ", first, first + count - 1, flags(name, int(attrs, 16)))
                     + name.encode("utf-16-le").ljust(72, b"\0") for name, first, count, attrs in area["partitions"]).ljust(n * 128, b"\0")

    def header(my, alt, ent):
        h = bytearray(struct.pack("<8sIIIIQQQQ16sQIII", b"EFI PART", 0x10000, 92, 0, 0, my, alt, 6, total - 6, bytes([9]) * 16, ent, n, 128, zlib.crc32(array)))
        struct.pack_into("<I", h, 16, zlib.crc32(h))
        return bytes(h).ljust(BLOCK, b"\0")
    for at, data in ((BLOCK, header(1, total - 1, 2)), (2 * BLOCK, array), ((total - 5) * BLOCK, array), ((total - 1) * BLOCK, header(total - 1, 1, total - 5))):
        disk.write(at, data)


VENDOR = random.Random(77).randbytes(65536) + bytes(MIB) + random.Random(78).randbytes(12288)     # Boox's files: the same on every Palma
STOCK_VENDOR = [(8 * MIB, MIB), (11 * MIB, len(VENDOR) - MIB)]                                     # in two pieces, as super may keep them
NEW_VENDOR = [(6 * MIB + 8192, len(VENDOR))]


def with_vendor(img: bytes, places) -> bytes:
    img, pos = bytearray(img), 0
    for at, n in places:
        img[at:at + n] = VENDOR[pos:pos + n]
        pos += n
    return bytes(img)


def super_head(seed: bytes, vendor=tuple(NEW_VENDOR), system=HEAD) -> bytes:
    """A whole super table (geometry and three slots, both copies) in the shape liblp writes, with two partitions in it."""
    def seal(b, at):
        return b[:at] + hashlib.sha256(b).digest() + b[at + 32:]
    geo = seal(struct.pack("<II32sIII", 0x616C4467, 52, bytes(32), 65536, 3, BLOCK), 8).ljust(BLOCK, b"\0")
    table = (struct.pack("<36sIIII", b"system_b", 1, 0, 1, 0) + struct.pack("<36sIIII", b"vendor_b", 1, 1, len(vendor), 0)
             + b"".join(struct.pack("<QIQI", n // 512, 0, at // 512, 0) for at, n in [(system, MIB), *vendor]) + hashlib.sha256(seed).digest())
    head = (struct.pack("<IHHI32sI32s", 0x414C5030, 10, 0, 128, bytes(32), len(table), hashlib.sha256(table).digest())
            + struct.pack("<IIIIII", 0, 2, 52, 104, 1 + len(vendor), 24)).ljust(128, b"\0")
    slot = (seal(head, 12) + table).ljust(65536, b"\0")
    return (bytes(BLOCK) + geo * 2 + slot * 6).ljust(HEAD, b"\0")


def vbmeta(flags, mark=b""):
    return (b"AVB0" + bytes(116) + struct.pack(">I", flags) + bytes(132) + mark).ljust(65536, b"\0")


class Palma:
    """The device itself: its storage, and every write it ever took."""

    def __init__(self, profile=None, serial="0badcafe", seed=1, slot="b", unlocked=1, mark=None, extra=0, fill=True, storage=()):
        self.profile = profile or small_profile()
        self.chip, self.writes, self.restarts, self.checksum = serial, [], 0, "right"
        rnd = random.Random(seed)
        mark = (self.profile["model_mark"] if mark is None else mark).encode() + b"11/2026-01-01/1:user/release-keys"
        self.disks, self.where = [], {}
        for lun, area in enumerate(self.profile["luns"]):
            more = extra if lun == 0 else 0
            area = dict(area, partitions=[[n, f, c + (more if n == "userdata" else 0), a] for n, f, c, a in area["partitions"]])
            d = Disk((area["blocks"] + more) * BLOCK)
            self.disks.append(d)
            write_gpt(d, area, lambda name, attrs: self._flags(name, attrs, slot))
            for name, first, count, _ in area["partitions"]:
                self.where[name] = (lun, first * BLOCK, count * BLOCK)
                if fill:
                    d.write(first * BLOCK, rnd.randbytes(min(count * BLOCK, 24576)))
        at = self.where
        size = at["super"][2]
        self.set("super", with_vendor(super_head(b"stock", STOCK_VENDOR, MIB).ljust(MIB, b"\0") + b"".join(
            rnd.randbytes(65536) + bytes(MIB - 65536) for _ in range(min(size, 64 * MIB) // MIB - 1)), STOCK_VENDOR))
        self.set("vbmeta_b", vbmeta(0, mark))
        rec = vbmeta(0, mark)[:4096]
        self.set("recovery_b", rec, 8192)
        self.set("recovery_b", (b"AVBf" + struct.pack(">II", 1, 0) + struct.pack(">QQQ", 8192, 8192, len(rec))).ljust(64, b"\0"), at["recovery_b"][2] - 64)
        self.set("misc", bytes(MIB))
        self.set("misc", struct.pack("<BIBB", 2, 0x56740AB0, 0, 1), 0x8000)
        self.set("devinfo", (b"ANDROID-BOOT!" + bytes([unlocked, 1])).ljust(BLOCK, b"\0"))
        self.set("metadata", rnd.randbytes(65536), 65536)
        for k in range(0, min(at["userdata"][2], 64 * MIB), 5 * MIB):              # somebody's books
            self.set("userdata", rnd.randbytes(65536), k)
        self.storage = {"total_blocks": self.disks[0].size // BLOCK, "block_size": BLOCK, "page_size": BLOCK, "num_physical": len(self.disks),
                        "manufacturer_id": 429, "serial_num": 1000 + seed, "mem_type": "UFS", "prod_name": "PRETEND", **dict(storage)}

    def clone(self):
        p = copy.copy(self)
        p.writes, p.storage, p.disks = [], dict(self.storage), [Disk(d.size) for d in self.disks]
        for d, old in zip(p.disks, self.disks):
            d.b = dict(old.b)
        return p

    @staticmethod
    def _flags(name, attrs, slot):
        if name[-2:] not in ("_a", "_b"):
            return attrs
        return attrs & ~(1 << 50) | (1 << 50 if name[-1] == slot else 0)

    def set(self, name, data, at=0):
        lun, off, size = self.where[name]
        assert at + len(data) <= size
        self.disks[lun].write(off + at, data)

    def get(self, name, n=None):
        lun, off, size = self.where[name]
        return self.disks[lun].read(off, n or size)

    def snapshot(self):
        return [dict(d.b) for d in self.disks]


class PretendSession(sessmod.Session):
    """The installer's own session with only the wire replaced. Faults, each counted from 1 within this connection:
    lose_write: (k, "before" | "half" | "after"): the line drops at write k, before it, inside it, or after it landed
    bad_write / dropped_write: write k is stored wrong, or not at all, and reported as done
    reads: {k: "refuse" | "short" | "lose"}
    The Palma's own checksum (Palma.checksum): "right", "none", "wrong", "area 0" (whatever area is asked), "silent"."""

    def __init__(self, palma, log=lambda *_: None, lose_write=None, bad_write=None, dropped_write=None, reads=None):
        self.p, self.log, self.loader_sha = palma, log, palma.profile["loader_sha256"]
        self.lose_write, self.bad_write, self.dropped_write, self.read_faults = lose_write, bad_write, dropped_write, reads or {}
        self.nw = self.nr = 0
        self.api, self.fh, self.lost, self.allowed, self.digest_ok, self.digest_mark = None, object(), False, [], {}, None
        self.identify(palma.chip)

    def _storage_info(self):
        return dict(self.p.storage)

    def _settle(self):
        pass

    def _read_raw(self, lun, start, n):
        self.nr += 1
        fault = self.read_faults.get(self.nr)
        if fault == "refuse":
            return sessmod.REFUSED
        if fault == "lose":
            return None
        data = self.p.disks[lun].read(start * BLOCK, n * BLOCK)
        return data[:-BLOCK] if fault == "short" else data

    def _digest_raw(self, lun, start, n):
        how = self.p.checksum
        if how in ("none", "silent"):
            return sessmod.REFUSED if how == "none" else None
        data = self.p.disks[0 if how == "area 0" else lun].read(start * BLOCK, n * BLOCK)
        return hashlib.sha256(data + (b"x" if how == "wrong" else b"")).hexdigest()

    def _program_raw(self, lun, start, data):
        self.nw += 1
        k, how = self.lose_write or (0, "")
        lost = self.nw == k
        if lost and how == "before":
            return False
        if lost and how == "half":
            data = data[:len(data) // BLOCK // 2 * BLOCK]
        self.p.writes.append((lun, start * BLOCK, len(data)))
        if self.nw == self.bad_write:
            data = data[:-1] + bytes([data[-1] ^ 1])
        if self.nw != self.dropped_write:
            self.p.disks[lun].write(start * BLOCK, bytes(data))
        return not lost

    def reset(self):
        if not self.lost:
            self.p.restarts += 1
        self.close()
        return True


def pretend_payload(folder, profile, seed=5):
    """A BookedOS image folder for the pretend Palma. Returns the images as they end up on it."""
    folder.mkdir(parents=True, exist_ok=True)
    rnd = random.Random(seed)
    size = next(c for a in profile["luns"] for n, _, c, _ in a["partitions"] if n == "super") * BLOCK
    img = with_vendor(super_head(b"bookedos", NEW_VENDOR) + rnd.randbytes(65536).ljust(MIB - HEAD, b"\0") + b"".join(rnd.randbytes(65536) + bytes(MIB - 65536) for _ in range(size // MIB - 1)), NEW_VENDOR)
    (at, n), = NEW_VENDOR
    shipped = img[:at] + bytes(n) + img[at + n:]
    vb = vbmeta(2)
    (folder / "super.img.gz").write_bytes(gzip.compress(shipped, 1, mtime=0))
    (folder / "vbmeta_b.img").write_bytes(vb)
    (folder / "manifest.json").write_text(json.dumps({"device": "palma1", "name": "BookedOS (pretend)", "build": "0", "files": {
        "super": {"file": "super.img.gz", "size": len(img), "sha256": hashlib.sha256(img).hexdigest(),
                  "shipped_sha256": hashlib.sha256(shipped).hexdigest(), "vendor": {"at": NEW_VENDOR, "sha256": hashlib.sha256(VENDOR).hexdigest()}},
        "vbmeta_b": {"file": "vbmeta_b.img", "size": len(vb), "sha256": hashlib.sha256(vb).hexdigest()}}}))
    return img, vb
