# SPDX-License-Identifier: AGPL-3.0-only
"""The device check: the real Palma's shape at full size (sparse), and everything that is not one, or not ready."""
import hashlib
import struct
import unittest

from common import SMALL, Bench, device, session, simdev, stock_palma, writer

B = 4096


class RealShape(unittest.TestCase):
    """All 123 GB of the real layout, kept sparse."""
    @classmethod
    def setUpClass(cls):
        cls.p = simdev.Palma(device.PROFILE)
        cls.st = device.check(simdev.PretendSession(cls.p))

    def test_accepted_with_its_true_sizes(self):
        self.assertEqual(self.st["sizes"], {0: 123371257856, 1: 8388608, 2: 8388608, 3: 134217728, 4: 4294967296, 5: 134217728})
        self.assertEqual((self.st["slot"], self.st["unlocked"], self.st["table_ok"], self.st["install_stops"], self.st["system"]),
                         ("b", True, True, [], "Boox"))

    def test_the_install_write_set_to_the_byte(self):
        self.assertEqual(writer.install_ranges(self.st["parts"]), {
            "super": (0, 8712 * B, 1048576 * B), "vbmeta_b": (4, 187798 * B, 16 * B),
            "metadata": (0, 1106472 * B, 4096 * B), "userdata": (0, 1116712 * B, 256 * B)})

    def test_every_byte_has_one_class_and_the_install_set_touches_no_forbidden_one(self):
        cl = device.classify(self.st["parts"], self.st["sizes"])
        for lun, size in self.st["sizes"].items():
            pos = 0
            for l, off, n, _, _ in cl:
                if l == lun:
                    self.assertEqual(off, pos)
                    pos += n
            self.assertEqual(pos, size)
        writer.forbid(writer.install_ranges(self.st["parts"]).values(), cl)
        cls = {name: c for _, _, _, c, name in cl}
        self.assertEqual([cls[n] for n in ("<layout>", "xbl_a", "abl_b", "modem_b", "splash")], ["excluded"] * 5)
        self.assertEqual([cls[n] for n in ("persist", "misc", "devinfo", "fsg", "keystore", "frp", "onyxconfig")], ["protected"] * 7)
        for bad in ("misc", "persist", "abl_b"):
            p = self.st["parts"][bad]
            with self.assertRaises(writer.WriteError):
                writer.forbid([(p["lun"], p["offset"], B)], cl)
        with self.assertRaises(writer.WriteError):
            writer.forbid([(0, 0, B)], cl)

    def test_a_storage_chip_of_another_size_moves_only_the_end_of_userdata(self):
        for extra in (2048, -4096):
            st = device.check(simdev.PretendSession(simdev.Palma(device.PROFILE, extra=extra)))
            self.assertEqual(st["parts"]["userdata"]["size"], (29003219 + extra) * B)
            self.assertEqual(writer.install_ranges(st["parts"]), writer.install_ranges(self.st["parts"]))
        with self.assertRaises(device.Refused):
            device.check(simdev.PretendSession(simdev.Palma(device.PROFILE, extra=300000)))


