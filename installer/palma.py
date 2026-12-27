#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""BookedOS installer for the Boox Palma: Check, Back up, Install BookedOS, Restore, Unlock. Started by the "Start on ..." files.

    python3 palma.py             the menu (the Palma in EDL mode)
    python3 palma.py --dry-run   the same menu with a pretend Palma; nothing real is touched
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import traceback
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.dont_write_bytecode = True
import backup    # noqa: E402
import device    # noqa: E402
import diag      # noqa: E402
import session   # noqa: E402
import txlog     # noqa: E402
import writer    # noqa: E402

VERSION = "0.1"
TOOL = f"BookedOS installer for the Boox Palma {VERSION}"
RUNTIME = HERE / "payload" / "runtime"           # the EDL tool and its USB packages (make_payload.py --runtime)
LOADER_SHA = device.PROFILE["loader_sha256"]
LOADER_MAX = 4 << 20
LOADER_URL = ("https://raw.githubusercontent.com/bkerler/Loaders/bf0d8017eb97464530114a348c5157a6ea6a3372/"
              "qualcomm/factory/sdm662/0014d0e100000000_d40eee56f3194665_FHPRG.bin")
EDL_HELP = """
  Put the Palma into EDL mode, then choose again:
     1. Connect it straight to this computer with a USB cable that carries data (no hub).
     2. With USB debugging on in the Palma, run this on the computer:  adb reboot edl
  Its screen keeps the last picture in EDL mode. That is normal. README.md says more."""
HALF_WRITTEN = """
  The last install or restore of this Palma did not finish. It may be only partly written, and then it cannot start. Your backup is still on this computer.
  Leave the cable in, do not hold its power button, and choose again:
     Install BookedOS   finishes a stopped install
     Restore a backup   puts back what was on it"""
# what the owner is asked about, one by one, when it differs from the backup: (what it is, what is suggested)
PROTECTED = {
    "persist": ("factory calibration and secure storage", "KEEP"), "onyxconfig": ("Boox's own settings", ""),
    "modemst1": ("the radio's working copy", ""), "modemst2": ("the radio's second working copy", ""),
    "fsg": ("the radio's factory copy", ""), "fsc": ("the radio's sync mark", ""), "keystore": ("keys", ""),
    "secdata": ("security data", ""), "frp": ("the lock after a factory reset", ""),
    "devinfo": ("whether the bootloader is unlocked", ""), "misc": ("commands for the next restart", "")}
SYSTEM = {"Boox": "Boox's own system", "BookedOS": "BookedOS"}
EXPECTED = (device.Refused, session.SessionError, session.SessionLost, session.WriteRefused, writer.WriteError,
            backup.BackupError, txlog.DurabilityError)


# ----------------------------------------------------------------------------- the screen
class Ui:
    """Plain console output, also written to the session log, which holds no serial number and no user name."""

    def __init__(self, log_path=None):
        self.colour = sys.stdout.isatty() and os.environ.get("TERM") != "dumb"
        if self.colour and sys.platform == "win32":
            os.system("")   # turns on colours in the Windows console
        self.eof, self._log, self._last = False, None, 0.0
        if log_path:
            log_path.parent.mkdir(parents=True, exist_ok=True)
            self._log = open(log_path, "a", encoding="utf-8", errors="replace")

    def log(self, s):
        if self._log:
            self._log.write(time.strftime("%H:%M:%S ") + re.sub(r"\033\[[0-9;]*m", "", diag.scrub(str(s))) + "\n")
            self._log.flush()

    def say(self, s="", code=None):
        self.log(s)
        try:
            print(f"\033[{code}m{s}\033[0m" if self.colour and code else s, flush=True)
        except UnicodeEncodeError:
            print(s.encode("ascii", "replace").decode(), flush=True)

    def ok(self, s):    self.say("  [ok]  " + s, "32")
    def bad(self, s):   self.say("  [!!]  " + s, "31")
    def warn(self, s):  self.say("  [..]  " + s, "33")
    def head(self, s):  self.say("\n" + s + "\n" + "-" * len(s), "1")

    def ask(self, prompt):
        try:
            v = input(f"  {prompt}: ").strip()
        except EOFError:
            self.eof, v = True, ""
        self.log(f"  {prompt}: {v}")
        return v

    def word(self, word, what):
        self.say()
        return self.ask(f"Type {word} to {what}, or press Enter to go back") == word

    def yes(self, prompt):
        return self.ask(prompt + " (y/n)").lower() in ("y", "yes")

    def pick(self, options):
        for i, o in enumerate(options, 1):
            self.say(f"     {i}. {o}")
        v = self.ask("Choose")
        return int(v) - 1 if v.isdigit() and 1 <= int(v) <= len(options) else None

    def progress(self, k, n, note=""):
        s = f"{k * 100 // n:3d}%  " + (f"about {note} min left" if isinstance(note, int) and note else str(note or ""))
        if time.monotonic() - self._last > 120:
            self._last = time.monotonic()
            self.log("      " + s)
        if sys.stdout.isatty():
            print("\r      " + s[:70].ljust(70) + ("\n" if k == n else ""), end="", flush=True)


