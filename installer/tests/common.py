# SPDX-License-Identifier: AGPL-3.0-only
"""The tests' bench: a small pretend Palma, the real Kit driving it, an owner who types from a list, and the one check
every test ends with: no write ever went outside the allowed ranges, and nothing outside them changed."""
import atexit
import functools
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE)]
sys.dont_write_bytecode = True
import backup    # noqa: E402
import device    # noqa: E402
import palma     # noqa: E402
import session   # noqa: E402
import simdev    # noqa: E402
import txlog     # noqa: E402
import writer    # noqa: E402

backup.CHUNK = 24 << 20                          # several files per area, although the areas are small
backup.SAMPLES = 40
session.READ_PAUSE = 0
txlog._flush_file = lambda fd: None              # power loss of this computer is not what these tests are about
SMALL = simdev.small_profile(dict(simdev.CAPS, super=6144, userdata=2048))
WRITES = 7                                       # clear, system x 2, vbmeta_b, metadata, userdata, table
FORBIDDEN = [n for a in SMALL["luns"] for n, *_ in a["partitions"]
             if device.base_name(n) in SMALL["never_write"] + SMALL["protected"]]


@functools.lru_cache(maxsize=1)
def payload():
    """The image folder, and the two images as they must end up on the Palma, Boox's files included."""
    d = Path(tempfile.mkdtemp(prefix="palma-payload-"))
    atexit.register(shutil.rmtree, d, ignore_errors=True)
    return d, *simdev.pretend_payload(d, SMALL)


def payload_dir():
    return payload()[0]


@functools.lru_cache(maxsize=1)
def stock_palma():
    return simdev.Palma(SMALL)


SAVED = []                                       # the first backup of the stock Palma this process took, for the next tests


class Owner(palma.Ui):
    """The screen, kept as lines, and somebody who types the next answer of the list."""

    def __init__(self):
        super().__init__()
        self.lines, self.answers = [], []

    def say(self, s="", code=None):
        self.lines.append(str(s))

    def log(self, s):
        pass

    def ask(self, prompt):
        self.lines.append(prompt)
        if not self.answers:
            raise AssertionError("nobody expected the question: " + prompt)
        return self.answers.pop(0)

    def progress(self, *_):
        pass

    @property
    def text(self):
        return "\n".join(self.lines)


class Bench(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="palma-test-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.ui = Owner()
        self.use(stock_palma().clone())

    def use(self, dev):
        """Put this Palma on the cable, with a fresh start of the installer."""
        self.p, self.faults, self.proved = dev, [], True             # proved: this folder knows the Palma said it is unlocked
        self.kit = palma.Kit(self.ui, self.root, payload_dir(), self.plug, SMALL)
        self.stock = dev.snapshot()

    def plug(self):
        s = simdev.PretendSession(self.p, **(self.faults.pop(0) if self.faults else {}))
        if self.proved:
            self.kit.unlocks(**{s.unit: "proved"})
        return s

    def do(self, job, *answers, fault=None):
        """One menu choice on a new connection. Every answer must have been asked for."""
        if self.kit.s:
            self.kit.s.close()
        self.faults = [fault] if fault else []
        self.ui.answers, self.ui.lines = list(answers), []
        ok = self.kit.do(getattr(self.kit, job))
        self.assertEqual(self.ui.answers, [], self.ui.text)
        return ok

    def back_up(self):
        if SAVED and self.p.snapshot() == stock_palma().snapshot():
            shutil.copytree(SAVED[0], self.kit.backups)
            self.kit.verified.update(self.kit.backups.iterdir())
            return
        self.assertTrue(self.do("back_up"), self.ui.text)
        self.assertEqual(self.p.writes, [])
        if self.p.snapshot() == stock_palma().snapshot():
            SAVED.append(tempfile.mkdtemp(prefix="palma-saved-"))
            atexit.register(shutil.rmtree, SAVED[0], ignore_errors=True)
            shutil.copytree(self.kit.backups, SAVED[0], dirs_exist_ok=True)

    def install_set(self):
        w = self.p.where
        return [w["super"], w["vbmeta_b"], w["metadata"], (*w["userdata"][:2], device.USER_START)]

    def only_wrote(self, allowed, before=None):
        """The write log lies inside the allowed ranges, and all storage outside them is as before."""
        for lun, off, n in self.p.writes:
            self.assertTrue(any(l == lun and o <= off and off + n <= o + k for l, o, k in allowed), (lun, off, n))
        for name in FORBIDDEN:
            self.assertFalse(any(l == self.p.where[name][0] and o < sum(self.p.where[name][1:]) and self.p.where[name][1] < o + k
                                 for l, o, k in allowed) and self.p.where[name] not in allowed, name)
        for lun, (now, was) in enumerate(zip(self.p.disks, before or self.stock)):
            old = simdev.Disk(now.size)
            old.b = dict(was)
            pos = 0
            for l, o, k in sorted(allowed) + [(lun, now.size, 0)]:
                if l == lun:
                    self.assertEqual(now.read(pos, o - pos) if o > pos else b"", old.read(pos, o - pos) if o > pos else b"", (lun, pos))
                    pos = o + k

    def installed(self):
        """BookedOS is on it, looked at without the installer's own code paths."""
        self.assertEqual(self.p.get("super"), payload()[1])
        self.assertEqual(self.p.get("vbmeta_b"), payload()[2])
        meta = self.p.get("metadata")
        self.assertEqual(meta[1080:1082], b"\x53\xef")
        self.assertEqual(self.p.get("userdata", device.USER_START), bytes(device.USER_START))
        self.only_wrote(self.install_set())