class Refusals(Bench):
    def refused(self, dev, words, jobs=("check", "back_up", "install", "restore")):
        self.use(dev)
        for job in jobs:
            self.assertFalse(self.do(job), job)
            self.assertIn(words, self.ui.text)
        self.assertEqual(dev.writes, [])

    def test_not_a_palma(self):
        for storage, words in (({"num_physical": 1}, "1 areas"), ({"num_physical": 8}, "8 areas"), ({"mem_type": "eMMC", "page_size": 512}, "storage is not the kind"),
                               ({"page_size": 512}, "storage is not the kind"), ({"num_physical": None}, "None areas")):
            dev = stock_palma().clone()
            dev.storage.update(storage)
            self.refused(dev, words)

    def test_same_chip_and_layout_but_another_model(self):
        self.refused(simdev.Palma(SMALL, mark="Onyx/Palma2/Palma2:"), "the name Boox Palma is not on it")

    def test_other_layouts(self):
        for lun, change in ((0, lambda a: a["partitions"].pop(6)), (4, lambda a: a["partitions"][10].__setitem__(2, 63)),
                            (5, lambda a: a["partitions"][1].__setitem__(0, "other")), (3, lambda a: a.__setitem__("blocks", a["blocks"] + 8))):
            shape = simdev.copy.deepcopy(SMALL)
            change(shape["luns"][lun])
            dev = stock_palma().clone()
            dev.disks[lun] = simdev.Disk(shape["luns"][lun]["blocks"] * B)
            simdev.write_gpt(dev.disks[lun], shape["luns"][lun])
            self.refused(dev, "Boox Palma")

    def test_slot_a_and_mixed_slots(self):
        self.refused(simdev.Palma(SMALL, slot="a"), "system slot a")
        dev = stock_palma().clone()
        simdev.write_gpt(dev.disks[4], SMALL["luns"][4], lambda n, a: a & ~device.ACTIVE if n == "abl_b" else a)
        self.refused(dev, "not clear which")

    def test_damaged_partition_tables(self):
        for lun in range(6):
            end = SMALL["luns"][lun]["blocks"]
            for block in (1, 2, end - 5, end - 1):
                dev = stock_palma().clone()
                d = dev.disks[lun]
                d.write(block * B + 60, bytes([d.read(block * B + 60, 1)[0] ^ 1]))
                self.use(dev)
                self.assertFalse(self.do("install"), (lun, block))
                self.assertIn("damaged", self.ui.text)
                self.assertEqual(dev.writes, [])
        dev = stock_palma().clone()                                # both whole, but not the same
        d = dev.disks[4]
        keep = d.read((end := SMALL["luns"][4]["blocks"]) * B - 5 * B, 5 * B)
        simdev.write_gpt(d, SMALL["luns"][4], lambda n, a: a | 1 if n == "dip" else a)
        d.write((end - 5) * B, keep)
        self.refused(dev, "differ", ("install",))

    def test_states_that_stop_only_an_install(self):
        cases = {"update is not finished": ("misc", struct.pack("<BIBB", 2, device.VAB_MAGIC, 2, 1), 0x8000),
                 "restart command": ("misc", b"boot-recovery", 0), "bootloader is locked": ("devinfo", b"\0", 13),
                 "could not be read": ("devinfo", b"\7", 13)}
        for words, (name, data, at) in cases.items():
            dev = stock_palma().clone()
            dev.set(name, data, at)
            self.refused(dev, words, ("install",))
            self.assertTrue(self.do("check"))
            self.assertIn("Install would stop here", self.ui.text)

    def test_the_chip_ids(self):
        p = device.PROFILE
        self.assertTrue(device.model_ok(p["hwid"].upper(), p["pkhash"]))
        for hwid, pk in ((None, None), ("0", p["pkhash"]), (p["hwid"], p["pkhash"][:16]), (p["hwid"], None)):
            self.assertFalse(device.model_ok(hwid, pk))

    def test_super_table(self):
        head = simdev.super_head(b"x")
        self.assertTrue(device.super_table_ok(head))
        self.assertFalse(device.super_table_ok(bytes(device.HEAD)))
        geo = struct.pack("<II32sIII", 0x616C4467, 52, bytes(32), 1 << 17, 3, 4096)          # a table larger than the piece it is read in
        geo = (geo[:8] + hashlib.sha256(geo).digest() + geo[40:]).ljust(4096, b"\0")
        self.assertFalse(device.super_table_ok((bytes(4096) + geo * 2).ljust(device.HEAD, b"\0")))
        for at in (4100, 8200, 12288 + 65536 + 20, 12288 + 65536 + 140, 12288 + 4 * 65536 + 140):
            bad = bytearray(head)
            bad[at] ^= 1
            self.assertFalse(device.super_table_ok(bytes(bad)), at)

    def test_model_name_is_still_found_with_bookedos_on(self):
        self.p.set("vbmeta_b", simdev.vbmeta(2))
        self.assertTrue(self.do("check"))
        self.assertIn("with BookedOS", self.ui.text)
        self.assertEqual(session.BLOCK, B)


if __name__ == "__main__":
    unittest.main()
