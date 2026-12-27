#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Compile a candidate system image's split SELinux policy with the PALMA's vendor policy, the way first-stage init
does at boot (plat + mapping 30.0 + compat + system_ext + product + the vendor's plat_pub_versioned + vendor_sepolicy,
-m -M true -G -N, policy versions 30 and 31), using the candidate's own secilc in an arm64 Linux container. A failure
here means init cannot load policy and reboots to the bootloader (the first ginkgo DSU boot, 2026-11-19).

The Palma vendor policy is read from the verified backup's vendor_b (stock 4.2). Read-only on both images.

  python3 -I tools/palma_policy_check.py CANDIDATE.img
"""
import os, shutil, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEBUGFS = "/opt/homebrew/opt/e2fsprogs/sbin/debugfs"
VENDOR = f"{ROOT}/backups/palma-whole-2026-11-19/parts-4.2/vendor_b.img"
WORK = f"{ROOT}/downloads/selp-check"           # under /Volumes: the container (colima) can mount it
NETWORK_RULE = "(allow network_stack fs_bpf (file (read getattr)))"
SYS = {"plat_sepolicy.cil": "/system/etc/selinux/plat_sepolicy.cil",
       "mapping30.0.cil": "/system/etc/selinux/mapping/30.0.cil",
       "mapping30.0.compat.cil": "/system/etc/selinux/mapping/30.0.compat.cil",
       "system_ext_sepolicy.cil": "/system/system_ext/etc/selinux/system_ext_sepolicy.cil",
       "product_sepolicy.cil": "/system/product/etc/selinux/product_sepolicy.cil",
       "bin/secilc": "/system/bin/secilc", "bin/bootstrap/linker64": "/system/bin/bootstrap/linker64",
       "bin/bootstrap/libc.so": "/system/lib64/bootstrap/libc.so", "bin/bootstrap/libdl.so": "/system/lib64/bootstrap/libdl.so",
       "bin/bootstrap/libm.so": "/system/lib64/bootstrap/libm.so"}
VEN = {"plat_pub_versioned.cil": "/etc/selinux/plat_pub_versioned.cil", "vendor_sepolicy.cil": "/etc/selinux/vendor_sepolicy.cil",
       "plat_sepolicy_vers.txt": "/etc/selinux/plat_sepolicy_vers.txt"}
SCRIPT = r'''cd /w
S="env LD_LIBRARY_PATH=/w/g/bin/bootstrap /w/g/bin/bootstrap/linker64 /w/g/bin/secilc"
IN="g/mapping30.0.compat.cil g/system_ext_sepolicy.cil g/product_sepolicy.cil v/plat_pub_versioned.cil v/vendor_sepolicy.cil"
for c in 30 31; do $S g/plat_sepolicy.cil -m -M true -G -N -c $c g/mapping30.0.cil -o c$c.bin -f /dev/null $IN > c$c.log 2>&1; echo "c$c $?"; done
'''


def pull(img, files, dest):
    cmds = []
    for local, path in files.items():
        os.makedirs(os.path.dirname(f"{dest}/{local}"), exist_ok=True)
        cmds.append(f"dump {path} {dest}/{local}")
    subprocess.run([DEBUGFS, "-f", "-", img], input="\n".join(cmds) + "\n", capture_output=True, text=True)
    missing = [l for l in files if not os.path.exists(f"{dest}/{l}")]
    if missing:
        sys.exit("could not read from %s: %s" % (img, missing))


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    shutil.rmtree(WORK, ignore_errors=True)
    pull(sys.argv[1], SYS, f"{WORK}/g")
    if NETWORK_RULE not in open(f"{WORK}/g/plat_sepolicy.cil").read():   # without it Android restarts after Wi-Fi comes up (2026-12-27)
        sys.exit("POLICY LACKS " + NETWORK_RULE + " (tools/palma_recipe.py step 4)")
    pull(VENDOR, VEN, f"{WORK}/v")
    for b in ("bin/secilc", "bin/bootstrap/linker64"):
        os.chmod(f"{WORK}/g/{b}", 0o755)
    vers = open(f"{WORK}/v/plat_sepolicy_vers.txt").read().strip()
    if vers != "30.0":
        sys.exit("the Palma vendor policy is %s, not 30.0: the mapping file to use changes" % vers)
    open(f"{WORK}/run.sh", "w").write(SCRIPT)
    env = dict(os.environ, PATH="/opt/homebrew/bin:" + os.environ["PATH"])
    r = subprocess.run(["docker", "run", "--rm", "--platform", "linux/arm64", "-v", f"{WORK}:/w", "debian:bookworm-slim",
                        "sh", "/w/run.sh"], capture_output=True, text=True, env=env)
    res = dict(l.split() for l in r.stdout.splitlines() if len(l.split()) == 2)
    ok = res.get("c30") == "0" and res.get("c31") == "0"
    for c in ("c30", "c31"):
        log = [l for l in open(f"{WORK}/{c}.log").read().splitlines() if "linker" not in l]
        print("%s: %s %s" % (c, "compiles" if res.get(c) == "0" else "FAILS (exit %s)" % res.get(c), " | ".join(log[:4])))
    print("POLICY OK with the Palma vendor" if ok else "POLICY FAILS with the Palma vendor: init would reboot to the bootloader")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
