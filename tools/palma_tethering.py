#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Build the Palma's tethering module: the Go 7's tools/gsi/build-tethering.py (the shared source's, not edited) run on ginkgo's
com.android.tethering capex, with one Palma step added in memory (each anchor must match exactly once):

  ClatCoordinator's label self-check: register_com_android_server_connectivity_ClatCoordinator verifies the clatd
  binary and the pinned BPF objects under /sys/fs/bpf/net_shared (owner, mode, SELinux label), logs each mismatch,
  then aborts system_server if any failed. The Palma's kernel (Onyx 4.19.157, built 2026-05-30) applies no genfscon
  labels below the bpf root (net_shared and its objects stay fs_bpf; the Go 7's 4.19.157 build labels them
  fs_bpf_net_shared), so system_server aborted every 5 s in the first ginkgo DSU boot (2026-11-19). The final
  `if (failed) abort()` branch (cmp w8,#1 ; b.eq -> bl abort) becomes a nop: the mismatches are still logged.
  Only CLAT (464xlat, IPv4 over IPv6-only networks) depends on those labels.

  python3 -I tools/palma_tethering.py <ginkgo com.android.tethering.capex> <out-dir> <tag>
"""
import os, sys

TOOL = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "downloads/shared/tools/gsi/build-tethering.py")

CLAT = r'''
CLAT_LIB = "/lib64/libservice-connectivity.so"
NOP = bytes.fromhex("1f2003d5")


def find_clat_abort(so):
    """File offset of the `b.eq <bl abort>` right after `cmp w8, #0x1` in the ClatCoordinator register function."""
    od = "/opt/homebrew/opt/llvm/bin/llvm-objdump"
    sym = subprocess.run(["/opt/homebrew/opt/llvm/bin/llvm-nm", "-D", "--defined-only", so], capture_output=True, text=True).stdout
    m = re.search(r"^([0-9a-f]+) T _ZN7android56register_com_android_server_connectivity_ClatCoordinatorEP7_JNIEnv$", sym, re.M)
    if not m:
        sys.exit(BAD + "ClatCoordinator register function not found")
    start = int(m.group(1), 16)
    dis = subprocess.run([od, "-d", "--no-show-raw-insn", "--start-address=%#x" % start, "--stop-address=%#x" % (start + 0x1000), so],
                         capture_output=True, text=True).stdout
    ins = re.findall(r"^\s+([0-9a-f]+):\s+(\S+)\s*(.*)$", dis, re.M)
    abort_at = {int(a, 16) for a, op, arg in ins if op == "bl" and "<abort@plt>" in arg}
    hits = []
    for i in range(1, len(ins)):
        a, op, arg = ins[i]
        if op == "b.eq" and ins[i - 1][1] == "cmp" and ins[i - 1][2].startswith("w8, #0x1"):
            t = int(arg.split()[0], 16)
            if t in abort_at:
                hits.append(int(a, 16))
    if len(hits) != 1:
        sys.exit(BAD + "ClatCoordinator abort branch: %d candidates, expected 1" % len(hits))
    return hits[0]          # this library maps .text at file offset == vaddr (checked below by the byte shape)


def palma_clat(fs, w):
    so = f"{w}/clat.so"
    dfs(fs, f"dump {CLAT_LIB} {so}")
    old = open(so, "rb").read()
    o = find_clat_abort(so)
    word = int.from_bytes(old[o:o + 4], "little")
    if (word & 0xff00001f) != 0x54000000:      # b.eq (cond 0) encoding
        sys.exit(BAD + "ClatCoordinator abort branch: offset %#x is not a b.eq" % o)
    new = bytearray(old); new[o:o + 4] = NOP
    write_in_place(fs, CLAT_LIB, old, bytes(new))
    dfs(fs, f"dump {CLAT_LIB} {so}.chk")
    if open(f"{so}.chk", "rb").read() != bytes(new):
        sys.exit(BAD + "ClatCoordinator: in-place write did not take")
    print(OK + f"{CLAT_LIB}: ClatCoordinator label-check abort branch at {o:#x} -> nop (Palma kernel: no bpf genfs subdir labels)")
    return o
'''

ADD = [
    ("def main(stock, out, tag):\n", CLAT + "\n\ndef main(stock, out, tag):\n"),
    ("    # 2. dex\n", "    clat_off = palma_clat(fs, w)\n\n    # 2. dex\n"),
    ('    dfs(dp, f"dump {JAR} {w}/final.jar")\n',
     '    dfs(dp, f"dump {CLAT_LIB} {w}/final_clat.so")\n'
     '    good = open(f"{w}/final_clat.so", "rb").read()[clat_off:clat_off + 4] == NOP\n'
     '    ok &= good\n'
     '    print((OK if good else BAD) + "final libservice-connectivity.so: ClatCoordinator abort branch is a nop")\n'
     '    dfs(dp, f"dump {JAR} {w}/final.jar")\n'),
]

src = open(TOOL).read()
for old, new in ADD:
    if src.count(old) != 1:
        sys.exit("build-tethering.py changed: anchor matches %d times: %r" % (src.count(old), old[:60]))
    src = src.replace(old, new)
sys.argv = [TOOL] + sys.argv[1:]
exec(compile(src, TOOL, "exec"), {"__name__": "__main__", "__file__": TOOL})
