# SPDX-License-Identifier: AGPL-3.0-only
"""The kit around the jobs: the payload tool, the loader file, the fresh metadata, the log, the words, the dry run."""
import gzip
import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from common import HERE, SMALL, device, palma, session, simdev, writer

import diag          # noqa: E402
import make_payload  # noqa: E402

KIT = HERE.parent


class Folder(unittest.TestCase):
    def setUp(self):
        self.d = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.d, ignore_errors=True)

    def outdir(self):
        """What build-palma-super.py leaves: raw images and a manifest with its own long paths."""
        o = self.d / "out"
        img, vb = simdev.pretend_payload(o, SMALL)
        (o / "super.img").write_bytes(img)
        (o / "vbmeta_b-disabled.img").write_bytes(vb)
        (o / "manifest.json").write_text(json.dumps({"images": {
            "super": {"file": "/somewhere/else/super.img", "size": len(img), "sha256": hashlib.sha256(img).hexdigest()},
            "vbmeta_b": {"file": "/somewhere/else/vbmeta_b-disabled.img", "size": len(vb), "sha256": hashlib.sha256(vb).hexdigest()}}}))
        return o, img

    def test_make_payload(self):
        o, img = self.outdir()
        make_payload.make(o, self.d / "payload", "BookedOS test", "1", SMALL)
        text = (self.d / "payload" / "manifest.json").read_text()
        self.assertNotIn("somewhere", text)
        p = writer.Payload(self.d / "payload")
        self.assertEqual((p.name, p.build, p.m["device"]), ("BookedOS test", "1", "palma1"))
        at, n = simdev.NEW_VENDOR[0]
        shipped = gzip.decompress((self.d / "payload" / "super.img.gz").read_bytes())
        self.assertEqual(shipped, img[:at] + bytes(n) + img[at + n:])                # Boox's files are never in what is handed out
        with self.assertRaisesRegex(writer.WriteError, "not taken from the backup"):
            p.read_super(0, len(img))
        stock = simdev.Palma(SMALL).get("super")
        p.use_vendor(lambda off, k: stock[off:off + k], "the backup")
        self.assertEqual(p.read_super(0, len(img)), img)
        self.assertEqual(b"".join(p.read_super(k, min(70000, len(img) - k)) for k in range(0, len(img), 70000)), img)
        with self.assertRaises(SystemExit):                          # never over an image that is there
            make_payload.make(o, self.d / "payload", "x", "2", SMALL)

    def test_make_payload_refuses_a_changed_or_misfit_image(self):
        o, img = self.outdir()
        with self.assertRaisesRegex(SystemExit, "does not fit"):
            make_payload.make(o, self.d / "p1", "x", "1")            # the real Palma's super is larger
        (o / "super.img").write_bytes(img[:-1] + b"x")
        with self.assertRaisesRegex(SystemExit, "does not match"):
            make_payload.make(o, self.d / "p2", "x", "1", SMALL)
        for p in ("p1", "p2"):
            self.assertFalse((self.d / p / "manifest.json").exists())

    def test_loader_only_by_its_hash_and_never_from_the_network_by_itself(self):
        cache = self.d / "state" / "loader.bin"
        cache.parent.mkdir()
        (self.d / "a.bin").write_bytes(b"not it")
        self.assertIsNone(palma.find_loader(self.d, cache))
        self.addCleanup(setattr, palma, "LOADER_SHA", palma.LOADER_SHA)
        palma.LOADER_SHA = hashlib.sha256(b"the loader").hexdigest()
        (self.d / "b.elf").write_bytes(b"the loader")
        self.assertEqual(palma.find_loader(self.d, cache), cache)
        (self.d / "b.elf").unlink()
        self.assertEqual(palma.find_loader(self.d, cache).read_bytes(), b"the loader")
        palma.LOADER_SHA, asked = "0" * 64, []
        for name, value in (("usb_devices", lambda: ["one"]), ("fetch_loader", lambda c: self.fail("fetched without a yes"))):
            self.addCleanup(setattr, palma, name, getattr(palma, name))
            setattr(palma, name, value)
        ui = palma.Ui()
        ui.say, ui.ask = lambda *a: asked.append(a[0]), lambda p: "n"
        with self.assertRaisesRegex(session.SessionError, "the loader is missing"):
            palma.connect(ui, self.d)
        self.assertIn("One small file is missing", "\n".join(asked))

    def test_runtime_missing_is_said(self):
        self.addCleanup(setattr, palma, "RUNTIME", palma.RUNTIME)
        palma.RUNTIME = self.d
        with self.assertRaisesRegex(session.SessionError, "not complete"):
            palma.usb_devices()