# ----------------------------------------------------------------------------- this computer
class OneAtATime:
    """Only one program on this computer may talk to a device in EDL mode. The system lets go of the lock by itself."""

    def __enter__(self):
        path = Path("/tmp" if os.name == "posix" else tempfile.gettempdir()) / "bookedos-edl.lock"
        self.fd = -1
        try:
            self.fd = os.open(path, os.O_CREAT | os.O_RDWR, 0o600)
            if os.name == "posix":
                import fcntl
                fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            else:
                import msvcrt
                msvcrt.locking(self.fd, msvcrt.LK_NBLCK, 1)
        except OSError:
            if self.fd >= 0:
                os.close(self.fd)
            raise session.SessionError("another BookedOS installer is already running; use that window or close it")
        return self

    def __exit__(self, *exc):
        os.close(self.fd)


class KeepAwake:
    """The computer must not sleep while the Palma is read or written: sleep cuts USB."""

    def __enter__(self):
        self.proc = None
        try:
            if sys.platform == "win32":
                import ctypes
                ctypes.windll.kernel32.SetThreadExecutionState(0x80000001)
            else:
                cmd = (["caffeinate", "-ims", "-w", str(os.getpid())] if sys.platform == "darwin" else
                       ["systemd-inhibit", "--what=sleep:idle", "--who=BookedOS installer", "--why=working on the Palma", "sleep", "infinity"])
                if shutil.which(cmd[0]):
                    self.proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except Exception:  # noqa: BLE001 the work goes on without it
            pass
        return self

    def __exit__(self, *exc):
        if self.proc:
            self.proc.terminate()
            self.proc.wait()
        elif sys.platform == "win32":
            import ctypes
            ctypes.windll.kernel32.SetThreadExecutionState(0x80000000)


def find_loader(root: Path, cache: Path):
    """The device loader by its SHA-256: the one kept from before, or a file the owner put in this folder."""
    for f in [cache] + sorted(p for e in ("*.bin", "*.elf", "*.mbn") for p in root.glob(e)):
        if f.is_file() and f.stat().st_size <= LOADER_MAX and hashlib.sha256(f.read_bytes()).hexdigest() == LOADER_SHA:
            if f != cache:
                txlog.publish(cache, f.read_bytes())
            return cache
    return None


def fetch_loader(cache: Path):
    """The only place in this installer that uses the network, and only after a yes. Kept only when its SHA-256 is right."""
    import urllib.request
    try:
        if sys.platform == "darwin":                         # python.org's Python has no certificates until its owner installs them
            data = subprocess.run(["/usr/bin/curl", "-fsSL", "--max-time", "120", "--max-filesize", str(LOADER_MAX), LOADER_URL],
                                  check=True, capture_output=True).stdout
        else:
            with urllib.request.urlopen(LOADER_URL, timeout=60) as r:
                data = r.read(LOADER_MAX + 1)
    except (OSError, subprocess.CalledProcessError) as e:
        why = e.stderr.decode(errors="replace").strip() if isinstance(e, subprocess.CalledProcessError) else e
        raise session.SessionError(f"the file could not be fetched ({why}). Check the internet connection, or get it in a browser and put it "
                                   f"into this folder: {LOADER_URL}")
    if hashlib.sha256(data).hexdigest() != LOADER_SHA:
        raise session.SessionError(f"the fetched file is not the expected one; it was not kept. Get it in a browser and put it into this folder: {LOADER_URL}")
    txlog.publish(cache, data)


