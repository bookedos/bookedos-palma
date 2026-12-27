#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Count the instructions in ARM64 ELF files that an ARMv8.0 CPU (the Palma's Kryo 260) cannot run, and tell apart the
ones that are guarded by a CPU check from the ones that are not.

  guarded:   inside an "outline atomics" helper: the LSE instruction sits a few instructions after a
             `cbz/cbnz w16|w17` on the "CPU has LSE" flag, with the ldxr/stxr fallback on the other branch.
             This is how Google's Android 17 GSI runs on ARMv8.0.
  unguarded: anything else (LSE atomics, RCpc ldapr, dot product, rdma): SIGILL on the Palma if it runs.
             libc's string routines may pick a dotprod variant through ifunc after checking HWCAP; those are
             listed per function so they can be judged by name.

usage: python3 -I tools/armv8_check.py FILE_OR_DIR [...]   (prints one line per file with unguarded > 0, then totals)
"""
import collections, os, re, subprocess, sys

OBJDUMP = "/opt/homebrew/opt/llvm/bin/llvm-objdump"
V81 = re.compile(r"^(cas|casp|ldadd|ldclr|ldeor|ldset|ldsmax|ldsmin|ldumax|ldumin|swp|stadd|stclr|steor|stset|"
                 r"stsmax|stsmin|stumax|stumin|ldapr|ldapur|stlur|sdot|udot|sqrdmlah|sqrdmlsh)")
GUARD = re.compile(r"^cbn?z\s+w1[67],")
WINDOW = 6


def is_elf64_arm(p):
    try:
        with open(p, "rb") as f:
            h = f.read(20)
    except OSError:
        return False
    return len(h) == 20 and h[:4] == b"\x7fELF" and h[4] == 2 and h[18:20] == b"\xb7\x00"


def scan(path):
    out = subprocess.run([OBJDUMP, "-d", "--no-show-raw-insn", "--no-leading-addr", path],
                         capture_output=True, text=True).stdout
    guarded, unguarded, funcs = collections.Counter(), collections.Counter(), collections.Counter()
    recent, func = [], "?"
    for line in out.splitlines():
        if line.endswith(">:"):
            func, recent = line[line.find("<") + 1:-2], []
            continue
        ins = line.strip()
        if not ins or ins.startswith(("Disassembly", "file format")) or ins.endswith(":"):
            continue
        m = V81.match(ins)
        if m:
            op = ins.split()[0]
            if any(GUARD.match(r) for r in recent[-WINDOW:]):
                guarded[op] += 1
            else:
                unguarded[op] += 1
                funcs[func] += 1
        recent.append(ins)
        if len(recent) > WINDOW:
            recent.pop(0)
    return guarded, unguarded, funcs


def main():
    files = []
    for a in sys.argv[1:]:
        if os.path.isdir(a):
            for root, _, fs in os.walk(a):
                files += [os.path.join(root, f) for f in fs]
        else:
            files.append(a)
    files = [f for f in files if not os.path.islink(f) and os.path.isfile(f) and is_elf64_arm(f)]
    tg, tu, bad = collections.Counter(), collections.Counter(), 0
    for f in sorted(files):
        g, u, fn = scan(f)
        tg += g; tu += u
        if u:
            bad += 1
            print("%-70s unguarded %5d %s  in %s" % (f, sum(u.values()), dict(u.most_common(4)),
                                                       ", ".join(n for n, _ in fn.most_common(3))))
    print("files scanned %d, files with unguarded %d, guarded %d, unguarded %d %s"
          % (len(files), bad, sum(tg.values()), sum(tu.values()), dict(tu.most_common(6))))


if __name__ == "__main__":
    main()
