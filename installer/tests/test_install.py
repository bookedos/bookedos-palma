# SPDX-License-Identifier: AGPL-3.0-only
"""Install on a pretend Palma: the whole way, and stopped before, inside and after every single write."""
import json
import shutil
import unittest

from common import SMALL, WRITES, Bench, backup, device, payload, payload_dir, simdev, stock_palma, writer


class Install(Bench):
    def test_whole_way(self):
        self.assertTrue(self.do("install", "y", "ERASE", "y"), self.ui.text)          # takes the backup itself
        self.installed()
        self.assertEqual((self.p.restarts, len(self.p.writes)), (1, WRITES))
        self.assertEqual(self.p.writes[0], (*self.p.where["super"][:2], device.HEAD))
        self.assertEqual(self.p.writes[-1], self.p.writes[0])                          # the table: cleared first, written last
        self.assertIsNone(writer.unfinished(self.kit.jobs))

    def test_nothing_written_without_a_backup_or_the_word(self):
        for answers in (("n",), ("y", "erase"), ("",)):
            self.assertFalse(self.do("install", *answers))
            self.assertEqual(self.p.writes, [])

    def test_backup_of_another_unit_does_not_count(self):
        self.back_up()
        self.use(simdev.Palma(SMALL, serial="0badf00d", seed=2))
        self.assertFalse(self.do("install", "n"))
        self.assertIn("A finished backup of this Palma is needed", self.ui.text)
        self.assertFalse(self.do("restore"))
        self.assertIn("another Palma", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_damaged_or_unfinished_backup_stops_it(self):
        self.back_up()
        f = next(self.kit.backups.iterdir())
        part = f / "area4.000.img.gz"
        good = part.read_bytes()
        part.write_bytes(good[:-9] + b"x" + good[-8:])
        self.kit.verified.clear()
        self.assertFalse(self.do("install"))
        self.assertIn("damaged", self.ui.text)
        part.write_bytes(good)
        (f / backup.MARKER).write_text("")
        self.assertFalse(self.do("install", "n"))
        self.assertEqual(self.p.writes, [])

    def test_used_since_the_backup_is_said(self):
        self.back_up()
        self.p.set("metadata", b"mounted again", 4096)
        self.assertFalse(self.do("install", "n", ""))
        self.assertIn("was used since its last backup", self.ui.text)

    def test_wrong_payloads(self):
        self.back_up()
        d = self.root / "payload"
        for what in ("device", "sha256", "missing", "size", "flags"):
            shutil.rmtree(d, ignore_errors=True)
            shutil.copytree(payload_dir(), d)
            m = json.loads((d / "manifest.json").read_text())
            if what == "device":
                m["device"] = "another"
            elif what == "sha256":
                m["files"]["super"]["sha256"] = "0" * 64
            elif what == "size":
                m["files"]["vbmeta_b"]["size"] = 4096
            elif what == "missing":
                (d / "super.img.gz").unlink()
            else:
                import hashlib
                v = simdev.vbmeta(0)
                (d / "vbmeta_b.img").write_bytes(v)
                m["files"]["vbmeta_b"]["sha256"] = hashlib.sha256(v).hexdigest()
            (d / "manifest.json").write_text(json.dumps(m))
            self.kit.payload_dir = d
            self.assertFalse(self.do("install"), what)
        self.assertEqual(self.p.writes, [])

    def test_wrong_read_back_stops_and_is_finished_later(self):
        self.back_up()
        for k in range(1, WRITES + 1):
            for kind in ("bad_write", "dropped_write"):
                with self.subTest(write=k, kind=kind):
                    dev = stock_palma().clone()
                    self.use(dev)
                    shutil.rmtree(self.kit.jobs, ignore_errors=True)
                    # a dropped write is only seen where it would have changed something, and here all of them do
                    self.assertFalse(self.do("install", "ERASE", fault={kind: k}), self.ui.text)
                    self.assertIn("did not read back", self.ui.text)
                    self.assertEqual(len(dev.writes), k)                                # nothing after it
                    self.assertEqual(dev.restarts, 0)
                    nothing = (k, kind) == (1, "dropped_write")                          # then it is an install like the first
                    self.assertTrue(self.do("install", "ERASE" if nothing else "FINISH", "n"), self.ui.text)
                    self.installed()

    def test_changed_partition_table_after_the_writes_is_noticed(self):
        self.back_up()
        real, dev = writer.Writer.run, self.p

        def run(self_, *a, **kw):
            real(self_, *a, **kw)
            area = SMALL["luns"][4]
            simdev.write_gpt(dev.disks[4], area, lambda n, a: a | 1 << 55 if n == "dtbo_a" else a)
        writer.Writer.run = run
        self.addCleanup(setattr, writer.Writer, "run", real)
        self.assertFalse(self.do("install", "ERASE"))
        self.assertIn("partition tables changed", self.ui.text)

    def test_no_restart_after_a_check_that_found_damage(self):
        self.back_up()
        real = writer.same
        for what in ("last check", "table"):
            self.use(stock_palma().clone())
            shutil.rmtree(self.kit.jobs, ignore_errors=True)
            if what == "table":
                self.assertFalse(self.do("install", "ERASE", fault={"bad_write": WRITES}))
            else:
                writer.same = lambda s, lun, off, data: len(s.p.writes) < WRITES and real(s, lun, off, data)
                self.assertFalse(self.do("install", "ERASE"))
                writer.same = real
                self.assertIn("last check found", self.ui.text)
            self.assertTrue(self.do("check"))                                   # nor after looking at it again
            self.kit.leave()
            self.assertIn("did not check out", self.ui.text)
            self.assertEqual(self.p.restarts, 0)
            self.assertTrue(self.do("install", "FINISH", "y"), self.ui.text)
            self.installed()

    def test_a_palma_it_refuses_can_still_be_restarted(self):
        self.use(simdev.Palma(SMALL, slot="a"))
        self.assertFalse(self.do("check"))
        self.ui.answers = ["y"]
        self.kit.leave()
        self.assertEqual((self.p.restarts, self.p.writes), (1, []))

    def test_finish_after_the_first_start_keeps_the_new_data(self):
        """Everything written, the last answer lost, then somebody started it: BookedOS has set up its own data."""
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (WRITES, "after")}))
        self.p.set("metadata", b"new keys", 8192)
        self.p.set("userdata", b"new books", 0)
        n = len(self.p.writes)
        self.assertTrue(self.do("install", "FINISH", "n"), self.ui.text)
        self.assertEqual(len(self.p.writes), n)
        self.assertEqual(self.p.get("userdata", 9), b"new books")

    def test_a_stopped_install_that_wrote_nothing_is_an_install_like_any_other(self):
        """Boox's system was used for weeks since: what came after the backup is said, and ERASE is asked."""
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (1, "before")}))
        self.p.set("metadata", b"weeks later", 4096)
        self.assertFalse(self.do("install", "n", "FINISH"))
        self.assertIn("was used since its last backup", self.ui.text)
        self.assertEqual(self.p.writes, [])
        next(self.kit.backups.iterdir()).rename(self.kit.backups / "the-first")
        self.assertTrue(self.do("back_up"), self.ui.text)

    def test_a_stopped_install_put_right_from_another_folder_and_used(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (4, "half")}))
        for lun, d in enumerate(self.stock):                                                # the other folder's restore
            self.p.disks[lun].b = dict(d)
        self.p.set("metadata", b"weeks later", 4096)
        n = len(self.p.writes)
        self.assertFalse(self.do("install", "n", "FINISH"))
        self.assertIn("This erases everything", self.ui.text)
        self.assertEqual(len(self.p.writes), n)

    def test_reinstall_from_a_second_folder_can_be_finished(self):
        """BookedOS is on it, this folder does not know its lock was asked about; the cable goes. It cannot start to be asked."""
        self.back_up()
        self.assertTrue(self.do("install", "ERASE", "n"), self.ui.text)
        self.proved = False
        (self.root / ".state" / "unlocked.json").unlink()
        self.assertFalse(self.do("install", "orange", "n", "ERASE", fault={"lose_write": (3, "half")}))
        self.assertTrue(self.do("install", "FINISH", "n"), self.ui.text)
        self.installed()

    def test_new_data_is_kept_when_finishing_is_cut_off_too(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (WRITES, "half")}))
        self.p.set("metadata", b"new keys", 8192)
        self.p.set("userdata", b"new books", 0)
        w = self.p.where["super"]
        self.p.disks[w[0]].write(w[1] + device.HEAD - 4096, b"differs")                    # so the table has to be written again
        self.assertFalse(self.do("install", "FINISH", fault={"lose_write": (1, "after")}))
        self.assertTrue(self.do("install", "FINISH", "n"), self.ui.text)
        self.assertEqual(self.p.get("userdata", 9), b"new books")
        self.assertEqual(self.p.get("super"), payload()[1])

    def test_boox_files_of_another_version_stop_it_before_the_backup(self):
        at, _ = simdev.STOCK_VENDOR[1]
        self.p.set("super", b"another version", at + 4096)
        self.assertFalse(self.do("install"))                                            # not one question asked
        self.assertIn("not the version", self.ui.text)
        self.assertTrue(self.do("check"))
        self.assertIn("Install would stop here, and Unlock too: Boox's own software in this Palma is not the version", self.ui.text)
        self.assertEqual(self.p.writes, [])

    def test_boox_files_come_from_the_backup_when_it_is_finished_later(self):
        """Stopped after super was half overwritten: the Palma no longer has them, the backup does."""
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (3, "half")}))
        self.assertTrue(self.do("install", "FINISH", "n"), self.ui.text)
        self.installed()

    def test_another_image_cannot_finish_it(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (3, "after")}))
        simdev.pretend_payload(self.root / "other", SMALL, seed=99)
        self.kit.payload_dir = self.root / "other"
        n = len(self.p.writes)
        self.assertFalse(self.do("install"))
        self.assertIn("another BookedOS image", self.ui.text)
        self.assertEqual(len(self.p.writes), n)

    def test_partly_written_without_a_record_only_restores(self):
        """The same Palma on another computer: no log there, but super's missing table says it."""
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (4, "half")}))
        shutil.rmtree(self.kit.jobs)
        n = len(self.p.writes)
        self.assertFalse(self.do("install"))
        self.assertIn("no record", self.ui.text)
        self.assertFalse(self.do("back_up"))
        self.assertIn("partly written", self.ui.text)
        self.assertEqual(len(self.p.writes), n)
        self.assertTrue(self.do("restore", "1", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_the_note_of_reboot_bootloader_does_not_stop_it(self):
        self.back_up()
        self.p.set("misc", b"bootonce-bootloader")
        self.assertTrue(self.do("install", "n", "ERASE", "n"), self.ui.text)
        for waiting in (b"bootonce-fastboot", b"boot-recovery"):
            self.p.set("misc", waiting.ljust(32, b"\0"))
            self.assertFalse(self.do("install"))
            self.assertIn("restart command is waiting", self.ui.text)

    def test_a_stopped_install_that_cannot_be_finished_says_restore(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (3, "after")}))
        self.p.set("misc", b"boot-recovery")
        n = len(self.p.writes)
        self.assertFalse(self.do("install"))
        self.assertIn("Choose Restore a backup", self.ui.text)
        self.assertEqual(len(self.p.writes), n)
        self.assertTrue(self.do("restore", "1", "misc", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_leaving_never_restarts_a_partly_written_one(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"bad_write": 5}))
        self.kit.leave()
        self.assertEqual(self.p.restarts, 0)
        self.assertIn("stays in EDL mode", self.ui.text)

    def test_a_table_cut_off_anywhere_is_never_a_whole_system(self):
        """The last piece is the table by itself, and all the system is on the Palma before it: BookedOS begins where it ends."""
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (WRITES, "before")}))
        img = payload()[1]
        self.assertTrue(device.table_alone(img[:device.HEAD]))
        self.assertEqual(self.p.get("super")[device.HEAD:], img[device.HEAD:])
        self.assertFalse(device.table_alone(simdev.super_head(b"x", system=device.HEAD - 4096)))

    def test_another_recovery_stops_it_before_anything_and_never_blocks_a_restore(self):
        self.back_up()
        size = self.p.where["recovery_b"][2]
        foot = self.p.get("recovery_b")[-64:]
        self.p.set("recovery_b", bytes(64), size - 64)
        self.assertTrue(self.do("check"))
        self.assertIn("Install would stop here: its recovery is not Boox's own", self.ui.text)
        self.assertFalse(self.do("install"))
        self.assertEqual(self.p.writes, [])
        self.p.set("recovery_b", foot, size - 64)
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (WRITES, "before")}))
        self.p.set("recovery_b", bytes(64), size - 64)                                   # the name is on it nowhere now
        self.assertFalse(self.do("install"))
        self.assertIn("Choose Restore a backup", self.ui.text)
        self.assertTrue(self.do("restore", "1", "RESTORE", "n"), self.ui.text)
        self.assertEqual(self.p.snapshot(), self.stock)

    def test_ctrl_c_between_two_writes(self):
        self.back_up()
        real = simdev.PretendSession._program_raw

        def program(self_, *a):
            r = real(self_, *a)
            if self_.nw == 3 and len(self_.p.writes) == 3:
                import signal
                signal.raise_signal(signal.SIGINT)         # held until the write's answer is in; os.kill ends a Windows process
            return r
        simdev.PretendSession._program_raw = program
        self.addCleanup(setattr, simdev.PretendSession, "_program_raw", real)
        self.assertFalse(self.do("install", "ERASE"))
        self.assertIn("Stopped", self.ui.text)
        self.assertFalse(self.kit.s.lost)                  # the connection is whole: no fresh start into EDL mode needed
        self.assertTrue(self.do("install", "FINISH", "n"), self.ui.text)
        self.installed()


