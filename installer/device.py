# SPDX-License-Identifier: AGPL-3.0-only
"""What a Boox Palma looks like from EDL mode, and the check before any write. Adapted from the shared installer's
gptcheck.py and devstate.py (one area, 512-byte sectors) and the project's restoreplan.py.

Everything here reads; nothing writes. `s` is any reader with read(lun, offset, length), .storage and .unit: the live
session or the pretend one. All offsets are bytes inside one storage area (LUN).
"""
import hashlib
import json
import struct
import zlib
from pathlib import Path

BLOCK = 4096
HEAD = 1 << 19                     # the start of super: its table (geometry and both copies) and nothing else. BookedOS's
                                   # system begins right here, Boox's own at 1 MiB, so writing this last says all the rest is there
USER_START = 1 << 20               # how much of userdata's start an install clears (see writer.py)
SIZE_SLACK = 1 << 30               # how far one Palma's user-data size may differ from another's
ACTIVE = 1 << 50                   # Qualcomm's slot flags in the GPT attributes
SUCCESSFUL, UNBOOTABLE = 1 << 54, 1 << 55
VAB_OFFSET, VAB_MAGIC = 0x8000, 0x56740AB0
PROFILE = json.loads((Path(__file__).resolve().parent / "palma1-profile.json").read_text())


class Refused(Exception):
    """This device, or the state it is in, is not one this installer works on. Nothing was written."""


def base_name(n):
    return n[:-2] if n.endswith(("_a", "_b")) else n


def model_ok(hwid, pkhash, profile=PROFILE) -> bool:
    """The chip's own ids, asked before anything is sent to it. Boox used the same chip in other models, so this only
    keeps the loader away from strangers; the storage layout and the model name decide (check)."""
    return str(hwid or "").lower() == profile["hwid"] and str(pkhash or "").lower() == profile["pkhash"]


# ------------------------------------------------------------------ the partition tables
def _header(sector, lba, where):
    if sector[:8] != b"EFI PART":
        raise Refused(f"{where} is missing")
    hsize, hcrc, _r, my, alt, first, last, _guid, ent, n, esize, ecrc = struct.unpack("<IIIQQQQ16sQIII", sector[12:92])
    if not 92 <= hsize <= BLOCK or zlib.crc32(sector[:16] + bytes(4) + sector[20:hsize]) != hcrc or my != lba:
        raise Refused(f"{where} is damaged")
    if esize != 128 or not 0 < n <= 1024:
        raise Refused(f"{where} has an unknown shape")
    return {"alt": alt, "first": first, "last": last, "entries_at": ent, "n": n, "crc": ecrc, "guid": sector[56:72]}


