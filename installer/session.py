# SPDX-License-Identifier: AGPL-3.0-only
"""One owned EDL session with a Boox Palma: UFS storage, several areas (LUNs), 4096-byte blocks. Adapted from the
shared BookedOS installer's session.py (one eMMC area, 512-byte sectors).

Every read, write and checksum names its place in full: (lun, offset, length) in bytes, whole blocks only. Writes are
refused unless they lie inside `allowed`, which is empty until a job sets it (writer.py), so no code path can write
anywhere by accident. Any error closes the session for good; nothing here reconnects.

The Palma's boot ROM leaves the USB serial number empty and puts its serial in the product string
("QUSB_BULK_CID:..._SN:..."), so the connection is bound to that string instead (usb_id).
A loader that is already running is only spoken to when this installer started it on this same unit (loader_record).
"""
import hashlib
import json
import re
import sys
import time
from pathlib import Path

import diag
import txlog

BLOCK = 4096
MAX_CHUNK = 16 << 20       # bytes per firehose read or program call
READ_WAIT = 120            # seconds the loader has for each answer of a read, and for any pause in its data
READ_TRIES = 4             # times one read is asked for when the loader answers it with a refusal
READ_PAUSE = 1.0           # seconds before a refused read is asked for again, longer each time
WRITE_WAIT = 120           # seconds the loader has for each answer of a write, and for taking each piece of its data
USB_PIECE = 16 << 10       # bytes per USB transfer of a write
DIGEST_WAIT = 60           # seconds the loader has to answer one checksum
DIGEST_MIN, DIGEST_MAX = 1 << 20, 256 << 20
REFUSED = object()         # the loader itself said no, so the line is in step and can take another command
VID, PID = 0x05C6, 0x9008
CLAIM_ERRORS: list = []    # interface claims the USB stack refused (the EDL tool swallows them)


class SessionError(Exception):
    """The session could not be opened as required (nothing was sent to a loader of unknown origin)."""


class SessionLost(Exception):
    """The session's connection is gone or failed."""


class WriteRefused(Exception):
    """A write outside the ranges the running job may touch: nothing was sent."""


def usb_id(dev) -> str:
    return dev.serial_number or dev.product or ""


def usb_guards() -> None:
    """Wrappers around the unmodified EDL tool's USB use, installed once per process: a refused interface claim is
    remembered, a device that refuses its serial-number string does not abort the connection, and the tool binds by
    usb_id() (serial or product string), also across the reconnects it does after sending the loader."""
    import inspect
    import textwrap
    import usb.core
    import usb.util
    from edlclient.Library.Connection import usblib
    if getattr(usb.util.claim_interface, "_bookedos", False):
        return
    real_claim, serial = usb.util.claim_interface, usb.core.Device.serial_number

    def claim_interface(device, interface):
        try:
            return real_claim(device, interface)
        except Exception as e:  # noqa: BLE001 remembered, then raised as before
            CLAIM_ERRORS.append(f"{type(e).__name__}: {e}"[:200])
            raise

    def serial_number(self):
        try:
            return serial.fget(self)
        except (usb.core.USBError, ValueError, NotImplementedError):
            return None

    src = textwrap.dedent(inspect.getsource(usblib.usb_class.connect))
    old = ("if dev.serial_number != self.serial_number:", "self.serial_number = dev.serial_number\n")
    if any(src.count(o) != 1 for o in old):
        raise SessionError("the flashing tool in this folder is not the version this installer knows")
    src = src.replace(old[0], "if (dev.serial_number or dev.product) != self.serial_number:")
    src = src.replace(old[1], "self.serial_number = dev.serial_number or dev.product\n")
    ns = {}
    exec(compile(src, usblib.__file__, "exec"), usblib.__dict__, ns)
    usblib.usb_class.connect = ns["connect"]
    usb.core.Device.serial_number = property(serial_number)
    claim_interface._bookedos = True
    usb.util.claim_interface = claim_interface


def claim_note() -> str:
    return f"; the flashing interface was refused ({CLAIM_ERRORS[-1]}): close other USB tools" if CLAIM_ERRORS else ""


