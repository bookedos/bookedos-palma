# SPDX-License-Identifier: AGPL-3.0-only
"""The session's own words to a loader, over a pretend USB line: every command names its storage area and 4096-byte
blocks; late, refused, short and missing answers; and who is spoken to at all (with a pretend EDL tool)."""
import hashlib
import json
import re
import shutil
import sys
import tempfile
import types
import unittest
from pathlib import Path

from common import device, session, stock_palma

ACK_RAW = b'<?xml version="1.0" ?><data><response value="ACK" rawmode="true" /></data>'
ACK = b'<?xml version="1.0" ?><data><response value="ACK" rawmode="false" /></data>'
NAK = b'<?xml version="1.0" ?><data><log value="ERROR: failed" /><response value="NAK" rawmode="false" /></data>'
B = session.BLOCK


class Loader:
    """The loader's end of the line, reading and writing a pretend Palma. odd: how it answers the n-th command."""

    def __init__(self, palma, odd=None):
        self.p, self.odd, self.out, self.sent, self.xmlread = palma, odd or {}, [], [], True
        self.cdc = self.xml = self
        self.programs, self.transfers, self.raw, self.EP_OUT = [], [], bytearray(), self.EP_OUT(self)
        self.cfg = types.SimpleNamespace(MaxPayloadSizeToTargetInBytes=1 << 20)

    def flush(self):
        self.out = []

    def command(self, data):
        self.sent.append(bytes(data).decode())
        a = dict(re.findall(r'(\w+)="([^"]*)"', self.sent[-1]))
        verb = re.search(r"<data><(\w+)", self.sent[-1])[1]
        assert int(a["SECTOR_SIZE_IN_BYTES"]) == B
        if verb == "program":
            self.want, self.raw = (int(a["physical_partition_number"]), int(a["start_sector"]), int(a["num_partition_sectors"])), bytearray()
            self.out = [NAK] if self.odd.get(len(self.sent)) == "nak" else [b"", b"", ACK_RAW]
            return
        data = self.p.disks[int(a["physical_partition_number"])].read(int(a["start_sector"]) * B, int(a["num_partition_sectors"]) * B)
        how = self.odd.get(len(self.sent))
        if verb == "read":
            self.out = {"nak": [NAK], "late nak": [ACK_RAW, data, NAK], "short": [ACK_RAW, data[:-B]], "split": [b"", ACK_RAW[:30], ACK_RAW[30:], b"", data[:5000], b"", data[5000:], ACK],
                        "silent": []}.get(how, [ACK_RAW, data, ACK])
        else:
            line = b'<?xml version="1.0" ?><data><log value="INFO: Digest %s" /></data>' % hashlib.sha256(data).hexdigest().upper().encode()
            self.out = [NAK] if how == "nak" else [line, ACK]

    def read(self, length=None, timeout=-1):
        if not self.out:
            return b""
        item = self.out.pop(0)
        if length is not None and len(item) > length:
            self.out.insert(0, item[length:])
        return item[:length]

    @staticmethod
    def getresponse(buf):
        m = re.search(rb'<response value="(\w+)" rawmode="(\w+)"', bytes(buf))
        return {"value": m[1].decode(), "rawmode": m[2].decode()} if m else {}

    class EP_OUT:
        """The raw data of a write. taken: how much of a transfer goes through."""
        def __init__(self, loader):
            self.l = loader

        def write(self, piece, timeout):
            assert timeout >= 60000
            loader = self.l
            if bytes(piece[:5]) == b"<?xml":
                if loader.odd.get(len(loader.sent) + 1) == "half a command":
                    loader.sent.append("")
                    return len(piece) - 1
                loader.command(piece)
                return len(piece)
            loader.transfers.append(len(piece))
            if loader.odd.get(len(loader.sent)) == "stuck" and len(loader.transfers) == 5:
                return len(piece) - 512
            loader.raw += piece
            if len(loader.raw) == loader.want[2] * B and not piece:
                lun, start, _ = loader.want
                loader.p.disks[lun].write(start * B, bytes(loader.raw))
                loader.programs.append((lun, start, len(loader.raw)))
                how = loader.odd.get(len(loader.sent))
                loader.out = {"late": [b""] * 9 + [ACK], "nak at the end": [NAK], "no end": []}.get(how, [ACK])
            return len(piece)

    def cmd_getstorageinfo(self):
        return 'INFO: {"storage_info": ' + json.dumps(self.p.storage) + "}", object()