class Interrupted(Bench):
    """The cable goes at write k: before it, halfway through it, or after it landed. Then the install is finished, or
    the backup is put back."""


def _case(k, how, then):
    def test(self):
        self.back_up()
        self.assertFalse(self.do("install", "ERASE", fault={"lose_write": (k, how)}))
        self.assertIn("connection to the Palma was lost", self.ui.text)
        self.only_wrote(self.install_set())
        if 1 < k < WRITES or (k == 1 and how != "before"):                             # it cannot start half-written
            self.assertFalse(device.super_table_ok(self.p.get("super", device.HEAD)))
        self.assertTrue(self.do("check"))
        nothing, whole = k == 1 and how == "before", k == WRITES and how == "after"
        self.assertIn("with Boox's own system" if nothing else "last check of its install" if whole else "unfinished install", self.ui.text)
        if not nothing and not whole:
            self.assertFalse(self.do("back_up"))
        if then == "finish":
            self.assertTrue(self.do("install", "ERASE" if nothing else "FINISH", "y"), self.ui.text)
            self.installed()
            self.assertEqual(self.p.restarts, 1)
        else:
            self.assertTrue(self.do("restore", "1", *(() if nothing else ("RESTORE",)), "n"), self.ui.text)
            self.assertEqual(self.p.snapshot(), self.stock)
            self.assertEqual(self.p.writes == [], nothing)
        self.assertIsNone(writer.unfinished(self.kit.jobs))
        self.assertTrue(self.do("check"))
        self.assertNotIn("unfinished", self.ui.text)
    return test


for _k in range(1, WRITES + 1):
    for _how in ("before", "half", "after"):
        for _then in ("finish", "restore"):
            setattr(Interrupted, f"test_write_{_k}_{_how}_{_then}", _case(_k, _how, _then))

if __name__ == "__main__":
    unittest.main()