def read_gpt(read, lun):
    """Both copies of one area's table, each with its checksums, then against each other.
    Returns {name: {"lun", "offset", "size", "attrs"}} in table order, and the area's size in bytes."""
    where = f"partition table {lun}"
    p = _header(read(lun, BLOCK, BLOCK), 1, where)
    b = _header(read(lun, p["alt"] * BLOCK, BLOCK), p["alt"], f"the second copy of {where}")
    arrays = []
    for h, name in ((p, where), (b, f"the second copy of {where}")):
        raw = read(lun, h["entries_at"] * BLOCK, -(-h["n"] * 128 // BLOCK) * BLOCK)[:h["n"] * 128]
        if zlib.crc32(raw) != h["crc"]:
            raise Refused(f"{name} is damaged")
        arrays.append(raw)
    if arrays[0] != arrays[1] or b["alt"] != 1 or any(p[k] != b[k] for k in ("first", "last", "n", "guid")):
        raise Refused(f"the two copies of {where} differ")
    parts, end = {}, p["first"]
    for i in range(p["n"]):
        e = arrays[0][i * 128:(i + 1) * 128]
        if e[:16] == bytes(16):
            continue
        first, last, attrs = struct.unpack("<QQQ", e[32:56])
        name = e[56:].decode("utf-16-le", "replace").split("\0", 1)[0]
        if first < end or last < first or last > p["last"] or name in parts:
            raise Refused(f"{where} overlaps or repeats {name!r}")
        end = last + 1
        parts[name] = {"lun": lun, "offset": first * BLOCK, "size": (last - first + 1) * BLOCK, "attrs": attrs}
    return parts, (p["alt"] + 1) * BLOCK


def check_layout(lun, parts, size, profile):
    """Every partition's name, place and size exactly as on the known Palma. One allowance: the user-data partition,
    the last one of area 0, may be larger or smaller with the storage chip; the space behind it stays the same."""
    want = profile["luns"][lun]
    slack = size - want["blocks"] * BLOCK
    names = [w[0] for w in want["partitions"]]
    if list(parts) != names or slack and not (lun == 0 and abs(slack) <= SIZE_SLACK):
        raise Refused(f"storage area {lun} is not laid out like a Boox Palma's")
    for name, first, count, _ in want["partitions"]:
        have = parts[name]
        if (have["offset"], have["size"]) != (first * BLOCK, count * BLOCK + (slack if name == "userdata" else 0)):
            raise Refused(f"the partition {name} is not where a Boox Palma has it")


def active_slot(parts) -> str:
    """The slot the Palma starts from, only when every A/B partition agrees. Whether that slot is marked good is a
    question of its own (slot_good): a backup and a restore are most needed when it is not."""
    on = {s: [bool(p["attrs"] & ACTIVE) for n, p in parts.items() if n.endswith(s)] for s in ("_a", "_b")}
    for s, o in (("_a", "_b"), ("_b", "_a")):
        if all(on[s]) and not any(on[o]):
            return s[1:]
    raise Refused("it is not clear which of its two system slots the device starts from")


def slot_good(parts, slot) -> bool:
    boot = parts["boot_" + slot]["attrs"]
    return bool(boot & SUCCESSFUL) and not boot & UNBOOTABLE


def without_flags(read, lun, off, data) -> bytes:
    """A stretch of the space outside the partitions with the start-up flags in it blanked: one byte of every entry of
    both copies of the table (priority, active, tries, good, unbootable) and the checksums that follow from it. The
    bootloader changes these by itself when a start fails; nothing else in the table may differ. `read` is the device,
    whose table has passed read_gpt."""
    out = bytearray(data)

    def blank(at, n):
        for k in range(max(at, off), min(at + n, off + len(data))):
            out[k - off] = 0
    first = _header(read(lun, BLOCK, BLOCK), 1, "")
    for lba in (1, first["alt"]):
        h = _header(read(lun, lba * BLOCK, BLOCK), lba, "")
        blank(lba * BLOCK + 16, 4)
        blank(lba * BLOCK + 88, 4)
        for i in range(h["n"]):
            blank(h["entries_at"] * BLOCK + i * 128 + 54, 1)
    return bytes(out)


def classify(parts, sizes, profile=PROFILE):
    """[(lun, offset, length, class, name)] tiling every area exactly once (the project's restoreplan.classify):
    excluded   boot firmware, modem and everything outside a partition: never written
    protected  this unit's own calibration, keys and flags: only by name, only after its own confirmation
    ordinary   everything else"""
    out = []
    for lun, size in sorted(sizes.items()):
        pos = 0
        for name, p in parts.items():
            if p["lun"] != lun:
                continue
            if p["offset"] > pos:
                out.append((lun, pos, p["offset"] - pos, "excluded", "<layout>"))
            b = base_name(name)
            cls = "excluded" if b in profile["never_write"] else "protected" if b in profile["protected"] else "ordinary"
            out.append((lun, p["offset"], p["size"], cls, name))
            pos = p["offset"] + p["size"]
        if pos < size:
            out.append((lun, pos, size - pos, "excluded", "<layout>"))
    return out


# ------------------------------------------------------------------ the state it is in
def super_table_ok(head: bytes) -> bool:
    """Is the table at the start of super whole, for the slot the Palma runs from (geometry and slot b, both copies)?
    An install or a restore clears it first and writes it last, so a Palma that is only partly written has none."""
    def sealed(blob, at, size, sum_at):
        body = blob[at:at + size]
        return len(body) == size and hashlib.sha256(body[:sum_at] + bytes(32) + body[sum_at + 32:]).digest() == body[sum_at:sum_at + 32]
    for at in (4096, 8192):
        magic, size, _sum, most, slots, _block = struct.unpack("<II32sIII", head[at:at + 52])
        if magic != 0x616C4467 or size != 52 or slots < 2 or most % 512 or not 512 <= most <= 1 << 18 or not sealed(head, at, 52, 8):
            return False
    if 12288 + 2 * slots * most > len(head):                     # larger than any Palma's seen so far: not one this installer knows
        return False
    for copy in range(2):
        at = 12288 + (copy * slots + 1) * most
        magic, _maj, _min, hsize = struct.unpack("<IHHI", head[at:at + 12])
        if magic != 0x414C5030 or hsize not in (128, 256) or not sealed(head, at, hsize, 12):
            return False
        tsize, tsum = struct.unpack("<I32s", head[at + 44:at + 80])
        if hashlib.sha256(head[at + hsize:at + hsize + tsize]).digest() != tsum:
            return False
    return True


def table_alone(head: bytes) -> bool:
    """Does no inner partition of slot b begin inside HEAD? Then the last piece of an install is the table by itself."""
    most, slots = struct.unpack("<II", head[4096 + 40:4096 + 48])
    at = 12288 + most
    base = at + struct.unpack("<I", head[at + 8:at + 12])[0]
    e_at, e_n, e_size = struct.unpack("<III", head[at + 92:at + 104])
    ends = [struct.unpack("<QIQ", head[base + e_at + k * e_size:][:20]) for k in range(e_n)]
    return 12288 + 2 * slots * most <= HEAD and all(kind or where * 512 >= HEAD for _, kind, where in ends)


def logical(read, name, slot=1) -> list:
    """Where super keeps one of its inner partitions, from the table of slot b: [(offset, length)] in order, in bytes.
    read(offset, length) reads inside super."""
    head = read(0, HEAD)
    if not super_table_ok(head):
        raise Refused("the table of its system storage is not whole")
    most = struct.unpack("<I", head[4096 + 40:4096 + 44])[0]
    at = 12288 + slot * most
    base = at + struct.unpack("<I", head[at + 8:at + 12])[0]
    (p_at, p_n, p_size), (e_at, e_n, e_size) = (struct.unpack("<III", head[at + k:at + k + 12]) for k in (80, 92))
    for i in range(p_n):
        p = head[base + p_at + i * p_size:][:52]
        first, count = struct.unpack("<II", p[40:48])
        if p[:36].rstrip(b"\0") != name.encode():
            continue
        out = []
        for k in range(first, first + count):
            sectors, kind, where, source = struct.unpack("<QIQI", head[base + e_at + k * e_size:][:24])
            if k >= e_n or kind or source or where * 512 < HEAD or not sectors:
                raise Refused(f"{name} is stored in a way this installer does not know")
            out.append((where * 512, sectors * 512))
        return out
    raise Refused(f"there is no {name} in its system storage")


def vbmeta_flags(v: bytes) -> int:
    return struct.unpack(">I", v[120:124])[0] if v[:4] == b"AVB0" else -1


def vbmeta_named(s, parts, mark: bytes) -> bool:
    """The model's name, as Boox signed it into the running slot's vbmeta. Gone once BookedOS is on."""
    p = parts["vbmeta_b"]
    return mark in s.read(p["lun"], p["offset"], p["size"])


def recovery_named(s, parts, mark: bytes) -> bool:
    """The same name in the recovery partition, which no install writes: what tells a Palma with BookedOS on it."""
    p = parts["recovery_b"]
    foot = s.read(p["lun"], p["offset"] + p["size"] - BLOCK, BLOCK)[-64:]
    at, size = struct.unpack(">QQ", foot[20:36])
    if foot[:4] != b"AVBf" or not size or size > 65536 or at + size > p["size"]:
        return False
    skip = at % BLOCK
    return mark in s.read(p["lun"], p["offset"] + at - skip, -(-(skip + size) // BLOCK) * BLOCK)


def command_waiting(misc: bytes) -> bool:
    """Is a command for the next start in misc (recovery, a reset)? `adb reboot bootloader` leaves its note there for good:
    this bootloader neither clears it nor goes by it (a real Palma started normally twice with it, 2026-12-26), so it is none."""
    return any(misc[:32]) and misc[:32] != b"bootonce-bootloader".ljust(32, b"\0") or any(misc[64:832])


def check(s, profile=PROFILE, known=False) -> dict:
    """The whole device check. known: a backup of this very unit is here, made when it still had the model's name. Raises Refused for anything but a Boox Palma running from its known slot; what would
    stop an install only is returned in "install_stops" (plain words)."""
    st = s.storage
    if "ufs" not in str(st.get("mem_type", "")).lower() or st.get("page_size") != BLOCK:
        raise Refused("its storage is not the kind a Boox Palma has")
    if st.get("num_physical") != len(profile["luns"]):
        raise Refused(f"its storage has {st.get('num_physical')} areas; a Boox Palma has {len(profile['luns'])}")
    parts, sizes, raw = {}, {}, hashlib.sha256()
    for lun in range(len(profile["luns"])):
        ps, sizes[lun] = read_gpt(s.read, lun)
        check_layout(lun, ps, sizes[lun], profile)
        parts.update(ps)
        raw.update(repr(sorted(ps.items())).encode())
    slot = active_slot(parts)
    if slot != profile["active_slot"]:
        raise Refused(f"it starts from system slot {slot}, and this installer can only work on one that starts from slot {profile['active_slot']}. "
                      "Android switches between the two with some updates; there is no way around it in this installer yet")
    mark = profile["model_mark"].encode()
    own_recovery = recovery_named(s, parts, mark)
    if not own_recovery and not known and not vbmeta_named(s, parts, mark):
        raise Refused("the name Boox Palma is not on it")

    def part(name, n=None):
        p = parts[name]
        return s.read(p["lun"], p["offset"], n or p["size"])
    misc, meta, dev, stops = part("misc"), part("metadata"), part("devinfo", BLOCK), []
    table_ok = super_table_ok(part("super", HEAD))
    merge = misc[VAB_OFFSET + 5] if struct.unpack("<I", misc[VAB_OFFSET + 1:VAB_OFFSET + 5])[0] == VAB_MAGIC else 0
    if merge:
        stops.append("a system update is not finished: start the Palma, let it finish, then try again")
    if command_waiting(misc):
        stops.append("a restart command is waiting in it (recovery, a reset or the bootloader): start the Palma once, let it finish, then try again")
    good = slot_good(parts, slot)
    if not good:
        stops.append("the bootloader has marked its system as not starting well")
    if not own_recovery:
        stops.append("its recovery is not Boox's own. An install leaves that part alone, and it is what this installer knows a Palma by afterwards: put Boox's recovery back first")
    others = list(stops)
    unlocked = {0: False, 1: True}.get(dev[13]) if dev[:13] == b"ANDROID-BOOT!" else None
    if unlocked is None:
        stops.append("it could not be read whether its bootloader is unlocked")
    elif not unlocked:
        stops.append("its bootloader is locked, and BookedOS cannot start on it: see \"Unlock the bootloader\" in the menu")
    # changes at every start of Android (its metadata file system is written each time): tells whether the Palma was
    # used between two looks at it
    witness = hashlib.sha256(raw.digest() + hashlib.sha256(misc).digest() + hashlib.sha256(meta).digest()).hexdigest()
    return {"parts": parts, "sizes": sizes, "slot": slot, "slot_good": good, "unlocked": unlocked, "table_ok": table_ok, "witness": witness,
            "layout": raw.hexdigest(), "install_stops": stops, "other_stops": others, "waiting": command_waiting(misc), "profile": profile,
            "system": "BookedOS" if vbmeta_flags(part("vbmeta_b")) == 2 else "Boox"}