class Pieces(unittest.TestCase):
    def test_fresh_metadata_is_a_clean_empty_ext4_of_the_right_size(self):
        m = gzip.decompress(writer.FRESH_METADATA.read_bytes())
        size = next(c for n, _, c, _ in device.PROFILE["luns"][0]["partitions"] if n == "metadata") * device.BLOCK
        self.assertEqual(len(m), size)
        sb = m[1024:2048]
        self.assertEqual((sb[56:58], int.from_bytes(sb[4:8], "little"), int.from_bytes(sb[58:60], "little")), (b"\x53\xef", 4096, 1))
        self.assertFalse(int.from_bytes(sb[96:100], "little") & 4)   # no journal to recover

    def test_log_holds_no_serials(self):
        for s in ("QUSB_BULK_CID:041C_SN:0BADCAFE", "0badcafe/429:123456789", "Serial: 0x0badcafe", "serial_num 123456789 serial_num: 123456789"):
            out = diag.scrub(s)
            self.assertFalse(re.search(r"(?i)0badcafe|: 123456789|:123456789", out), out)

    def test_words_and_files(self):
        """What ships names no other model, no person, no computer, and has no em dash."""
        other = re.compile("Go" + r"\s?7|/Vol" + r"umes/|/Us" + r"ers/\w+/|\u2014|\u2013")
        for f in KIT.rglob("*"):
            if f.is_file() and f.suffix in (".py", ".md", ".sh", ".bat", ".command", ".json") and not {"payload", "logs", "backups", ".state"} & set(f.relative_to(KIT).parts):
                self.assertIsNone(other.search(f.read_text(encoding="utf-8")), f.name)
        for f in ("Start on Mac.command", "start-on-linux.sh"):
            self.assertEqual(subprocess.run(["sh", "-n", str(KIT / f)]).returncode, 0)

    def test_dry_run_of_all_five(self):
        r = subprocess.run([sys.executable, "-I", str(KIT / "palma.py"), "--dry-run"], input="1\n2\n3\norange\nERASE\ny\n4\n1\nRESTORE\ny\n5\n6\n",
                           capture_output=True, text=True, timeout=120)
        self.assertEqual((r.returncode, r.stderr), (0, ""))
        for words in ("bootloader unlocked", "backup complete", "every byte of it was checked", "exactly as in the backup", "already unlocked"):
            self.assertIn(words, r.stdout)
        self.assertNotIn("[!!]", r.stdout)

    def test_one_at_a_time(self):
        if sys.platform == "win32":
            self.skipTest("another lock there")
        with tempfile.TemporaryDirectory() as td:
            code = ("import sys, pathlib; sys.path.insert(0, sys.argv[1]); import palma; palma.Path = lambda *a: pathlib.Path(sys.argv[2])\n"
                    "with palma.OneAtATime():\n try:\n  palma.OneAtATime().__enter__()\n except palma.session.SessionError: print('held')")
            r = subprocess.run([sys.executable, "-B", "-c", code, str(KIT), td], capture_output=True, text=True)
            self.assertEqual(r.stdout.strip(), "held", r.stderr)


if __name__ == "__main__":
    unittest.main()