def usb_devices() -> list:
    """The USB name of every device in EDL mode, from this folder's own USB library. Nothing is sent to them."""
    site = RUNTIME / "site"
    if not (site / "edlclient").is_dir():
        raise session.SessionError("this installer folder is not complete: its USB tool is missing (payload/runtime)")
    if str(site) not in sys.path:
        sys.path.insert(0, str(site))
    import usb.backend.libusb1 as l1
    import usb.core
    import usb.util
    lib = {"darwin": RUNTIME / "macos" / "libusb-1.0.dylib", "win32": site / "edlclient" / "Windows" / "libusb-1.0.dll"}.get(sys.platform)
    if lib and lib.exists() and not hasattr(l1, "_bookedos"):
        l1._bookedos = l1.get_backend
        l1.get_backend = lambda find_library=None: l1._bookedos(find_library=lambda _name: str(lib))
    if l1.get_backend() is None:
        raise session.SessionError("this computer's USB library could not be loaded (on Linux, install libusb-1.0)")
    out = []
    for d in usb.core.find(find_all=True, idVendor=session.VID, idProduct=session.PID, backend=l1.get_backend()):
        try:
            out.append(session.usb_id(d))
            usb.util.dispose_resources(d)
        except Exception as e:  # noqa: BLE001 seen but not reachable
            raise session.SessionError(f"the device in EDL mode cannot be opened ({type(e).__name__}): see README.md, "
                                       "\"The computer cannot open the Palma\"")
    return out


def connect(ui, root: Path):
    """A session with the one real Palma in EDL mode."""
    state = txlog.make_dir(root / ".state")
    seen = usb_devices()
    if not seen:
        raise session.SessionError("no device in EDL mode was found")
    loader = find_loader(root, state / "loader.bin")
    if loader is None:
        ui.say("\n  One small file is missing: the loader, a program from the chip's maker that lets a computer read and\n"
               "  write a Palma in EDL mode. It may not be included here. It is in a public collection on GitHub\n"
               "  (B. Kerler's, under 1 MB), and is used only if it is exactly the file this installer knows.")
        if not ui.yes("Fetch it now?"):
            raise session.SessionError(f"the loader is missing. Get it in a browser, put it into this folder and choose again: {LOADER_URL} (SHA-256 {LOADER_SHA})")
        fetch_loader(state / "loader.bin")
        loader = state / "loader.bin"
    s = session.Session(RUNTIME / "site", loader, LOADER_SHA, device.model_ok, state / "running-loader.json",
                        state / "no-checksum", ui.log)
    return s.open(usb_devices)