class Line(unittest.TestCase):
    def open(self, odd=None):
        self.p = stock_palma().clone()
        self.notes = []
        s = session.Session(Path("."), Path("."), "", None, Path("."), log=self.notes.append)
        s.fh = Loader(self.p, odd)
        return s

    def test_reads_name_area_and_blocks_and_go_in_pieces(self):
        s = self.open({2: "split"})
        n = (16 << 20) + 2 * B
        self.assertEqual(s.read(0, 8 * B, n), self.p.disks[0].read(8 * B, n))
        self.assertEqual(s.read(4, B, 2 * B), self.p.disks[4].read(B, 2 * B))
        self.assertIn('num_partition_sectors="4096" physical_partition_number="0" start_sector="8"', s.fh.sent[0])
        self.assertIn('num_partition_sectors="2" physical_partition_number="0" start_sector="4104"', s.fh.sent[1])
        self.assertIn('num_partition_sectors="2" physical_partition_number="4" start_sector="1"', s.fh.sent[2])

    def test_only_whole_blocks(self):
        s = self.open()
        for off, n in ((512, B), (0, 512), (0, 0), (-B, B)):
            with self.assertRaises(ValueError):
                s.read(0, off, n)
        self.assertEqual(s.fh.sent, [])

    def test_refused_reads(self):
        s = self.open({1: "nak", 2: "late nak"})
        self.assertEqual(s.read(1, 0, B), self.p.disks[1].read(0, B))
        s = self.open(dict.fromkeys(range(1, 9), "nak"))
        with self.assertRaises(session.SessionLost):
            s.read(1, 0, B)
        self.assertEqual(len(s.fh.sent), session.READ_TRIES)
        with self.assertRaises(session.SessionLost):                 # closed for good
            s.read(1, 0, B)
        self.assertEqual(len(s.fh.sent), session.READ_TRIES)

    def test_a_line_that_is_gone(self):
        s = self.open({1: "silent"})
        with self.assertRaises(session.SessionLost):
            s.read(0, 0, B)

    def test_checksum_is_proven_in_each_area_first(self):
        s = self.open()
        want = hashlib.sha256(self.p.disks[4].read(1 << 20, 1 << 20)).hexdigest()
        self.assertEqual(s.digest(4, 1 << 20, 1 << 20), want)
        self.assertEqual([re.search(r"<data><(\w+)", x)[1] for x in s.fh.sent], ["getsha256digest", "read", "getsha256digest"])
        self.assertIsNone(s.digest(4, 0, B))                         # too short: read instead
        s.digest(0, 1 << 20, 1 << 20)
        self.assertEqual(len(s.fh.sent), 6)                          # proven again for the other area
        s = self.open({3: "nak"})
        self.assertIsNone(s.digest(4, 1 << 20, 1 << 20))
        self.assertIsNone(s.digest(0, 1 << 20, 1 << 20))
        self.assertEqual(len(s.fh.sent), 3)                          # never asked again after a refusal
        self.assertFalse(s.lost)

    def test_writes_only_inside_one_approved_range(self):
        s = self.open()
        for allowed in ([], [(4, 0, 9 * B)], [(0, 4 * B, 2 * B), (0, 6 * B, 2 * B)]):
            s.allowed = allowed
            with self.assertRaises(session.WriteRefused):
                s.program(0, 5 * B, bytes(2 * B))
        s.allowed = [(0, 4 * B, 40 << 20)]
        for off, n in ((3 * B, B), ((40 << 20) + 3 * B, 2 * B)):
            with self.assertRaises(session.WriteRefused):
                s.program(0, off, bytes(n))
        self.assertEqual(s.fh.programs, [])
        s.program(0, 4 * B, bytes(20 << 20))
        self.assertEqual(s.fh.programs, [(0, 4, 16 << 20), (0, 4100, 4 << 20)])

    def test_writes_wait_for_a_slow_loader_and_never_send_twice(self):
        """A pause of the storage chip must not end the session: super's table may be gone at that moment."""
        data = bytes(range(256)) * (3 * (1 << 20) // 256) + b"end".ljust(B, b"!")
        s = self.open({1: "late"})
        s.allowed = [(0, 0, 64 << 20)]
        s.program(0, 4 * B, data)
        self.assertEqual(self.p.disks[0].read(4 * B, len(data)), data)
        self.assertEqual(sum(s.fh.transfers), len(data))
        self.assertEqual(max(s.fh.transfers), session.USB_PIECE)
        self.assertFalse(s.lost)
        for how, landed in (("half a command", 0), ("nak", 0), ("stuck", 0), ("nak at the end", 1), ("no end", 1)):
            with self.subTest(how):
                s = self.open({1: how})
                s.allowed = [(0, 0, 64 << 20)]
                with self.assertRaises(session.SessionLost):
                    s.program(0, 4 * B, data)
                self.assertEqual((len(s.fh.programs), len(s.fh.sent), s.lost), (landed, 1, True))

    def test_unit(self):
        s = self.open()
        s.identify("0badcafe")
        self.assertEqual(s.unit, "0badcafe/429:1001")
        for chip, change in ((None, {}), ("0badcafe", {"serial_num": None})):
            s = self.open()
            self.p.storage.update(change)
            with self.assertRaises(session.SessionError):
                s.identify(chip)
        self.assertEqual(session.parse_storage_info(("INFO: no", None)), {})


class Opening(unittest.TestCase):
    """Session.open against a pretend EDL tool with the real one's names (edl.main, sahara.upload_loader, ...)."""

    def setUp(self):
        self.d = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.d, ignore_errors=True)
        (self.d / "loader").write_bytes(b"loader")
        self.sha, self.uploads, case = hashlib.sha256(b"loader").hexdigest(), [], self
        self.mode, self.hwid = "sahara", device.PROFILE["hwid"]

        class Sahara:
            hwidstr = pkhash = serials = None

            def upload_loader(self):
                case.uploads.append(1)
                return "firehose"

        class Main:
            def __init__(self, args):
                case.args, self.sahara, self.fh = args, Sahara(), None

            def doconnect(self, loop):
                return {"mode": case.mode}

            def run(self):
                if self.doconnect(0)["mode"] == "sahara":
                    self.sahara.hwidstr, self.sahara.pkhash, self.sahara.serials = case.hwid, device.PROFILE["pkhash"], "0badcafe"
                    self.sahara.upload_loader()
                self.fh = types.SimpleNamespace(firehose=Loader(stock_palma().clone()))
                return 0

            def exit(self, cdc_close=True):
                pass
        mods = {n: types.ModuleType(n) for n in ("edlclient", "edlclient.edl", "edlclient.Library", "edlclient.Library.sahara", "edlclient.Library.api", "docopt")}
        mods["edlclient"].edl, mods["edlclient.edl"].main = mods["edlclient.edl"], Main
        mods["edlclient.Library"].sahara, mods["edlclient.Library.sahara"].sahara = mods["edlclient.Library.sahara"], Sahara
        mods["edlclient.Library.api"].EDL_ARGS = {}
        mods["docopt"].docopt = lambda doc, argv, **k: {"argv": argv}
        saved = {n: sys.modules.get(n) for n in mods}
        sys.modules.update(mods)
        self.addCleanup(lambda: [sys.modules.__setitem__(n, m) if m else sys.modules.pop(n) for n, m in saved.items()])
        guards, session.usb_guards = session.usb_guards, lambda: None
        self.addCleanup(setattr, session, "usb_guards", guards)

    def open(self, seen=("QUSB_SN:0BADCAFE",), sha=None):
        s = session.Session(self.d, self.d / "loader", sha or self.sha, device.model_ok, self.d / "record.json", log=lambda *_: None)
        return s.open(lambda: list(seen))

    def test_fresh_start_then_the_same_loader_again(self):
        s = self.open()
        self.assertEqual((s.unit, len(self.uploads)), ("0badcafe/429:1001", 1))
        self.assertIn("--memory=ufs", self.args["argv"])
        self.assertEqual(self.args["--serial_number"], "QUSB_SN:0BADCAFE")
        s.close()
        self.mode = "firehose"                                       # after a lost cable: our own loader still runs
        self.assertEqual((self.open().unit, len(self.uploads)), ("0badcafe/429:1001", 1))
        with self.assertRaises(session.SessionError):                # another unit whose loader we did not start
            self.open(["QUSB_SN:0BADF00D"])

    def test_nothing_is_sent_to_strangers(self):
        for hwid in ("0014d0e100000001", None):
            self.hwid = hwid
            with self.assertRaisesRegex(session.SessionError, "not a Boox Palma"):
                self.open()
        self.hwid = device.PROFILE["hwid"]
        for mode, words in (("firehose", "did not start"), ("error", "does not answer")):
            self.mode = mode
            with self.assertRaisesRegex(session.SessionError, words):
                self.open()
        self.mode = "sahara"
        for seen in ([], ["a", "b"]):
            with self.assertRaisesRegex(session.SessionError, "exactly one"):
                self.open(seen)
        with self.assertRaisesRegex(session.SessionError, "loader file"):
            self.open(sha="0" * 64)
        self.assertEqual(self.uploads, [])

    def test_a_restart_forgets_the_running_loader(self):
        s = self.open()
        s.fh.cmd_reset = lambda mode: True
        self.assertTrue(s.reset())
        self.mode = "firehose"
        with self.assertRaises(session.SessionError):
            self.open()


if __name__ == "__main__":
    unittest.main()
