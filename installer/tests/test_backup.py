# SPDX-License-Identifier: AGPL-3.0-only
"""The backup: complete, proved, resumable only while the Palma was not used, refused when anything is off."""
import shutil
import unittest

from common import SMALL, Bench, backup, simdev, stock_palma


class BackUp(Bench):
    def folder(self):
        return next(self.kit.backups.iterdir())

    def holds_the_palma(self):
        r = backup.Reader(self.folder())
        self.addCleanup(r.close)
        for lun, d in enumerate(self.p.disks):
            self.assertEqual(r.read(lun, 0, d.size), d.read(0, d.size))
        r.close()                                            # Windows does not delete a folder with an open file in it

    def test_every_byte_with_and_without_the_checksum(self):
        for how in ("right", "none", "wrong", "area 0"):
            shutil.rmtree(self.kit.backups, ignore_errors=True)
            self.p.checksum = how
            self.assertTrue(self.do("back_up"), self.ui.text)
            self.holds_the_palma()
            m = backup.verify(self.folder())
            proved = {p["lun"]: p["proved"] for p in m["parts"].values()}
            self.assertEqual(proved[4], "checksum" if how == "right" else "read twice", how)
        self.assertEqual(self.p.writes, [])
        self.assertFalse((self.folder() / backup.MARKER).exists())

    def test_dropped_cable_carries_on(self):
        self.p.checksum = "none"
        self.assertFalse(self.do("back_up", fault={"reads": {94: "lose"}}))
        f = self.folder()
        self.assertTrue((f / backup.MARKER).exists())
        done = set(backup.load(f)["parts"])
        self.assertTrue(done)
        self.assertFalse(self.do("restore"))                                    # it is not offered
        self.assertTrue(self.do("back_up"), self.ui.text)
        self.assertIn("carrying on", self.ui.text)
        self.assertEqual(self.folder(), f)
        self.assertEqual(len(list(self.kit.backups.iterdir())), 1)
        self.holds_the_palma()

    def test_used_in_between_starts_again(self):
        self.p.checksum = "none"
        self.assertFalse(self.do("back_up", fault={"reads": {94: "lose"}}))
        first = self.folder()
        self.p.set("metadata", b"mounted again", 4096)
        real, backup_name = backup.time.strftime, "palma-later"
        import palma

        class Later:
            strftime = staticmethod(lambda f, *a: backup_name if f.startswith("palma-") else real(f, *a))

            def __getattr__(self, n):
                return getattr(backup.time, n)
        palma.time, keep = Later(), palma.time
        self.addCleanup(setattr, palma, "time", keep)
        self.assertTrue(self.do("back_up"), self.ui.text)
        self.assertNotIn("carrying on", self.ui.text)
        self.assertTrue((first / backup.MARKER).exists())
        self.assertFalse((self.kit.backups / backup_name / backup.MARKER).exists())

    def test_a_part_damaged_while_stopped_is_read_again(self):
        self.p.checksum = "none"
        self.assertFalse(self.do("back_up", fault={"reads": {94: "lose"}}))
        f = self.folder()
        (f / next(iter(backup.load(f)["parts"]))).write_bytes(b"rubbish")
        self.assertTrue(self.do("back_up"), self.ui.text)
        self.holds_the_palma()

    def test_refused_reads_are_asked_again_and_short_ones_end_it(self):
        self.assertTrue(self.do("back_up", fault={"reads": {90: "refuse", 91: "refuse"}}), self.ui.text)
        shutil.rmtree(self.kit.backups)
        self.kit.verified.clear()
        self.assertFalse(self.do("back_up", fault={"reads": {90: "short"}}))
        self.assertIn("connection to the Palma was lost", self.ui.text)
        shutil.rmtree(self.kit.backups, ignore_errors=True)
        self.assertFalse(self.do("back_up", fault={"reads": dict.fromkeys(range(90, 94), "refuse")}))
        self.assertIn("connection to the Palma was lost", self.ui.text)

    def test_two_reads_that_differ_refuse(self):
        self.p.checksum = "none"
        real = simdev.PretendSession._read_raw

        def read(self_, lun, start, n):
            data = real(self_, lun, start, n)
            return data[:-1] + bytes([self_.nr % 251]) if lun == 4 and n > 1000 else data
        simdev.PretendSession._read_raw = read
        self.addCleanup(setattr, simdev.PretendSession, "_read_raw", real)
        self.assertFalse(self.do("back_up"))
        self.assertIn("two reads of the same place differ", self.ui.text)
        self.assertTrue((self.folder() / backup.MARKER).exists())

    def test_too_little_space(self):
        import collections
        real = shutil.disk_usage
        shutil.disk_usage = lambda _: collections.namedtuple("u", "total used free")(1 << 40, 1 << 40, 1 << 29)
        self.addCleanup(setattr, shutil, "disk_usage", real)
        self.assertFalse(self.do("back_up"))
        self.assertIn("needs about 1 GB on this computer; 0 GB are free", self.ui.text)
        self.assertEqual(list(self.folder().glob("*.gz")), [])

    def test_full_disk_on_the_way(self):
        real = backup.gzip.GzipFile.write

        def write(self_, data):
            raise OSError(28, "No space left on device")
        backup.gzip.GzipFile.write = write
        self.addCleanup(setattr, backup.gzip.GzipFile, "write", real)
        self.assertFalse(self.do("back_up"))
        self.assertIn("No space left", self.ui.text)

    def test_reopening_notices_everything(self):
        self.back_up()
        f = self.folder()
        backup.verify(f)
        text = (f / "manifest.json").read_text()
        for old, new in (('"area5.000.img.gz"', '"area5.001.img.gz"'), ('"lun": 5', '"lun": 4'), ('"finished"', '"finishe"'), ("palma1", "another")):
            self.assertIn(old, text)
            (f / "manifest.json").write_text(text.replace(old, new, 1))
            with self.assertRaises((backup.BackupError, FileNotFoundError)):
                backup.verify(f)
        (f / "manifest.json").write_text(text)
        part = f / "area1.000.img.gz"
        part.rename(self.root / "elsewhere")
        part.symlink_to(self.root / "elsewhere")
        with self.assertRaises(Exception):
            backup.verify(f)

    def test_two_units_are_told_apart(self):
        self.back_up()
        self.use(simdev.Palma(SMALL, serial=stock_palma().chip, seed=2))        # the same chip serial, other storage
        self.assertEqual(backup.find(self.kit.backups, self.plug().unit), [])


if __name__ == "__main__":
    unittest.main()
