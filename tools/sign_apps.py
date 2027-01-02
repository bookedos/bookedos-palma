#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Sign every BookedOS app and overlay in an image with the release key, in place. Host only; tools/build_release.py runs it.

  python3 -I tools/sign_apps.py IMAGE          sign, then check
  python3 -I tools/sign_apps.py --check IMAGE  only check

The builds are signed with the building computer's Android development key. Android updates an installed app only from a file
signed with the same key, so what other people get has to carry one key that stays. Here, on the finished image, so that the
pins of the recipe and the layer keep naming the builds that were tested: nothing in an app but its signature changes, and
that is compared entry by entry. Apps of LineageOS keep their own signatures.

The key: apps-1.key.pem and apps-1.cert.pem in $BOOKEDOS_KEYS (else ~/BookedOS-keys). It is never in a repository.
"""
import base64, glob, hashlib, importlib.util, os, re, subprocess, sys, tempfile, zipfile
from concurrent.futures import ThreadPoolExecutor
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KEYS = os.environ.get("BOOKEDOS_KEYS") or os.path.expanduser("~/BookedOS-keys")
CERT = "a0536f3d72da58c7d8469d36e6d44031816ca83477e869cb1f3349a8258acda3"      # sha256 of the release certificate: another key is refused
DEV = [b"U\x04\x03" + t + b"\x0dAndroid Debug" for t in (b"\x13", b"\x0c")]       # the name in every development certificate, as it is in the file
EXPECTED = 32
OURS = re.compile(r"/(Booked\w+|BooxOs\w+|EpdSettings|Jelly)\.apk$")


def layer():
    s = importlib.util.spec_from_file_location("layer", f"{ROOT}/tools/palma_device_layer.py"); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
    return m


def tool(*a):
    env = dict(os.environ); env.setdefault("JAVA_HOME", "/Applications/Android Studio.app/Contents/jbr/Contents/Home")
    exe = sorted(glob.glob(os.path.expanduser("~/Library/Android/sdk/build-tools/*/apksigner")))[-1]
    return subprocess.run([exe, *a], capture_output=True, text=True, env=env)


def signer(apk):
    r = tool("verify", "--print-certs", "--min-sdk-version", "33", apk)
    got = re.findall(r"certificate SHA-256 digest: (\w+)", r.stdout)
    return got[0] if r.returncode == 0 and len(set(got)) == 1 else None


def development(apk):
    data = open(apk, "rb").read()
    return any(d in data for d in DEV)


def apps(img, to):
    subprocess.run([layer().DEBUGFS, "-R", f"rdump / {to}", img], capture_output=True)
    return sorted(p[len(to):] for d, _, fs in os.walk(to) for f in fs if f.endswith(".apk") and not os.path.islink(p := os.path.join(d, f)))


def inside(apk):
    """What an app holds, without its signature: name, contents, how it is stored and where in the file it is aligned."""
    out = {}
    with zipfile.ZipFile(apk) as z, open(apk, "rb") as f:
        for i in z.infolist():
            if re.fullmatch(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))", i.filename):
                continue
            f.seek(i.header_offset + 26); n = f.read(4)
            at = i.header_offset + 30 + int.from_bytes(n[:2], "little") + int.from_bytes(n[2:], "little")
            page = i.compress_type == 0 and i.filename.endswith(".so")
            out[i.filename] = (hashlib.sha256(z.read(i)).hexdigest(), i.compress_type, i.compress_type or at % 4 == 0, not page or at % 4096 == 0)
    return out


def problems(img):
    bad = []
    with tempfile.TemporaryDirectory(prefix="signers-", dir=os.path.dirname(os.path.abspath(img))) as t:
        ours = [p for p in apps(img, t) if OURS.search(p)]
        bad += [f"{p} is signed with a development key" for p in apps_dev(t)]
        with ThreadPoolExecutor(8) as pool:
            bad += [f"{p} is not signed with the release key" for p, c in zip(ours, pool.map(lambda p: signer(t + p), ours)) if c != CERT]
    if len(ours) != EXPECTED:
        bad.append(f"{len(ours)} BookedOS apps and overlays, not {EXPECTED}")
    return bad


def apps_dev(top):
    return sorted(p[len(top):] for d, _, fs in os.walk(top) for f in fs if f.endswith(".apk") and not os.path.islink(p := os.path.join(d, f)) and development(p))


def sign_one(job):
    """One app, signed and compared with what it was. Returns what is wrong with it, or None."""
    old, new, der, cert = job
    r = tool("sign", "--key", der, "--cert", cert, "--v1-signing-enabled", "false", "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
             "--v4-signing-enabled", "false", "--alignment-preserved", "true", "--min-sdk-version", "33", "--in", old, "--out", new)
    if r.returncode or signer(new) != CERT:
        return f"could not be signed: {(r.stderr or 'another key than the one named here')[-300:]}"
    return None if inside(old) == inside(new) else "more than its signature changed"


def sign(img):
    lay = layer(); key, cert = f"{KEYS}/apps-1.key.pem", f"{KEYS}/apps-1.cert.pem"
    if not os.path.exists(key) or os.stat(key).st_mode & 0o077:
        sys.exit(f"[!!]  the release key is not in {KEYS}, or others can read it")
    with tempfile.TemporaryDirectory(prefix="signing-", dir=os.path.dirname(os.path.abspath(img))) as t:
        os.mkdir(f"{t}/in"); os.mkdir(f"{t}/new"); apps(img, f"{t}/in")
        todo = apps_dev(f"{t}/in")
        odd = [p for p in todo if not OURS.search(p)]
        if odd or len(todo) != EXPECTED:
            sys.exit(f"[!!]  {len(todo)} apps with a development key, not {EXPECTED}: {odd or todo}")
        cmds, want = [], {}
        with tempfile.TemporaryDirectory(prefix="key-") as k, ThreadPoolExecutor(8) as pool:       # this user's own temporary folder, for as long as it takes
            with open(os.open(f"{k}/der", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as f:     # apksigner takes the key in binary only
                f.write(base64.b64decode(re.search(r"BEGIN PRIVATE KEY-----(.+?)-----END", open(key).read(), re.S)[1]))
            for p, wrong in zip(todo, pool.map(sign_one, [(f"{t}/in{p}", f"{t}/new/{n}.apk", f"{k}/der", cert) for n, p in enumerate(todo)])):
                if wrong:
                    sys.exit(f"[!!]  {p}: {wrong}")
        for n, p in enumerate(todo):
            new = f"{t}/new/{n}.apk"
            st = lay.dfs(img, [f"stat {p}"]); mode = re.search(r"Mode: +0?(\d{3})\b", st)[1]
            lab = f"{t}/{n}.label"; lay.dfs(img, [f"ea_get -f {lab} {p} security.selinux"])
            if not re.search(r"User: +0 +Group: +0\b", st) or not os.path.getsize(lab):
                sys.exit(f"[!!]  {p}: another owner, or no label")
            cmds += [f"rm {p}", f"write {new} {p}", f"set_inode_field {p} mode 0100{mode}", f"set_inode_field {p} uid 0", f"set_inode_field {p} gid 0", f"ea_set -f {lab} {p} security.selinux"]
            want[p] = (new, lab, mode)
        lay.dfs(img, cmds, write=True)
        for p, (new, lab, mode) in want.items():
            lay.dfs(img, [f"dump {p} {t}/back", f"ea_get -f {t}/back.label {p} security.selinux"]); st = lay.dfs(img, [f"stat {p}"])
            if (open(f"{t}/back", "rb").read() != open(new, "rb").read() or open(f"{t}/back.label", "rb").read() != open(lab, "rb").read()
                    or re.search(r"Mode: +0?(\d{3})\b", st)[1] != mode or not re.search(r"User: +0 +Group: +0\b", st)):
                sys.exit(f"[!!]  {p} did not read back")
            os.unlink(f"{t}/back"); os.unlink(f"{t}/back.label")
    lay.wipe_free(img)
    r = subprocess.run([lay.E2FSCK, "-f", "-n", img], capture_output=True, text=True)
    if r.returncode:
        sys.exit("[!!]  e2fsck: " + r.stdout[-400:])
    print(f"[ok]   {len(want)} apps and overlays signed with the release key, nothing else in them changed; file system clean")


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[1] != "--check"):
        sys.exit(__doc__)
    if len(sys.argv) == 2:
        sign(sys.argv[1])
    bad = problems(sys.argv[-1])
    if bad:
        sys.exit("\n".join("[!!]  " + b for b in bad))
    print("[ok]   every BookedOS app and overlay carries the release key, no app a development key")