# ----------------------------------------------------------------------------- the jobs
class Kit:
    def __init__(self, ui, root, payload, connect, profile=device.PROFILE):
        self.ui, self.root, self.payload_dir, self.connect, self.profile = ui, Path(root), Path(payload), connect, profile
        self.backups, self.jobs = self.root / "backups", self.root / ".state" / "jobs"
        self.s, self.verified = None, set()

    def look(self) -> dict:
        """Connect if needed, and the device check: the start of every job. Adds what was left unfinished on this unit."""
        if self.s is None or self.s.lost:
            self.s = None
            self.s = self.connect()
        try:
            st = device.check(self.s, self.profile, known=self.known())
        except device.Refused as e:
            raise device.Refused(f"This is not a Boox Palma this installer can work on: {e}. Nothing was written.")
        # Half written or not is what the table of its system storage says, not a record in one folder: every install and
        # restore clears it before anything else and writes it last. A record only says which job it was.
        st["half"], st["left"] = not st["table_ok"], writer.unfinished(self.jobs, self.s.unit)
        if st["left"] and not st["half"] and not st["left"]["sent"]:
            writer.settle(st["left"], "nothing of it is on the Palma, or it was put right from elsewhere")
            st["left"] = None
        self.ui.ok(f"Boox Palma, first generation, with {'an unfinished install or restore' if st['half'] else SYSTEM[st['system']]}"
                   + (f"; the last check of its {st['left']['kind']} is still open" if st["left"] and not st["half"] else ""))
        return st

    def known(self) -> bool:
        """A finished backup of this unit is here: then it is a Palma, whatever has become of the names on it, and Restore must
        stay possible."""
        return bool(self.s.unit and backup.find(self.backups, self.s.unit))

    def own_backup(self, st, offer):
        """The newest finished backup of this unit, checked file by file, or None. offer: may take a new one."""
        found = backup.find(self.backups, self.s.unit)
        if found and offer and found[0][1]["witness"] != st["witness"]:
            self.ui.warn(f"The Palma was used since its last backup ({found[0][1]['started']}).")
            self.ui.say("        What you did on it after that backup would be gone for good.")
            if self.ui.yes("Make a new backup first?"):
                found = []
        if not found:
            self.ui.say("  A finished backup of this Palma is needed before anything is written." if offer else "  There is no finished backup of this Palma here.")
            if not offer:
                return None
            return self.make_backup(st) if self.ui.yes("Back it up now?") else None
        return self.checked(found[0][0])

    def checked(self, folder):
        if folder not in self.verified:
            self.ui.say("  Checking the backup's files ...")
            backup.verify(folder, progress=self.ui.progress)
            self.verified.add(folder)
        self.ui.ok(f"the backup from {backup.load(folder)['started']} is complete")
        return folder

    def make_backup(self, st):
        ui = self.ui
        if st["half"]:
            raise backup.BackupError("this Palma is only partly written: a backup of it would be of no use. Finish the install, or restore")
        if self.mark(st) == "writing":
            raise backup.BackupError("the lock mark of this Palma is damaged, and a backup would keep that: choose Unlock the bootloader again first")
        if st["waiting"]:
            ui.warn("A command for the next restart (recovery or a reset) is waiting in this Palma, and the backup will hold it too. Better: start the Palma once first.")
        dest = next((f for f, m in backup.find(self.backups, self.s.unit, finished=False)
                     if backup.resumable(f, m, self.s.unit, st)), None)
        if dest:
            ui.ok("carrying on with the backup that was stopped")
        dest = dest or self.backups / time.strftime("palma-%Y%m%d-%H%M%S")
        txlog.make_dir(self.backups)
        size = sum(st["sizes"].values())
        ui.say(f"  Copying all {size / 1e9:.1f} GB of storage. About half an hour for a mostly empty Palma, up to three hours for a full one. Nothing on it changes.")
        backup.take(self.s, dest, st, TOOL, shutil.disk_usage(self.backups).free, ui.progress)
        self.verified.add(dest)
        ui.ok(f"backup complete: backups/{dest.name}")
        return dest

    # ---- a lock this installer opened
    def unlocks(self, **change) -> dict:
        """Which Palmas this folder unlocked: {unit: "written" or "proved"}."""
        f = self.root / ".state" / "unlocked.json"
        known = json.loads(f.read_text()) if f.exists() else {}
        if change:
            known.update(change)
            txlog.make_dir(f.parent)
            txlog.publish(f, json.dumps(known).encode())
        return known

    def mark(self, st):
        """What is known of the lock mark this folder set: None (not set here), "written", "proved", or "writing": the try was
        cut off, and the block on the Palma is neither what it was nor what it should be."""
        unit, at = self.s.unit, st["parts"]["devinfo"]
        known = self.unlocks()
        if known.get(unit) == "writing":
            was, now = bytes.fromhex(known[unit + " before"]), self.s.read(at["lun"], at["offset"], device.BLOCK)
            if now in (was, writer.unlocked(was)):
                self.unlocks(**{unit: None if now == was else "written"})
        return self.unlocks().get(unit)

    def unlock_proved(self, st) -> bool:
        """The lock mark in the storage may be there only because an installer wrote it, this folder's or another one. Whether
        the bootloader goes by it, only a start tells."""
        if self.unlocks().get(self.s.unit) == "proved" or st["half"]:      # half: this was asked before ERASE
            return True
        self.ui.say("\n  Before BookedOS goes on, the Palma itself must say that it is unlocked. With its system running and USB debugging\n"
                    "  on, this is run on the computer:  adb shell getprop ro.boot.verifiedbootstate\n"
                    "  If you have not done that yet: press Enter, choose Quit, let the Palma restart, run it, then come back with  adb reboot edl.")
        if self.ui.ask("Type the word it answered, or press Enter to go back").lower() != "orange":
            self.ui.warn("Only the answer orange means unlocked. BookedOS could not start on it, so nothing was written.")
            return False
        self.unlocks(**{self.s.unit: "proved"})
        return True

    def fits(self, st):
        """Raises when BookedOS was not made for the Boox version on it: said by Check, and before Unlock loses anything."""
        at = st["parts"]["super"]
        writer.Payload(self.payload_dir).use_vendor(lambda off, n: self.s.read(at["lun"], at["offset"] + off, n), "this Palma")

    # ---- the menu's five
    def check(self):
        st, ui = self.look(), self.ui
        ui.ok(f"storage: {len(st['sizes'])} areas, partition tables whole, every partition in its place")
        ui.ok(f"system slot {st['slot']}")
        if st["unlocked"]:
            ui.ok("bootloader unlocked")
        for name in ("xbl_b", "abl_b"):                      # evidence for the log, never a reason to refuse
            p = st["parts"][name]
            ui.log(f"{name}: {hashlib.sha256(self.s.read(p['lun'], p['offset'], p['size'])).hexdigest()}")
        for why in st["install_stops"]:
            ui.warn("Install would stop here: " + why)
        if not st["half"]:
            try:
                self.fits(st)
                ui.ok("Boox's own software in it is the version BookedOS was made for")
            except (writer.WriteError, device.Refused) as e:
                ui.warn(f"Install would stop here, and Unlock too: {e}")
        found = backup.find(self.backups, self.s.unit)
        ui.say(f"  Backups of this Palma here: {len(found)}" + (f", the newest from {found[0][1]['started']}" if found else ""))
        if st["half"]:
            ui.say(HALF_WRITTEN)
        return True

    def back_up(self):
        return bool(self.make_backup(self.look()))

    def install(self):
        ui, st = self.ui, self.look()
        left = st["left"]
        if st["half"] and (left is None or left["kind"] != "install"):
            raise writer.WriteError("a restore was stopped halfway on this Palma: choose Restore a backup" if left else
                                    "this Palma is only partly written, and this folder has no record of an install: choose Restore a backup")
        if st["install_stops"] and st["half"]:
            raise writer.WriteError("the stopped install cannot be finished: " + "; ".join(st["install_stops"]) + ". Choose Restore a backup")
        if st["install_stops"]:
            raise device.Refused("BookedOS cannot be installed now: " + "; ".join(st["install_stops"]) + ". Nothing was written.")
        p = writer.Payload(self.payload_dir)
        if left and not st["half"]:                              # everything was written, only the last check was missed
            if left["kind"] != "install" or left["payload"] != p.id or not writer.ours(self.s, st["parts"], p):
                left = None                                      # another system is on it by now: an install like any other
        if left and left["payload"] != p.id:
            raise writer.WriteError("the stopped install was of another BookedOS image: use that folder again, or choose Restore a backup")
        ui.say(f"  Checking {p.name}, build {p.build} ...")
        p.verify(st["parts"])
        ui.ok(f"{p.name} is complete")
        if not self.unlock_proved(st):
            return False
        at = st["parts"]["super"]
        if not st["half"]:                                       # said before the long backup, not after it
            p.use_vendor(lambda off, n: self.s.read(at["lun"], at["offset"] + off, n), "this Palma")
        folder = self.own_backup(st, offer=not left)
        if folder is None:
            if left:
                raise writer.WriteError("the backup made before the install is not in the backups folder: put it back there")
            return False
        saved = backup.Reader(folder)
        p.use_vendor(lambda off, n: saved.read(at["lun"], at["offset"] + off, n), "the backup")
        p.check_whole()
        ui.ok("Boox's hardware files were taken from the backup, and the whole image is right")
        if left:
            ui.warn("An install was stopped. It is finished now: what is already right stays, the rest is written.")
            if st["half"]:
                ui.say("  If a restore was stopped on this Palma after that install, press Enter and choose Restore a backup instead.")
        else:
            ui.say("\n  This erases everything on the Palma: Boox's system, and all apps, books, notes, accounts and settings.\n"
                   "  The backup stays on this computer, and Restore puts it back.\n"
                   "  If it is interrupted, the Palma cannot start until the install is finished or the backup is restored.\n"
                   "  A way back into EDL mode for a Palma that does not start is not proven yet: keep the cable in,\n"
                   "  the computer awake, and the Palma's battery at least half full.")
        if not ui.word("FINISH" if left else "ERASE", "finish the install" if left else "erase this Palma and install BookedOS"):
            saved.close()
            return False
        job = writer.Job.carry_on(left["path"]) if left else writer.Job(self.jobs, "install", self.s.unit, payload=p.id, backup=folder.name)
        try:
            writer.install(self.s, st, p, job, fresh=not left, progress=ui.progress)
        finally:
            job.close()
            p.close()
            saved.close()
        ui.ok("BookedOS is on the Palma, and every byte of it was checked")
        self.restart("The first start takes several minutes, and the screen may keep its old picture for a while.")
        return True

    def restore(self):
        ui, st = self.ui, self.look()
        found = backup.find(self.backups, self.s.unit)
        others = len(backup.find(self.backups)) - len(found)
        if others:
            ui.say(f"  {others} backup(s) here are from another Palma: a backup only goes back onto the one it came from.")
        if not found:
            ui.say("  There is no finished backup of this Palma in the backups folder.")
            return False
        ui.say("  Which backup?")
        i = ui.pick([f"{m['started']}, {SYSTEM[m['system']]}" for _, m in found])
        if i is None:
            return False
        folder, m = found[i]
        if m["sizes"] != {str(k): v for k, v in st["sizes"].items()}:
            raise backup.BackupError("this backup does not fit this Palma's storage")
        self.checked(folder)
        classes = device.classify(st["parts"], st["sizes"], self.profile)
        reader, keep, approved = backup.Reader(folder), set(), set()
        try:
            ui.say("  Comparing the Palma with the backup. Nothing is written yet.")
            flags, begun = set(), writer.begun(st["left"]) if st["half"] else set()           # not half written: all of them were finished
            diff = writer.compare(self.s, reader, classes, progress=ui.progress, flags=flags)
            writer.stop_if_excluded(diff)
            at = st["parts"]["devinfo"]
            for name in sorted({d[0] for d in diff if d[1] == "protected"}):
                what, hint = PROTECTED[name]
                if name in begun:
                    ui.say(f"\n  {name} ({what}) was being put back when the restore stopped. It is put back now.")
                    approved.add(name)
                    continue
                ui.say(f"\n  {name} ({what}) differs from the backup. It belongs to this one Palma, so it is asked about on its own.")
                if st["half"] and not (st["left"] and st["left"]["kind"] == "restore"):         # what another folder began is not known here
                    ui.say("  Was a restore from another folder stopped on this Palma? Then half of it may be written: put it back.")
                    hint = ""
                was = reader.read(at["lun"], at["offset"], device.BLOCK)[13] == 1
                if name == "devinfo" and st["unlocked"] in (True, False) and was != st["unlocked"]:
                    ui.say(f"  This backup is of the {'unlocked' if was else 'locked'} Palma. With KEEP it stays {'locked' if was else 'unlocked'}: Boox's system then cannot open the old data in this\n"
                           f"  backup, and is likely to ask for a reset. devinfo {'unlocks' if was else 'locks'} it again, so that the data can open: nobody has tried that.")
                v = ui.ask(f"Type {name} to put it back, KEEP to leave it as it is, or press Enter to stop"
                           + (". Suggested: KEEP, its secure storage works with a counter no backup can hold" if hint else ""))
                if v not in (name, "KEEP"):
                    ui.say("  Stopped. Nothing was written.")
                    return False
                (approved if v == name else keep).add(name)
            locked = reader.read(at["lun"], at["offset"], device.BLOCK)[13] != 1 if "devinfo" in approved else st["unlocked"] is not True
            if m["system"] == "BookedOS" and locked:
                raise writer.WriteError("this backup is of BookedOS, and the Palma would be locked with it: a locked Palma does not start BookedOS. "
                                        "Nothing was written. Put devinfo back too, if this backup has the unlocked mark, or choose another backup")
            diff = [d for d in diff if d[0] not in keep]
            m_at = st["parts"]["misc"]
            if st["waiting"] if "misc" in keep else device.command_waiting(reader.read(m_at["lun"], m_at["offset"], device.BLOCK)):
                ui.warn(f"A command for the next restart (recovery or a reset) is waiting in {'the Palma' if 'misc' in keep else 'this backup'}, in misc. It would be "
                        "carried out after the restore, and a factory reset would erase what is put back.")
                if not ui.yes("Go on anyway?"):
                    ui.say("  Stopped. Nothing was written.")
                    return False
            if diff or st["half"]:
                ui.say(f"\n  {sum(d[4] for d in diff) / 1e9:.1f} GB differ. What is on the Palma now is replaced by the backup from {m['started']}.")
                if not ui.word("RESTORE", "put the backup back"):
                    return False
                job = writer.Job(self.jobs, "restore", self.s.unit, backup=folder.name, begun=sorted(begun & set(PROTECTED)))
                try:
                    writer.restore(self.s, st, reader, job, diff, keep, approved, ui.progress)
                finally:
                    job.close()
            if st["left"]:                                   # the job that was left is settled by this restore
                writer.settle(st["left"], "restore")
            if "devinfo" not in keep and self.unlocks().get(self.s.unit) == "writing":
                self.unlocks(**{self.s.unit: None})          # the lock mark is the backup's again
        finally:
            reader.close()
        ui.ok("the Palma is exactly as in the backup" + (", except what you kept: " + ", ".join(sorted(keep)) if keep else ""))
        if flags:
            ui.say("  The bootloader's notes about past starts differ from the backup. This installer never changes them.")
        if not st["slot_good"]:
            ui.warn("the bootloader has marked the system as not starting well. If the Palma does not start now, keep this folder "
                    "and ask for help before trying anything else")
        self.restart("")
        return True

    def unlock(self):
        ui, st = self.ui, self.look()
        state = self.mark(st)
        begun = state == "writing"
        if st["unlocked"] and not begun:
            if state != "written":
                ui.ok("this Palma's bootloader is already unlocked; there is nothing to do")
                return True
            return self.unlock_next()
        if not st["slot_good"]:
            raise writer.WriteError("the bootloader has not marked this Palma's system as starting well. Unlocking needs a system that starts; nothing was written")
        if st["half"] or st["unlocked"] is None and not begun:
            raise writer.WriteError("this Palma is only partly written: choose Restore a backup first" if st["half"] else
                                    "it could not be read whether this Palma is locked; nothing was written")
        if not begun:                                            # what Install would refuse anyway must not cost anybody's data
            if st["other_stops"]:
                raise writer.WriteError("BookedOS could not be installed on it afterwards: " + "; ".join(st["other_stops"]) + ". Nothing was written")
            self.fits(st)
        ui.say("\n  Only for a Palma whose bootloader is locked. At your own risk: this has never been tried on a locked Palma.\n"
               "  Its bootloader has no unlock command, so this installer sets the lock mark it keeps in its storage, two bytes.\n"
               "  Boox's system then cannot open its old data any more: expect it to ask for a factory reset, or to do one by itself.\n"
               "  Everything on the Palma is lost. If Boox's system does not start afterwards, nobody has proven a way back.\n"
               "  The backup keeps your old data, but only a Palma that is locked again could open it, and nobody has tried that.")
        if not begun and self.own_backup(st, offer=True) is None or not ui.word("UNLOCK", "unlock this Palma"):
            return False
        at, before = st["parts"]["devinfo"], self.s.unit + " before"
        if not begun:                                            # kept first, whole: a try that is cut off is repaired from this
            self.unlocks(**{before: self.s.read(at["lun"], at["offset"], device.BLOCK).hex(), self.s.unit: "writing"})
        writer.unlock(self.s, st, bytes.fromhex(self.unlocks()[before]) if begun else None)
        self.unlocks(**{self.s.unit: "written"})
        return self.unlock_next()

    def unlock_next(self):
        ui = self.ui
        ui.ok("the lock mark is set to unlocked, and was read back")
        ui.say("  Now restart it, let Boox's system start or reset itself, and turn on USB debugging again. Then run\n"
               "     adb shell getprop ro.boot.verifiedbootstate\n"
               "  The answer orange means it worked: run  adb reboot edl  and choose Install BookedOS.")
        self.restart("")
        return True

    # ---- leaving EDL mode
    def held(self):
        """Why this Palma must not be restarted now, or None. Looked at afresh: a restart is the way out of EDL mode, and
        a Palma that does not start has no proven way back into it."""
        left = self.s.unit and writer.unfinished(self.jobs, self.s.unit)
        try:
            st = device.check(self.s, self.profile, known=self.known())
            mark = self.mark(st)
        except device.Refused:                                   # not a Palma for this installer: then nothing was changed here either
            return "it could not be looked at" if left else None
        except EXPECTED:
            return "it could not be looked at"
        if not st["table_ok"]:
            return "it is only partly written. Choose the job again"
        if left and left["sent"] and left["failed"]:
            return f"what the {left['kind']} wrote did not check out. Choose it again"
        if mark == "writing":
            return "its lock mark was not read back whole. Choose Unlock again, or Restore a backup and put devinfo back"
        if st["parts"]["boot_" + st["slot"]]["attrs"] & device.UNBOOTABLE:
            return "its bootloader has given up on starting this system, and that note is not this installer's to change. Ask for help before you restart it"
        return None

    def restart(self, note):
        why = self.held()
        if why:
            self.ui.warn(f"The Palma stays in EDL mode: {why}. Leave the cable in, and do not hold the power button")
            return
        if note:
            self.ui.say("  " + note)
        if self.ui.yes("Restart the Palma now?"):
            if self.s.reset():
                self.ui.ok("the Palma restarts; you can unplug it")
            else:
                self.ui.warn("the Palma did not take the restart: hold its power button until it restarts")
            self.s = None

    def leave(self):
        """At the end: never restart a Palma that would not start, or could not be looked at."""
        if self.s is None or self.s.lost:
            return
        left = self.s.unit and writer.unfinished(self.jobs, self.s.unit)
        if left and left["sent"]:
            self.ui.warn(f"The last check of the {left['kind']} was not finished. Choosing it again before a restart does that check")
        self.restart("")
        if self.s:
            self.s.close()

    def do(self, job) -> bool:
        """One job, with every way it can end said in plain words."""
        try:
            with KeepAwake():
                return bool(job())
        except KeyboardInterrupt:
            self.ui.say("\n  Stopped.")
        except session.SessionLost as e:
            self.ui.bad(f"The connection to the Palma was lost ({e}).")
            self.ui.say("  Check the cable, then choose again. If it is no longer found, it needs EDL mode again (README.md).")
        except session.SessionError as e:
            self.ui.bad(str(e))
            self.ui.say(EDL_HELP)
            if writer.unfinished(self.jobs):
                self.ui.say("  A Palma with an unfinished install or restore cannot take that command: see README.md,\n  \"If a job was interrupted\".")
        except EXPECTED as e:
            self.ui.bad(str(e))
        except OSError as e:
            self.ui.bad(f"This computer could not do it: {e}")
            self.ui.log(traceback.format_exc())
        if self.s is not None and self.s.unit and writer.unfinished(self.jobs, self.s.unit):
            self.ui.say(HALF_WRITTEN)
        return False


