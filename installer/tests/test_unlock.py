# SPDX-License-Identifier: AGPL-3.0-only
"""The lock mark on a pretend Palma. What a real bootloader makes of it, no test here can tell."""
import shutil
import unittest

from common import SMALL, Bench, simdev


class Unlock(Bench):
    def setUp(self):
        super().setUp()
        self.use(simdev.Palma(SMALL, unlocked=0))

    def use(self, dev):
        super().use(dev)
        self.proved = False

    def only_the_mark(self):
        lun, off, n = self.p.where["devinfo"]
        self.only_wrote([(lun, off, n)])
        self.assertEqual(self.p.get("devinfo"), b"ANDROID-BOOT!\1\1".ljust(n, b"\0"))

    def test_unlock_then_install_only_after_the_palma_says_so(self):
        self.assertFalse(self.do("install"))
        self.assertIn("Unlock the bootloader", self.ui.text)
        self.assertTrue(self.do("unlock", "y", "UNLOCK", "y"), self.ui.text)
        self.only_the_mark()
        self.assertEqual((len(self.p.writes), self.p.restarts), (1, 1))
        for word in ("", "green", "yellow"):
            self.assertFalse(self.do("install", word))
            self.assertIn("nothing was written", self.ui.text)
        self.assertEqual(len(self.p.writes), 1)
        self.p.set("metadata", b"after the reset", 4096)
        next(self.kit.backups.iterdir()).rename(self.kit.backups / "the-first")         # two within one second share a name
        self.assertTrue(self.do("install", "orange", "y", "y", "ERASE", "n"), self.ui.text)
        self.assertTrue(self.do("install", "n", "ERASE", "n"), self.ui.text)            # not asked again

    def test_a_version_bookedos_cannot_go_onto_is_never_unlocked(self):
        at, _ = simdev.STOCK_VENDOR[1]
        self.p.set("super", b"another version", at + 4096)
        self.assertFalse(self.do("unlock"))                                             # before the backup, before UNLOCK is asked
        self.assertIn("not the version", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_what_install_would_refuse_is_never_unlocked(self):
        self.p.set("recovery_b", bytes(64), self.p.where["recovery_b"][2] - 64)
        self.assertFalse(self.do("unlock"))
        self.assertIn("could not be installed on it afterwards", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_what_keep_costs_is_said(self):
        self.assertTrue(self.do("unlock", "y", "UNLOCK", "n"), self.ui.text)
        self.assertTrue(self.do("restore", "1", "KEEP", "n"), self.ui.text)
        self.assertIn("This backup is of the locked Palma. With KEEP it stays unlocked", self.ui.text)
        self.use(simdev.Palma(SMALL))
        shutil.rmtree(self.kit.backups, ignore_errors=True)
        self.assertTrue(self.do("back_up"))
        self.p.set("devinfo", b"ANDROID-BOOT!\0\0")
        self.assertTrue(self.do("restore", "1", "KEEP", "n"), self.ui.text)
        self.assertIn("This backup is of the unlocked Palma. With KEEP it stays locked", self.ui.text)

    def test_an_unlocked_one_is_left_alone(self):
        self.use(simdev.Palma(SMALL))
        self.assertTrue(self.do("unlock"))
        self.assertEqual(self.p.writes, [])

    def test_nothing_without_a_backup_and_the_word(self):
        for answers in (("n",), ("y", "unlock"), ("",)):
            self.assertFalse(self.do("unlock", *answers))
            self.assertEqual(self.p.writes, [])

    def test_a_mark_no_folder_can_vouch_for_is_asked_about(self):
        """Unlocked with another copy of this folder: its record is not here, the mark in the storage is."""
        self.use(simdev.Palma(SMALL))
        self.assertFalse(self.do("install", ""))
        self.assertIn("getprop ro.boot.verifiedbootstate", self.ui.text)
        self.assertEqual(self.p.writes, [])
        self.assertTrue(self.do("install", "orange", "y", "ERASE", "n"), self.ui.text)

    def test_no_bookedos_onto_a_palma_that_would_be_locked(self):
        self.use(simdev.Palma(SMALL))
        self.assertTrue(self.do("install", "orange", "y", "ERASE", "n"), self.ui.text)
        next(self.kit.backups.iterdir()).rename(self.kit.backups / "boox")
        self.assertTrue(self.do("back_up"), self.ui.text)
        self.p.set("devinfo", b"ANDROID-BOOT!\0\1")
        now = self.p.snapshot()
        which = str(1 + [m["system"] for _, m in __import__("backup").find(self.kit.backups, self.kit.s.unit)].index("BookedOS"))
        self.assertFalse(self.do("restore", which, "KEEP"))
        self.assertIn("would be locked", self.ui.text)
        self.assertEqual(self.p.snapshot(), now)
        self.assertTrue(self.do("restore", which, "devinfo", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.get("devinfo")[13], 1)

    def test_strange_mark(self):
        for bad in (b"ANDROID-BOOT!\2\1", b"SOMETHING ELSE", b"ANDROID-BOOT!\0\7"):
            self.use(simdev.Palma(SMALL, unlocked=0))
            self.p.set("devinfo", bad)
            self.do("unlock", *(("y", "UNLOCK") if bad[13] == 0 else ()))
            self.assertEqual(self.p.writes, [], bad)
            self.assertIn("nothing was written", self.ui.text)

    def test_stopped_at_the_write(self):
        for fault in ({"lose_write": (1, "before")}, {"lose_write": (1, "after")}, {"bad_write": 1}, {"dropped_write": 1}):
            with self.subTest(fault):
                self.use(simdev.Palma(SMALL, unlocked=0))
                shutil.rmtree(self.kit.backups, ignore_errors=True)
                self.assertFalse(self.do("unlock", "y", "UNLOCK", fault=fault))
                self.assertFalse(self.do("install", *(("",) if self.p.get("devinfo")[13] else ())))      # it asks, whatever landed
                damaged, landed = "bad_write" in fault, fault == {"lose_write": (1, "after")}
                old = next(self.kit.backups.iterdir())
                old.rename(old.with_name("the-first"))                                  # two within one second share a name
                self.assertEqual(self.do("back_up"), not damaged, self.ui.text)          # a damaged mark never gets into a backup
                self.ui.lines, self.ui.answers = [], [] if damaged else ["n"]          # untouched or landed: it can start
                self.kit.leave()
                self.assertEqual("lock mark was not read back" in self.ui.text, damaged)
                self.assertTrue(self.do("unlock", *(() if landed else ("UNLOCK",)), "n"), self.ui.text)
                self.assertIn("getprop", self.ui.text)                        # what comes next is said this time too
                self.only_the_mark()

    def test_a_damaged_mark_is_put_right_or_back(self):
        for then in ("unlock", "restore"):
            self.use(simdev.Palma(SMALL, unlocked=0))
            shutil.rmtree(self.root / ".state", ignore_errors=True)
            first = () if self.kit.backups.exists() else ("y",)
            self.assertFalse(self.do("unlock", *first, "UNLOCK", fault={"lose_write": (1, "before")}))
            self.p.set("devinfo", b"ANDROID-BOOT!\x07\x09")
            self.assertFalse(self.do("install"))
            self.kit.leave()
            self.assertEqual(self.p.restarts, 0)
            if then == "unlock":
                shutil.rmtree(self.kit.backups)                              # repaired from what was kept, not from the backup
                self.assertTrue(self.do("unlock", "UNLOCK", "n"), self.ui.text)
                self.only_the_mark()
            else:
                self.assertTrue(self.do("restore", "1", "KEEP"), self.ui.text)
                self.assertIn("stays in EDL mode", self.ui.text)
                self.assertTrue(self.do("restore", "1", "devinfo", "RESTORE", "n"), self.ui.text)
                self.assertEqual(self.p.snapshot(), self.stock)

    def test_used_after_a_try_that_never_landed(self):
        self.assertFalse(self.do("unlock", "y", "UNLOCK", fault={"lose_write": (1, "before")}))
        self.p.set("metadata", b"used since", 4096)
        self.assertFalse(self.do("unlock", "n", ""))
        self.assertIn("was used since its last backup", self.ui.text)

    def test_no_unlock_of_a_system_that_does_not_start(self):
        simdev.write_gpt(self.p.disks[4], SMALL["luns"][4], lambda n, a: a | 1 << 55 if n == "boot_b" else a)
        self.assertFalse(self.do("unlock"))
        self.assertEqual(self.p.writes, [])

    def test_restore_puts_the_lock_back_only_by_name(self):
        self.assertTrue(self.do("unlock", "y", "UNLOCK", "n"))
        self.assertFalse(self.do("restore", "1", ""))
        self.assertTrue(self.do("restore", "1", "KEEP", "n"))
        self.only_the_mark()
        self.assertTrue(self.do("restore", "1", "devinfo", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)


if __name__ == "__main__":
    unittest.main()