def parse_storage_info(ret) -> dict:
    """edlclient's cmd_getstorageinfo returns (the loader's 'INFO: {"storage_info": {...}}' line, response), or None.
    Returns the storage_info dict, empty when there is none."""
    line = ret[0] if isinstance(ret, tuple) and ret else ret
    if isinstance(line, str) and '"storage_info"' in line:
        try:
            return json.loads(line.split("INFO:", 1)[-1])["storage_info"]
        except (ValueError, KeyError, TypeError):
            return {}
    return {}


class _held_interrupt:
    """Ctrl+C during one loader command waits until the command's reply is in: a reply left in flight leaves the loader
    unable to take the next command. Only the main thread can hold signals; elsewhere this does nothing."""

    def __enter__(self):
        import signal
        import threading
        self.got, self.old = [], None
        if threading.current_thread() is threading.main_thread():
            self.old = signal.signal(signal.SIGINT, lambda *_: self.got.append(1))
        return self.got

    def __exit__(self, *exc):
        import signal
        if self.old is not None:
            signal.signal(signal.SIGINT, self.old)
        return False


class Session:
    def __init__(self, site: Path, loader: Path, loader_sha256: str, model_ok, loader_record: Path,
                 digest_mark: Path = None, log=print):
        self.site, self.loader, self.loader_sha = site, loader, loader_sha256
        self.model_ok, self.log = model_ok, log
        self.loader_record = Path(loader_record)     # what this installer's running loader was started on
        self.digest_mark = digest_mark               # a file that says a loader here once went silent on a checksum
        self.api = self.fh = None
        self.lost = False
        self.unit, self.storage = None, {}
        self.allowed = []                            # [(lun, offset, length)]: where program() may write
        self.digest_ok = {}                          # {lun: proven here, against a read}

    # ------------------------------------------------------------------ opening
    def open(self, devices) -> "Session":
        """devices(): the usb_id of every device in EDL mode. Exactly one is required."""
        if hashlib.sha256(self.loader.read_bytes()).hexdigest() != self.loader_sha:
            raise SessionError("the device loader file does not match its record")
        seen = devices()
        if len(seen) != 1:
            raise SessionError(f"{len(seen)} devices are in EDL mode; exactly one is required")
        bound = seen[0]
        if str(self.site) not in sys.path:
            sys.path.insert(0, str(self.site))
        saved = sys.argv
        sys.argv = [saved[0] if saved else "edl.py", "nop"]     # edl.py parses sys.argv when first imported
        try:
            import contextlib
            import io
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                from edlclient import edl as edlmod
        finally:
            sys.argv = saved
        usb_guards()
        diag.listen(self.log)
        CLAIM_ERRORS.clear()
        from docopt import docopt
        from edlclient.Library import sahara as sh
        from edlclient.Library.api import EDL_ARGS
        session, first, record = self, [], self._record()
        real_doconnect, real_upload = edlmod.main.doconnect, sh.sahara.upload_loader

        def witnessing_doconnect(self_, loop):
            resp = real_doconnect(self_, loop)
            if not first:
                first.append(resp.get("mode"))
                ours = record.get("usb") == bound and record.get("loader") == session.loader_sha
                if first[0] != "sahara" and not (first[0] == "firehose" and ours):
                    raise SessionError("the device is already running a flashing loader that this installer did not start"
                                       if first[0] == "firehose" else "the device is in EDL mode but does not answer")
            return resp

        def checked_upload(self_, *a, **kw):
            hwid, pk = getattr(self_, "hwidstr", None), getattr(self_, "pkhash", None)
            if not session.model_ok(hwid, pk):
                raise SessionError("this device is not a Boox Palma; nothing was sent to it")
            r = real_upload(self_, *a, **kw)
            if r:
                record.clear()
                record.update(usb=bound, chip=getattr(self_, "serials", None), loader=session.loader_sha)
                txlog.publish(session.loader_record, json.dumps(record).encode())
            return r

        # the command is parsed but not run: an imported tool returns right after connecting
        args = docopt(edlmod.__doc__, argv=["printgpt", f"--loader={self.loader}", f"--vid=0x{VID:04x}",
                                            f"--pid=0x{PID:04x}", "--memory=ufs"], help=False, version=None)
        for k, v in EDL_ARGS.items():
            args.setdefault(k, v)
        args["--serial_number"] = bound
        edlmod.main.doconnect, sh.sahara.upload_loader = witnessing_doconnect, checked_upload
        try:
            self.api = edlmod.main(args)
            status = self.api.run()
        except SessionError:
            self._release()
            raise
        except BaseException as e:  # noqa: BLE001 the tool raises many kinds, SystemExit among them
            self._release()
            if isinstance(e, KeyboardInterrupt):
                raise
            raise SessionError(f"the connection could not be opened ({type(e).__name__}: {e}){claim_note()}")
        finally:
            edlmod.main.doconnect, sh.sahara.upload_loader = real_doconnect, real_upload
        if status not in (0, None) or getattr(self.api, "fh", None) is None:
            self._release()
            raise SessionError("the device loader did not start" + claim_note())
        self.fh = self.api.fh.firehose
        diag.listen(self.log)                                # parts of the tool imported since set their own again
        self.identify(record.get("chip"))
        return self

    def _record(self) -> dict:
        try:
            return json.loads(self.loader_record.read_text())
        except (OSError, ValueError):
            return {}

    def identify(self, chip):
        """The unit: the chip's own serial and the storage's, together. Both must be known."""
        info = self._call(self._storage_info, what="asking for the storage")
        self.log("storage: " + ", ".join(f"{k} {v}" for k, v in info.items() if k != "serial_num"))
        if not chip or info.get("serial_num") is None:
            self.close()
            raise SessionError("the device did not say which unit it is")
        self.storage = info
        self.unit = f"{chip}/{info.get('manufacturer_id', 0)}:{info['serial_num']}"

    def _storage_info(self) -> dict:
        return parse_storage_info(self.fh.cmd_getstorageinfo())

    # ------------------------------------------------------------------ the guarded call
    def _call(self, fn, good=lambda r: True, what="the command"):
        """One loader command. good(r) says whether the answer is a success: a failed one ends the session before a held
        Ctrl+C is delivered, since its reply may still be on the way and the loader must get nothing more."""
        if self.lost or self.fh is None:
            raise SessionLost("the connection is closed")
        with _held_interrupt() as held:
            try:
                r = fn()
            except BaseException as e:  # noqa: BLE001 the tool raises many kinds; an interrupt mid-command loses it
                self.lost = True
                raise SessionLost(f"{what} failed ({type(e).__name__}: {e})")
            if not good(r):
                self.lost = True
                raise SessionLost(f"{what} failed")
        if held:
            raise KeyboardInterrupt      # the command finished cleanly; the session stays usable (reset, close)
        return r

    @staticmethod
    def _span(offset: int, length: int):
        if offset < 0 or offset % BLOCK or length % BLOCK or length <= 0:
            raise ValueError("offset and length must be whole 4096-byte blocks")
        return offset // BLOCK, length // BLOCK

    # ------------------------------------------------------------------ reading
    def read(self, lun: int, offset: int, length: int) -> bytes:
        out = bytearray()
        start, count = self._span(offset, length)
        while count:
            n = min(MAX_CHUNK // BLOCK, count)
            out += self._read_patient(lun, start, n)
            start, count = start + n, count - n
        return bytes(out)

    def _read_patient(self, lun: int, start: int, n: int) -> bytes:
        """One read, asked for again when the loader answers it with a refusal: a read changes nothing, and a refusal is
        a complete answer, so the same connection can take the command again. What a refused read sent is thrown away.
        Silence, a short read or a line that is gone ends the session at once."""
        what = f"reading {n} blocks at block {start} of area {lun}"
        for left in range(READ_TRIES - 1, -1, -1):
            r = self._call(lambda: self._read_raw(lun, start, n),
                           lambda r: (r is REFUSED and left > 0) or (isinstance(r, bytes) and len(r) == n * BLOCK), what)
            if r is not REFUSED:
                return r
            self.log(f"{what}: refused, asking again")
            time.sleep(READ_PAUSE * (READ_TRIES - left))
            self._call(self._settle, what=what)

    def _settle(self):
        """Take in whatever the loader still says, until it is quiet, so it is not read as the next command's answer."""
        end = time.monotonic() + 10
        while self.fh.cdc.read(timeout=None) and time.monotonic() < end:
            pass

    def _answer(self, wait: float, what: str):
        """Read the loader's next <response>, giving it `wait` seconds (the tool's own waits give up after about four
        quiet seconds, and the answer then arrives into the next command). (buf, response dict), or (buf, None)."""
        fh = self.fh
        buf, end, gone = b"", time.monotonic() + wait, 0
        while time.monotonic() < end and gone < 50:
            t0 = time.monotonic()
            got = fh.cdc.read(timeout=None)
            if got:
                gone = 0
                buf += bytes(got)
                if b"<response value" in buf:
                    r = fh.xml.getresponse(buf)
                    if isinstance(r, dict) and "value" in r:
                        return buf, r
            else:                                        # a quiet line takes about a second to say so, a lost one no time
                gone = gone + 1 if time.monotonic() - t0 < 0.1 else 0
                time.sleep(0.02)
        self.log(f"{what}: no answer from the loader" + (" (the line is gone)" if gone >= 50 else "") + f": {buf[:120]!r}")
        return buf, None

    def _send(self, verb: str, lun: int, start: int, n: int):
        """One command, sent once: the EDL tool's own write sends again when a transfer reports a fault."""
        self.fh.cdc.flush()
        self.fh.cdc.xmlread = True
        cmd = bytes(f'<?xml version="1.0" ?><data><{verb} SECTOR_SIZE_IN_BYTES="{BLOCK}"'
                                f' num_partition_sectors="{n}" physical_partition_number="{lun}" start_sector="{start}"/>\n</data>',
                    "utf-8")
        if self.fh.cdc.EP_OUT.write(cmd, WRITE_WAIT * 1000) != len(cmd):
            raise OSError("a command was not taken whole")

    def _read_raw(self, lun: int, start: int, n: int):
        """One firehose read into memory with large USB transfers: the read command, the raw data, the loader's ACK."""
        fh, what = self.fh, f"read at block {start} of area {lun}"
        self._send("read", lun, start, n)
        raw, r = self._answer(READ_WAIT, what)
        if r is None:
            return None
        if r.get("value") != "ACK":
            self.log(f"{what}: the loader refused the command: {raw[:200]!r}")
            return REFUSED
        fh.cdc.xmlread = False
        buf, left, quiet = bytearray(), n * BLOCK, None
        try:
            while left > 0:
                t = time.monotonic()
                tmp = fh.cdc.read(min(5 << 20, left))
                if not tmp:
                    quiet = quiet if quiet is not None else t
                    if time.monotonic() - quiet > READ_WAIT or time.monotonic() - t < 0.001 and time.monotonic() - quiet > 5:
                        self.log(f"{what}: the data stopped at {len(buf)} of {n * BLOCK} bytes")
                        return None
                    if time.monotonic() - t < 0.1:
                        time.sleep(0.02)
                    continue
                quiet = None
                buf += tmp
                left -= len(tmp)
        finally:
            fh.cdc.xmlread = True
        raw, r = self._answer(READ_WAIT, what + ", closing answer")
        if r is None:
            return None
        if r.get("value") != "ACK":
            self.log(f"{what}: all data in, then the loader answered {raw[:300]!r}")
            return REFUSED
        return bytes(buf)

    # ------------------------------------------------------------------ the loader's own SHA-256 of a range
    def digest(self, lun: int, offset: int, length: int):
        """The Palma's own SHA-256 of a range (hex), or None when it is not to be relied on: then the range is read.
        It counts on an area only after its answer for that area's first MiB matched a read (every area starts with
        its own partition table, so this also proves that the loader looks at the area it was asked about)."""
        if not DIGEST_MIN <= length <= DIGEST_MAX or self.digest_ok.get(lun) is False or self.digest_ok.get("all") is False:
            return None
        if lun not in self.digest_ok:
            self.digest_ok[lun] = False
            if self.digest_mark is not None and Path(self.digest_mark).exists():
                self.digest_ok["all"] = False
                self.log("checksum: not used, a Palma went silent on one before")
                return None
            said = self._digest(lun, 0, DIGEST_MIN)
            self.digest_ok[lun] = said is not None and said == hashlib.sha256(self.read(lun, 0, DIGEST_MIN)).hexdigest()
            self.log(f"checksum in area {lun}: " + ("works" if self.digest_ok[lun] else "not used"))
            if not self.digest_ok[lun]:
                return None
        return self._digest(lun, offset, length)

    def _digest(self, lun: int, offset: int, length: int):
        start, n = self._span(offset, length)
        r = self._call(lambda: self._digest_raw(lun, start, n), lambda r: r is not None, "asking for a checksum")
        if r is not REFUSED:
            return r
        self.digest_ok["all"] = False                       # never asked again after a refusal
        self._call(self._settle, what="asking for a checksum")
        return None

    def _digest_raw(self, lun: int, start: int, n: int):
        """The hex, REFUSED for any complete answer without one, None for silence."""
        t0 = time.monotonic()
        self._send("getsha256digest", lun, start, n)
        raw, r = self._answer(DIGEST_WAIT, f"checksum at block {start} of area {lun}")
        if r is None:
            if self.digest_mark is not None and time.monotonic() - t0 > DIGEST_WAIT * 0.9:     # silent, not unplugged
                Path(self.digest_mark).write_text("A Palma did not answer a checksum; everything is read twice instead.\n")
            return None
        got = {g.decode().lower() for g in re.findall(rb"Digest\s+([0-9A-Fa-f]{64})(?![0-9A-Fa-f])", raw)}
        if r.get("value") != "ACK" or len(got) != 1:
            self.log(f"checksum: no single checksum in the answer {raw[:600]!r}")
            return REFUSED
        return got.pop()

    # ------------------------------------------------------------------ writing
    def program(self, lun: int, offset: int, data: bytes):
        """Write inside one allowed range. The caller reads it back: the loader's own yes is not proof."""
        start, _ = self._span(offset, len(data))
        end = offset + len(data)
        if sum(1 for l, o, n in self.allowed if l == lun and o <= offset and end <= o + n) != 1:
            raise WriteRefused(f"bytes {offset} to {end} of area {lun} are not inside one approved range")
        for pos in range(0, len(data), MAX_CHUNK):
            chunk = data[pos:pos + MAX_CHUNK]
            at = start + pos // BLOCK
            self._call(lambda: self._program_raw(lun, at, chunk), bool, f"writing {len(chunk) // BLOCK} blocks at block {at} of area {lun}")

    def _program_raw(self, lun: int, start: int, data: bytes) -> bool:
        """One firehose write: the command, the raw data, the loader's ACK. Not the EDL tool's own: that one gives up on
        the last answer after about four quiet seconds, which a storage chip tidying up may need, and sends a piece again
        when its transfer timed out halfway. Here nothing is ever sent twice."""
        fh, what = self.fh, f"write at block {start} of area {lun}"
        self._send("program", lun, start, len(data) // BLOCK)
        raw, r = self._answer(WRITE_WAIT, what)
        if r is None or r.get("value") != "ACK" or r.get("rawmode") != "true":
            self.log(f"{what}: the loader did not take the command: {raw[:200]!r}")
            return False
        out, most = fh.cdc.EP_OUT, fh.cfg.MaxPayloadSizeToTargetInBytes
        for pos in range(0, len(data), most):
            part = data[pos:pos + most]
            for k in range(0, len(part), USB_PIECE):
                piece = part[k:k + USB_PIECE]
                if out.write(piece, WRITE_WAIT * 1000) != len(piece):
                    self.log(f"{what}: the data was not taken at byte {pos + k}")
                    return False
            out.write(b"", WRITE_WAIT * 1000)                # as the EDL tool does: the end of one payload
        raw, r = self._answer(WRITE_WAIT, what + ", closing answer")
        if r is None or r.get("value") != "ACK":
            self.log(f"{what}: all data sent, then the loader answered {raw[:300]!r}")
            return False
        return True

    # ------------------------------------------------------------------ closing
    def reset(self) -> bool:
        """Restart out of EDL mode, through the loader (the boot ROM's own reset does not restart a Palma)."""
        try:
            ok = self._call(lambda: self.fh.cmd_reset("reset")) is not False
            if ok:
                txlog.remove(self.loader_record)
            return ok
        except SessionLost:
            return False
        finally:
            self.close()

    def close(self):
        """Let go of the USB connection. The loader keeps running, and a later run may speak to it (loader_record)."""
        if self.api is not None:
            try:
                self.api.exit(cdc_close=True)
            except BaseException:  # noqa: BLE001 the tool may exit() here
                pass
        self.lost, self.api, self.fh = True, None, None

    def _release(self):
        """Free the USB handle after a failed open, sending nothing to the device."""
        cdc = getattr(self.api, "cdc", None)
        if cdc is not None:
            try:
                cdc.close()
            except Exception:  # noqa: BLE001
                pass
        self.lost, self.api, self.fh = True, None, None