def menu(ui, kit) -> int:
    while not ui.eof:
        ui.head("What would you like to do?")
        i = ui.pick(["Check the Palma (changes nothing)", "Back up the whole Palma (changes nothing on it)", "Install BookedOS (erases the Palma)",
                     "Restore a backup", "Unlock the bootloader (only for a locked Palma, erases it)", "Quit"])
        if i == 5:
            break
        if i is not None:
            kit.do((kit.check, kit.back_up, kit.install, kit.restore, kit.unlock)[i])
    kit.leave()
    return 0


def main(argv) -> int:
    if argv not in ([], ["--dry-run"]):
        print(__doc__)
        return 2
    if sys.version_info < (3, 10):
        print("Python 3.10 or newer is needed.")
        return 1
    dry = bool(argv)
    ui = Ui(None if dry else HERE / "logs" / time.strftime("session-%Y%m%d-%H%M%S.log"))
    ui.head("BookedOS installer for the Boox Palma")
    for line in diag.computer(HERE):
        ui.log(line)
    try:
        if dry:
            import simdev
            with tempfile.TemporaryDirectory() as td:
                ui.warn("dry run: a small pretend Palma, nothing real is touched")
                palma, payload = simdev.Palma(), Path(td) / "payload"
                simdev.pretend_payload(payload, palma.profile)
                return menu(ui, Kit(ui, td, payload, lambda: simdev.PretendSession(palma, ui.log), palma.profile))
        (HERE / ".state").mkdir(exist_ok=True)
        os.chdir(HERE / ".state")                            # the EDL tool leaves a file with the unit's serial where it is started
        with OneAtATime():
            return menu(ui, Kit(ui, HERE, HERE / "payload", lambda: connect(ui, HERE)))
    except session.SessionError as e:
        ui.bad(str(e))
        return 1
    except KeyboardInterrupt:
        ui.say("\n  Stopped.")
        return 1
    except Exception:
        ui.log(traceback.format_exc())
        raise


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
