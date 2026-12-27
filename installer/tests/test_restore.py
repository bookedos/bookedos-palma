# SPDX-License-Identifier: AGPL-3.0-only
"""Restore: exactly the backup again, protected parts only by name, never-written parts never, and stopped anywhere."""
import unittest

from common import SMALL, Bench, device, session, simdev, writer


class Restore(Bench):
    def setUp(self):
        super().setUp()
        self.back_up()

    def use_it(self):
        """What a week of BookedOS leaves behind, protected parts aside."""
        for name in ("super", "metadata", "vbmeta_b"):
            self.p.set(name, b"\x5a" * 5000)
        self.p.set("userdata", b"\xa5" * (6 << 20), 1 << 20)
        self.p.set("super", simdev.super_head(b"bookedos"))
        self.p.set("super", b"another system", 5 << 20)

    def test_nothing_differs_nothing_written(self):
        self.assertTrue(self.do("restore", "1", "n"), self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_back_to_the_backup(self):
        for how in ("right", "none"):
            self.p.writes.clear()
            self.p.checksum = how
            self.use_it()
            self.assertTrue(self.do("restore", "1", "RESTORE", "y"), self.ui.text)
            self.assertEqual(self.p.snapshot(), self.stock)
            w = self.p.where
            self.only_wrote([w["super"], w["metadata"], w["vbmeta_b"], w["userdata"]])
            head = (*w["super"][:2], device.HEAD)
            self.assertEqual((self.p.writes[0], self.p.writes[-1]), (head, head))
        self.assertEqual(self.p.restarts, 2)

    def test_never_written_parts_that_differ_stop_it(self):
        lun4 = SMALL["luns"][4]["blocks"]
        for name, words in (("xbl_a", "xbl_a"), ("modem_b", "modem_b"), ("splash", "splash"), (None, "between partitions")):
            self.p = self.p.clone()
            self.use(self.p)
            self.use_it()
            undo = None
            if name:
                undo = self.p.get(name)
                self.p.set(name, b"changed")
            else:
                self.p.disks[4].write((lun4 - 20) * 4096, b"changed")
            self.assertFalse(self.do("restore", "1"))
            self.assertIn(words, self.ui.text)
            self.assertEqual(self.p.writes, [])
            if name:
                self.p.set(name, undo)

    def test_flags_changed_by_failed_starts_do_not_stop_it(self):
        """A start that failed can change a slot's flags in the partition table. That is when a restore is needed most: it
        goes on, says so, and leaves the table alone."""
        for bits, warned in ((1 << 51, False), (1 << 55, True), (1 << 54, True)):
            with self.subTest(bits=bits):
                self.setUp()
                self.use_it()
                simdev.write_gpt(self.p.disks[4], SMALL["luns"][4], lambda n, a: a ^ bits if n == "boot_b" else a)
                self.assertTrue(self.do("check"), self.ui.text)
                size = self.p.disks[4].size
                table = [(0, 6 * 4096), (size - 5 * 4096, 5 * 4096)]
                before = [self.p.disks[4].read(*t) for t in table]
                given_up = bits == 1 << 55
                if given_up:                                         # nor by looking and leaving, however the program was started
                    self.kit.leave()
                    self.assertIn("stays in EDL mode", self.ui.text)
                self.assertTrue(self.do("restore", "1", "RESTORE", *(() if given_up else ("n",))), self.ui.text)
                self.assertIn("notes about past starts", self.ui.text)
                self.assertEqual("not starting well" in self.ui.text, warned)
                self.ui.lines = []
                self.ui.answers = [] if given_up else ["n"]
                self.kit.leave()                                     # no restart is offered when it could not start
                self.assertEqual(self.p.restarts, 0)
                self.assertEqual([self.p.disks[4].read(*t) for t in table], before)
                for lun, off, n in self.p.writes:
                    self.assertFalse(lun == 4 and any(off < o + k and o < off + n for o, k in table))
                w = self.p.where
                for n in ("super", "metadata", "vbmeta_b"):
                    self.assertEqual(self.p.get(n), simdev.Palma(SMALL).get(n), n)

    def test_any_other_change_to_the_table_still_stops_it(self):
        """The same place in the table, but a bit that is not a start-up flag."""
        self.use_it()
        simdev.write_gpt(self.p.disks[4], SMALL["luns"][4], lambda n, a: a ^ 1 << 60 if n == "boot_b" else a)
        self.assertFalse(self.do("restore", "1"))
        self.assertIn("partition tables", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_install_waits_for_a_system_marked_good(self):
        simdev.write_gpt(self.p.disks[4], SMALL["luns"][4], lambda n, a: a | 1 << 55 if n == "boot_b" else a)
        self.assertFalse(self.do("install"))
        self.assertIn("not starting well", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_protected_parts_each_by_name(self):
        self.use_it()
        for n in ("persist", "misc", "modemst1"):
            self.p.set(n, b"changed since", 4096)
        for answers in (("1", ""), ("1", "yes"), ("1", "misc", "misc"), ("1", "misc", "modemst1", "RESTORE")):
            self.assertFalse(self.do("restore", *answers))
            self.assertEqual(self.p.writes, [])
        kept, before = self.p.get("persist"), self.p.snapshot()
        self.assertTrue(self.do("restore", "1", "misc", "modemst1", "KEEP", "RESTORE", "n"), self.ui.text)
        self.assertIn("except what you kept: persist", self.ui.text)
        self.assertEqual(self.p.get("persist"), kept)
        w = self.p.where
        self.only_wrote([w[n] for n in ("super", "metadata", "vbmeta_b", "userdata", "misc", "modemst1")], before)
        self.p.set("persist", simdev.Palma(SMALL).get("persist"))
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_a_part_that_was_being_put_back_can_no_longer_be_kept(self):
        """Half of it is the backup's by then: leaving it so would be neither the old one nor the new one."""
        self.use_it()
        self.p.set("persist", b"changed since", self.p.where["persist"][2] - 4096)      # in the half that does not get written
        self.assertFalse(self.do("restore", "1", "persist", "RESTORE", fault={"lose_write": (2, "half")}))
        self.assertFalse(self.do("restore", "1", "RESTORE", fault={"lose_write": (1, "after")}))     # stopped again, before it got there
        self.assertIn("persist (factory calibration and secure storage) was being put back", self.ui.text)
        self.assertTrue(self.do("restore", "1", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_a_restore_that_only_missed_its_last_check_forces_nothing_later(self):
        """Everything was written, the table too: the Palma starts, and what it does then to persist is its own again."""
        self.use_it()
        self.p.set("persist", b"changed since", 4096)
        real, n = writer.compare, []

        def compare(*a, **k):
            n.append(1)
            if len(n) == 2:
                raise session.SessionLost("the cable")
            return real(*a, **k)
        writer.compare = compare
        self.addCleanup(setattr, writer, "compare", real)
        self.assertFalse(self.do("restore", "1", "persist", "RESTORE"))
        writer.compare = real
        self.assertEqual(self.p.snapshot(), self.stock)
        self.p.set("persist", b"a newer counter", 4096)
        self.assertTrue(self.do("restore", "1", "KEEP", "n"), self.ui.text)
        self.assertEqual(self.p.get("persist", 4096 + 15)[4096:], b"a newer counter")
        self.assertIsNone(writer.unfinished(self.kit.jobs))

    def test_a_half_written_part_is_said_so_from_another_folder(self):
        self.use_it()
        self.p.set("persist", b"changed since", self.p.where["persist"][2] - 4096)
        self.assertFalse(self.do("restore", "1", "persist", "RESTORE", fault={"lose_write": (2, "half")}))
        import shutil
        shutil.rmtree(self.kit.jobs)
        self.assertFalse(self.do("restore", "1", ""))
        self.assertIn("half of it may be written: put it back", self.ui.text)
        self.assertNotIn("Suggested: KEEP", self.ui.text)

    def test_the_writer_itself_refuses_what_was_not_confirmed(self):
        s = self.plug()
        st = device.check(s, SMALL)
        cl = device.classify(st["parts"], st["sizes"], SMALL)
        job = writer.Job(self.kit.jobs, "restore", s.unit)
        self.addCleanup(job.close)
        for name in ("misc", "xbl_a"):
            p = st["parts"][name]
            cls = next(c for *_, c, n in cl if n == name)
            for claimed in (cls, "ordinary"):                                    # even when it comes mislabelled
                with self.assertRaises(writer.WriteError):
                    writer.restore(s, st, None, job, [(name, claimed, p["lun"], p["offset"], 4096)])
        self.assertEqual(self.p.writes, [])

    def test_wrong_read_back_stops(self):
        self.use_it()
        self.assertFalse(self.do("restore", "1", "RESTORE", fault={"bad_write": 3}))
        self.assertIn("did not read back", self.ui.text)
        self.assertEqual(len(self.p.writes), 3)
        self.assertFalse(self.do("install"))                                     # only a restore settles a stopped restore
        self.assertIn("a restore was stopped halfway", self.ui.text)
        self.assertTrue(self.do("restore", "1", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_a_reset_that_would_wipe_what_is_put_back_is_asked_about(self):
        for old in self.kit.backups.iterdir():
            old.rename(self.kit.backups.with_name("put-away"))
        self.p.set("misc", b"boot-recovery")
        self.assertTrue(self.do("back_up"))
        self.assertIn("the backup will hold it too", self.ui.text)
        which = "1"
        self.assertFalse(self.do("restore", which, "n"), self.ui.text)                   # the same on both: still said
        self.assertIn("waiting in this backup", self.ui.text)
        self.p.set("misc", bytes(32))
        self.assertFalse(self.do("restore", which, "misc", "n"), self.ui.text)
        self.assertTrue(self.do("restore", which, "KEEP", "n"), self.ui.text)            # the Palma's own is clean
        self.assertEqual(self.p.writes, [])

    def test_lost_while_comparing_wrote_nothing(self):
        self.use_it()
        self.p.checksum = "none"
        self.assertFalse(self.do("restore", "1", fault={"reads": {40: "lose"}}))
        self.assertEqual(self.p.writes, [])
        self.assertIsNone(writer.unfinished(self.kit.jobs))


def _case(k, how):
    def test(self):
        self.use_it()
        self.assertFalse(self.do("restore", "1", "RESTORE", fault={"lose_write": (k, how)}), self.ui.text)
        self.assertIn("connection to the Palma was lost", self.ui.text)
        self.assertTrue(self.do("check"))
        nothing, whole = (k, how) == (1, "before"), k == LAST and how == "after"
        self.assertIn("own system" if nothing else "last check of its restore" if whole else "unfinished install or restore", self.ui.text)
        same = self.p.snapshot() == self.stock
        self.assertTrue(self.do("restore", "1", *(() if same else ("RESTORE",)), "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)
        self.assertIsNone(writer.unfinished(self.kit.jobs))
    return test


LAST = 6                                         # clear, super's body, metadata, userdata, vbmeta_b, table


class Interrupted(Restore):
    def test_count(self):
        self.use_it()
        self.assertTrue(self.do("restore", "1", "RESTORE", "n"), self.ui.text)
        self.assertEqual(len(self.p.writes), LAST)


for _n in [n for n in dir(Restore) if n.startswith("test_")]:
    setattr(Interrupted, _n, None)                # this class only borrows the set-up
for _k in range(1, LAST + 1):
    for _how in ("before", "half", "after"):
        setattr(Interrupted, f"test_write_{_k}_{_how}", _case(_k, _how))

if __name__ == "__main__":
    unittest.main()
