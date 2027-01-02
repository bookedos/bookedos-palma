#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Build the BookedOS image other people's Palmas get, and pack the installer's image folder from it. Host only.

  python3 -I tools/build_release.py VERSION BUILD        e.g. 1.0.0 2026122638

The test systems (build_test_system.sh) trust this computer over USB: the base recipe bakes its debugging key into
/system/product/etc/security/adb_keys, opens Qualcomm's diagnostic port and leaves rooted debugging on. A layer image of
a test system is therefore NEVER the source of a kit (found 2026-12-26: test system 37's "plain" image held the key). This
runs the same recipe with its release switches, then the Palma layer, the release key on every app of ours (sign_apps.py),
the policy check, and a search of the finished
image for this computer's key, its folders, the unit's serial and any private address; anything found stops it.

Out, in downloads/release/palma1-bookedos-VERSION/: system.img, super/ (super.img, vbmeta_b, manifest), payload/ (what the
installer takes; Boox's vendor files are zeros in it). The updater's public root key and first
key list come from $BOOKEDOS_KEYS (else ~/BookedOS-keys) and $BOOKEDOS_CHANNEL (else ../bookedos-channel).
"""
import gzip, hashlib, importlib.util, io, json, mmap, multiprocessing, os, re, shutil, subprocess, sys, tempfile, zipfile, zlib
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PRIVATE = f"{ROOT}/tools/public/private-words.txt"
UPDATE_KEYS = ["--root-key-pub", f"{os.environ.get('BOOKEDOS_KEYS') or os.path.expanduser('~/BookedOS-keys')}/root-1.pub.pem",
               "--keys-json", f"{os.environ.get('BOOKEDOS_CHANNEL') or os.path.realpath(ROOT + '/../bookedos-channel')}/site/v2/keys.json"]
BASE, DEBUGFS = f"{ROOT}/downloads/palma-base", "/opt/homebrew/opt/e2fsprogs/sbin/debugfs"


def run(log, *cmd):
    with open(log, "w") as f:
        r = subprocess.run([sys.executable, "-I", *cmd], cwd=BASE, stdout=f, stderr=subprocess.STDOUT)
    if r.returncode:
        sys.exit(f"[!!]  {os.path.basename(cmd[0])}: see {log}\n" + "\n".join(open(log).read().splitlines()[-5:]))
    print(f"[ok]   {os.path.basename(cmd[0])}")


def layer():
    s = importlib.util.spec_from_file_location("layer", f"{ROOT}/tools/palma_device_layer.py"); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
    return m


def signing():
    s = importlib.util.spec_from_file_location("signing", f"{ROOT}/tools/sign_apps.py"); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
    return m


def cat(img, path):
    return subprocess.run([DEBUGFS, "-R", f"cat {path}", img], capture_output=True, text=True, errors="replace").stdout


def pieces(name, data, tmp, deep=0):
    """data itself, and everything packed inside it, unpacked: zips (apps, jars, APEX), an APEX's own file system, gzip."""
    yield name, data
    if deep > 5:
        return
    if data[:2] == b"PK":
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as z:
                for i in z.infolist():
                    if i.file_size and (i.compress_type or i.filename.endswith((".img", ".apk", ".jar", "original_apex", ".zip", ".gz"))):
                        yield from pieces(f"{name} > {i.filename}", z.read(i), tmp, deep + 1)
        except (zipfile.BadZipFile, zlib.error, NotImplementedError, EOFError) as e:
            yield f"UNREADABLE {name}: {e}", b""
    elif data[:2] == b"\x1f\x8b":
        try:
            yield from pieces(f"{name} > gzip", gzip.decompress(data), tmp, deep + 1)
        except (OSError, zlib.error, EOFError):
            pass                                                           # two bytes that only look like it
    elif data[1080:1082] == b"\x53\xef":
        with tempfile.TemporaryDirectory(dir=tmp) as d:
            open(f"{d}/img", "wb").write(data); os.mkdir(f"{d}/t")
            subprocess.run([DEBUGFS, "-R", f"rdump / {d}/t", f"{d}/img"], capture_output=True)
            n = 0
            for p in files(f"{d}/t"):
                n += 1
                yield from pieces(f"{name} > {p[len(d) + 2:]}", open(p, "rb").read(), tmp, deep + 1)
            if not n:
                yield f"UNREADABLE {name}: no file came out of it", b""


def files(top):
    return sorted(p for d, _, fs in os.walk(top) for f in fs if os.path.isfile(p := os.path.join(d, f)) and not os.path.islink(p))


def look(job):
    paths, words, tmp = job
    any_case, n, bad = re.compile(b"|".join(re.escape(w.encode()) for w in words), re.I), 0, []
    for p in paths:
        for name, data in pieces(p.split("/files/", 1)[1], open(p, "rb").read(), tmp):
            n += 1
            if name.startswith("UNREADABLE"):
                bad.append(name)
            elif hit := any_case.search(data):
                bad.append(f"{hit[0]!r} in {name}")
    return n, bad


def inside(img, words):
    """Every file of the image on its own, so one kept in several places on the disk is whole, and everything packed in it."""
    with tempfile.TemporaryDirectory(prefix="release-", dir=os.path.dirname(os.path.abspath(img))) as t:
        os.mkdir(f"{t}/files"); os.mkdir(f"{t}/tmp")
        subprocess.run([DEBUGFS, "-R", f"rdump / {t}/files", img], capture_output=True)
        todo = sorted(files(f"{t}/files"), key=os.path.getsize, reverse=True); k = 8
        with multiprocessing.Pool(k) as pool:
            got = pool.map(look, [(todo[i::k * 4], words, f"{t}/tmp") for i in range(k * 4)], chunksize=1)
    return len(todo), sum(n for n, _ in got), [b for _, x in got for b in x]


def clean(img):
    """What must not be in an image somebody else gets. Returns the problems."""
    key = open(os.path.expanduser("~/.android/adbkey.pub")).read().split()[0]
    needles = {"this computer's debugging key": key[:60], "a folder of this computer": os.path.expanduser("~"), "a drive of this computer": "/Volumes/" + ROOT.split("/")[2] if ROOT.startswith("/Volumes/") else ROOT}
    with open(PRIVATE) as f:                                               # one a line: this unit's serial, names, addresses
        needles.update({f"a private word ({n!r})": n for n in f.read().splitlines() if n and not n.startswith("#")})
    bad = []
    with open(img, "rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as m:
        bad += [f"{what} (at byte {m.find(n.encode())})" for what, n in needles.items() if m.find(n.encode()) >= 0]
        if m.find(b"_ONYX\0") >= 0 or m.find(b"VD1400-G_ONYX") >= 0:
            bad.append("the other panel's e-ink table")
    n_files, n, found = inside(img, list(needles.values()))
    bad += found + signing().problems(img)
    if n_files < 3000 or n < 30000:
        bad.append(f"only {n_files} files and {n} pieces could be looked into")
    if n := layer().wipe_free(img, write=False):
        bad.append(f"{n} free blocks still hold old bytes")
    root = subprocess.run([DEBUGFS, "-R", "stat /adb_keys", img], capture_output=True, text=True).stdout
    if "Inode:" in root and 'Fast link dest: "/product/etc/security/adb_keys"' not in root:       # Android's own link, to a file that is not there
        bad.append("/adb_keys is a file")
    for p in ("/system/product/etc/security/adb_keys", "/waveform/eink_waveform.wbf"):
        if "Inode:" in subprocess.run([DEBUGFS, "-R", f"stat {p}", img], capture_output=True, text=True).stdout:
            bad.append(f"{p} is in it")
    feeds = ["palma1-lineage-stable"]      # one list for everybody since 1.0.7
    try:
        ch = json.loads(cat(img, "/system/etc/bookedos/channel.json"))
        if ch.get("feeds") != feeds or ch.get("default") != feeds[0]:
            bad.append("the update lists are another model's")
    except ValueError:
        bad.append("no update lists")
    for p in ("/system/priv-app/BookedUpdater/BookedUpdater.apk", "/system/etc/bookedos/keys/root-1.pem", "/system/etc/bookedos/keys.json", "/system/bin/bookedos-earlyguard"):
        if "Inode:" not in subprocess.run([DEBUGFS, "-R", f"stat {p}", img], capture_output=True, text=True).stdout:
            bad.append(f"{p} is missing")
    props, conf = cat(img, "/system/build.prop"), cat(img, "/system/etc/booxos/epd.conf.default")
    for want in ("ro.debuggable=0", "ro.adb.secure=1", "persist.vendor.usb.config=adb"):
        if want not in props.splitlines():
            bad.append(f"build.prop lacks {want}")
    if "root_access" in props or "adb_root=0" not in conf.splitlines() or "adb_root=1" in conf:
        bad.append("rooted debugging is on")
    return bad


def main(version, build):
    if not re.fullmatch(r"\d+\.\d+\.\d+", version) or not re.fullmatch(r"\d{10}", build):
        sys.exit(__doc__)
    out = f"{ROOT}/downloads/release/palma1-bookedos-{version}"
    if os.path.exists(out):
        sys.exit(f"{out} is there already: another version, or move it away")
    os.makedirs(out)
    raw = f"{out}/go7-bookedos-{version}-system.img"                    # the base recipe insists on its own file name
    run(f"{out}/recipe.log", f"{ROOT}/tools/palma_recipe.py", f"{BASE}/lineage-ginkgo-assembled.img", raw, "--release", *UPDATE_KEYS, "--version", version, "--build", build)
    img = f"{out}/system.img"
    run(f"{out}/layer.log", f"{ROOT}/tools/palma_device_layer.py", raw, img)
    os.unlink(raw)
    run(f"{out}/sign.log", f"{ROOT}/tools/sign_apps.py", img)                # before the search: the image is final from here
    run(f"{out}/policy.log", f"{ROOT}/tools/palma_policy_check.py", img)
    bad = clean(img)
    if bad:
        sys.exit("[!!]  not an image for other people: " + "; ".join(bad))
    print("[ok]   nothing of this computer, this unit or its owner in the image; no trusted computer, rooted debugging off")
    run(f"{out}/super.log", f"{ROOT}/tools/build-palma-super.py", img, f"{out}/super")
    run(f"{out}/payload.log", f"{ROOT}/installer/make_payload.py", f"{out}/super", "--name", f"BookedOS {version} for the Boox Palma", "--build", build,
        "--to", f"{out}/payload", "--runtime", f"{ROOT}/installer/payload/runtime")
    for f in ("super.img", "system_b.img", "product_b.img", "system_ext_b.img"):       # rebuilt in seconds; the packed image stays
        os.unlink(f"{out}/super/{f}")
    print("[ok]  ", out)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--check":
        sys.exit("\n".join("[!!]  " + b for b in clean(sys.argv[2])) or None)
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(*sys.argv[1:])
