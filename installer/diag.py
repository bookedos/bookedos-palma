# SPDX-License-Identifier: AGPL-3.0-only
"""What a session's log needs when something goes wrong, without serial numbers or the name of the computer's user
(scrub). Adapted from the shared installer's diag.py."""
import logging
import os
import platform
import re
import sys
from pathlib import Path


def home_forms() -> list:
    out = set()
    for h in (str(Path.home()), os.environ.get("USERPROFILE", ""), os.environ.get("HOME", "")):
        if len(h.strip("/\\")) > 3:
            out |= {h, h.replace("\\", "/"), h.replace("\\", "\\\\")}
    return sorted(out, key=len, reverse=True)


_SERIALS = [
    (re.compile(r"(?i)(?<![a-z])SN:[0-9a-f]{6,}"), "SN:..."),                                               # the Palma's USB name
    (re.compile(r"\b[0-9a-f]{8}/(?=\d{1,3}:\d)"), ".../"),                                         # a unit: chip/maker:serial
    (re.compile(r"\b(\d{1,3}):(\d{6,10})\b"), lambda m: f"{m[1]}:...{m[2][-3:]}"),                    # a unit: maker:serial
    (re.compile(r"(?i)(serial(?:[ _]?num(?:ber)?)?[\"']?\s*[:=]\s*[\"']?)(0x)?[0-9a-f]{5,}(\s*\(0x[0-9a-f]+\))?"), r"\1..."),
    # a user's folder: a name with spaces in it up to the next separator ("C:\\Users\\Jane Doe\\Desktop" kept " Doe" once),
    # else one word
    (re.compile(r"(?i)(/Users|/home|[A-Z]:\\Users)([/\\])(?:[^/\\\r\n\"']+(?=[/\\])|[^/\\\s\"']+)"), r"\1\2..."),
]


def scrub(s: str, homes=home_forms()) -> str:
    for h in homes:
        s = s.replace(h, "~")
    for pat, new in _SERIALS:
        s = pat.sub(new, s)
    return s


def computer(folder: Path) -> list:
    import shutil
    lines = [f"computer: {platform.platform()}, {platform.machine()}, {os.cpu_count()} cores",
             f"Python {platform.python_version()} {'64' if sys.maxsize > 2**32 else '32'}-bit, text {sys.stdout.encoding}"]
    try:
        import txlog
        kind = txlog.volume_kind(folder)
    except Exception as e:  # noqa: BLE001 the log is best effort
        kind = f"unknown ({type(e).__name__})"
    try:
        d = shutil.disk_usage(folder)
        lines.append(f"drive of this folder: {kind}, {d.free >> 30} of {d.total >> 30} GB free, path length {len(str(folder))}")
    except OSError as e:
        lines.append(f"drive of this folder: {kind}, {e}")
    return lines


class ToolMessages(logging.Handler):
    """The flashing tool's own messages (its loader's refusals among them), into the session's log and off the screen."""
    LIMIT = 2000

    def __init__(self, log):
        super().__init__(logging.INFO)
        self.log_line, self.count = log, 0

    def emit(self, record):
        text = record.getMessage().strip()
        if text and self.count < self.LIMIT:
            self.count += 1
            self.log_line(f"[{record.name.rsplit('.', 1)[-1]}] {text}")


def listen(log):
    """After the tool is imported: its loggers answer to this session's log only."""
    root = logging.getLogger()
    for h in list(root.handlers):
        if isinstance(h, (logging.StreamHandler, ToolMessages)) and not isinstance(h, logging.FileHandler):
            root.removeHandler(h)
    root.addHandler(ToolMessages(log))
