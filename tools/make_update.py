#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Make the update that takes every Palma with an updater to a new release: the files that changed, nothing else. Host only,
nothing is published.

  python3 -I tools/make_update.py NEW [OLD ...] [--to CHANNEL_DIR]      e.g. 1.0.7 1.0.6
  python3 -I tools/make_update.py --check NEW [OLD ...]                 compare and say what would go in

NEW and OLD are releases in downloads/release (palma1-bookedos-X/system.img). OLD: every release since the one in UPDATE_BASE
of palma_device_layer.py, that one included (the default): they all carry its name as their base, so one update must fit them
all. A file goes in when it differs from any of them; a file any of them has and NEW does not is deleted.

An app that differs in its signature only is left out: signing gives other bytes each time, the key is the same, and nothing in
the app changed. What an update cannot carry stops it: a changed link, a file outside /system, a folder whose rights changed, a
file with a second name or a special permission, and every file in COMPUTER_ONLY. The Palma has no room for a second system, so
such a release needs the computer. At the end the finished update, as it will be sent, is applied to each OLD and must give NEW.

The update itself is written by the shared release tool (build_patch), which applies the device's own rules, into
CHANNEL_DIR/releases/BUILD/ (default: downloads/updates). Releasing it is that tool's work: approve, record-test, finalize, publish.
"""
import glob, hashlib, importlib.util, json, os, re, shutil, subprocess, sys, tempfile, zipfile
from concurrent.futures import ThreadPoolExecutor
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEBUGFS = "/opt/homebrew/opt/e2fsprogs/sbin/debugfs"
VERSION = "/system/etc/bookedos/version.json"
PLAIN = ("0755", 0, 0, "u:object_r:system_file:s0")        # what the updater gives a folder it makes

# Never by an update (the shared source's small_update.py has the same list, 2027-01-01): what starts before the boot guard can
# undo anything, or what running programs share, so that old and new parts would meet before the restart.
COMPUTER_ONLY = [(re.compile(p), why) for p, why in (
    (r"/system/bin/(init|linker|linker64|bootstrap/.*|linkerconfig|apexd|vold|servicemanager|hwservicemanager)$", "starts before the boot guard can undo an update"),
    (r"/system/((system_ext|product)/)?etc/(selinux|init)/", "is read before the boot guard runs"),
    (r"/system/((system_ext|product)/)?lib(64)?/", "is shared by running programs"),
    (r"/system/(system_ext/)?apex/", "belongs to a whole system"),
    (r"/system/((system_ext|product)/)?framework/", "is shared by every running app"),
    (r".*(bootguard|earlyguard).*", "is the boot guard itself"),
)]


def load(name, path):
    s = importlib.util.spec_from_file_location(name, path); m = importlib.util.module_from_spec(s); sys.path.insert(0, os.path.dirname(path)); s.loader.exec_module(m)
    return m


signing, layer = load("signing", f"{ROOT}/tools/sign_apps.py"), load("layer", f"{ROOT}/tools/palma_device_layer.py")
tool = load("bookedos_release", f"{ROOT}/downloads/base-src-5e4e01d/tools/release/bookedos_release.py")


def image(version):
    p = f"{ROOT}/downloads/release/palma1-bookedos-{version}/system.img"
    if not os.path.exists(p):
        sys.exit(f"no image of {version}: {p}")
    return p


def dfs(img, cmds):
    return subprocess.run([DEBUGFS, "-f", "-", img], input="\n".join(cmds) + "\n", capture_output=True, text=True, errors="replace").stdout


def tree(img, to):
    """{path: ("f", sha) | ("l", target) | ("d", "")} of the whole image, its files laid out in [to]."""
    subprocess.run([DEBUGFS, "-R", f"rdump / {to}", img], capture_output=True)
    out, todo = {}, []
    for d, ds, fs in os.walk(to):
        for n in ds + fs:
            p = os.path.join(d, n); q = p[len(to):]
            if os.path.islink(p): out[q] = ("l", os.readlink(p))
            elif os.path.isdir(p): out[q] = ("d", "")
            else: todo.append((q, p))
    def sha(x):
        with open(x[1], "rb") as f: return x[0], ("f", hashlib.file_digest(f, "sha256").hexdigest())
    with ThreadPoolExecutor(8) as pool: out.update(pool.map(sha, todo))
    if len(todo) < 3000: sys.exit(f"only {len(todo)} files came out of {img}")
    return out


def rights(img, paths):
    """{path: (mode, uid, gid, label, names it has, other attributes)}, asked for in one go."""
    paths = list(paths); text = dfs(img, [c for p in paths for c in (f"stat {p}", f"ea_list {p}", f"ea_get {p} security.selinux")])
    out = {}
    for p, part in zip(paths, re.split(r"^debugfs: +stat ", text, flags=re.M)[1:]):
        st, _, ea = part.partition("\ndebugfs: ea_list ")
        m = re.search(r"Mode:\s+(\d+)", st); u = re.search(r"User:\s+(\d+)\s+Group:\s+(\d+)", st); n = re.search(r"Links:\s+(\d+)", st)
        at = dict(re.findall(r"^  ([a-z_]+\.[\w.]+) \(\d+\)(?: = (.*))?$", ea, flags=re.M)); l = re.search(r'^security\.selinux \(\d+\) = "([^"\\]+)', ea, flags=re.M); at.pop("security.selinux", "")      # ea_list leaves long values out
        if not part.startswith(p + "\n") or not (m and u and n and l) or not all(at.values()): sys.exit(f"cannot read the rights of {p} in {img}")
        out[p] = ("0" + m[1][-3:] if int(m[1], 8) < 0o1000 else m[1], int(u[1]), int(u[2]), l[1], int(n[1]), tuple(sorted(at.items())))
    if len(out) != len(paths): sys.exit(f"only {len(out)} of {len(paths)} rights came out of {img}")
    return out


def package(apk):
    a = sorted(glob.glob(os.path.expanduser("~/Library/Android/sdk/build-tools/*/aapt2")))[-1]
    return subprocess.run([a, "dump", "packagename", apk], capture_output=True, text=True).stdout.strip()


def compare(new, olds, tmp):
    """What goes in (path -> rights), what is deleted, and the folder with NEW's files."""
    dirs = {v: f"{tmp}/{i}" for i, v in enumerate([new, *olds])}
    for d in dirs.values(): os.mkdir(d)
    with ThreadPoolExecutor(3) as pool: trees = dict(zip(dirs, pool.map(lambda v: tree(image(v), dirs[v]), dirs)))
    N = trees[new]; put, gone, bad, same_app = set(), set(), [], set()
    for v in olds:
        O = trees[v]
        for p in sorted(set(N) | set(O)):
            a, b = O.get(p), N.get(p)
            if a == b or p == "/lost+found": continue
            if p.endswith(".apk") and a and b and a[0] == b[0] == "f" and signing.OURS.search(p) and signing.inside(dirs[v] + p) == signing.inside(dirs[new] + p):
                same_app.add(p); continue
            if not p.startswith("/system/"): bad.append(f"{p} is outside /system")
            elif "l" in {(a or " ")[0], (b or " ")[0]}: bad.append(f"{p} is a link that changed")
            elif a and b and a[0] != b[0]: bad.append(f"{p} was a file and is a folder, or the other way round")
            elif (b or a)[0] == "d": continue                     # made with its first file; an empty one left behind does no harm
            elif b: put.add(p)
            else: gone.add(p)
    # rights: of every file that stays, in each old image against the new one
    files = [p for p, x in N.items() if x[0] == "f"]; folders = [p for p, x in N.items() if x[0] == "d" and p != "/lost+found"]
    R = rights(image(new), files); D = rights(image(new), folders)
    for v in olds:
        same = [p for p in folders if trees[v].get(p, " ")[0] == "d"]; d = rights(image(v), same)
        bad += [f"the folder {p} has other rights" for p in same if (d[p][:4], d[p][5]) != (D[p][:4], D[p][5])]      # its names count its subfolders
        both = [p for p in files if trees[v].get(p, " ")[0] == "f"]; r = rights(image(v), both)
        for p in both:
            if r[p] != R[p]:
                if p.startswith("/system/"): put.add(p)
                else: bad.append(f"{p} has other rights, outside /system")
    made = {d for p in put for v in olds for d in parents(p) if d not in trees[v]}
    if made:
        for d in sorted(made):
            x = D[d]
            if x[:4] != PLAIN or x[5]: bad.append(f"the new folder {d} has rights of its own: {x}")
    for p in sorted(put):
        if not re.fullmatch("0[0-7]{3}", R[p][0]): bad.append(f"{p} has special rights {R[p][0]}")
        if R[p][4] != 1: bad.append(f"{p} has a second name")
        if R[p][5]: bad.append(f"{p} has a permission an update would drop: {', '.join(n for n, _ in R[p][5])}")
    gone = sorted(gone - set(N))
    for p in sorted(put) + gone:
        why = next((w for x, w in COMPUTER_ONLY if x.match(p)), None)
        if why: bad.append(f"{p} {why}")
    if bad: sys.exit("[!!]  an update cannot carry this, the release needs the computer:\n" + "\n".join("      " + b for b in bad[:40]))
    rest = {"trees": trees, "rights": R, "same_app": same_app}
    return {p: R[p][:4] for p in put}, gone, dirs[new], sorted(same_app - put), rest


def prove(path, new, olds, rest, ident):
    """The finished update, read back from its own file: each OLD with it applied is NEW, file by file (content, mode, owner, label)."""
    N, R = rest["trees"][new], rest["rights"]; bad = []
    with zipfile.ZipFile(path) as z:
        doc = json.loads(z.read("bundle.json")); gone, put = set(), {}
        if (doc["base"], doc["build"]) != (ident["base"], ident["build"]): sys.exit(f"[!!]  the update says {doc['base']}, build {doc['build']}")
        for i, e in enumerate(doc["files"]):
            p = e["path"]
            if e["op"] == "delete": gone.add(p); continue
            data = z.read(f"files/{i}"); put[p] = ("f", hashlib.sha256(data).hexdigest())
            if (e["mode"], e["uid"], e["gid"], e["label"]) != R[p][:4]: bad.append(f"{p}: rights")
            if put[p][1] != e["sha256"] or len(data) != e["size"]: bad.append(f"{p}: not the bytes it names")
            if p == VERSION:
                if json.loads(data) != ident: bad.append(f"{p}: {json.loads(data)}")
                put[p] = N[p]                                     # the same words, laid out by the tool
    for v in olds:
        after = {p: x for p, x in rest["trees"][v].items() if x[0] != "d" and p not in gone}; after.update(put)
        want = {p: x for p, x in N.items() if x[0] != "d"}
        bad += [f"{p}: {v} with the update has other content" for p in sorted(set(after) | set(want)) if after.get(p) != want.get(p) and p not in rest["same_app"] - set(put)]
    if bad: sys.exit("[!!]  the finished update does not give " + new + ":\n" + "\n".join("      " + b for b in bad[:40]))
    print(f"[ok]   read back from the finished file: {', '.join(olds)} with it is {new}, {len(want)} files and links alike")


def parents(p):
    out = []
    while (p := p.rsplit("/", 1)[0]) != "/system": out.append(p)
    return out


def main(a):
    check = "--check" in a; a = [x for x in a if x != "--check"]; to = f"{ROOT}/downloads/updates"
    if "--to" in a: i = a.index("--to"); to = os.path.abspath(a[i + 1]); del a[i:i + 2]
    if not a: sys.exit(__doc__)
    new, olds = a[0], a[1:] or [layer.UPDATE_BASE[1]]
    v = {x: json.loads(dfs(image(x), [f"cat {VERSION}"]).split("\n", 1)[1].rsplit("}", 1)[0] + "}") for x in [new, *olds]}
    for x in olds:
        if v[x]["base"] != v[new]["base"] or v[x]["base"] != layer.UPDATE_BASE[0]: sys.exit(f"[!!]  {x} is built on {v[x]['base']}, {new} on {v[new]['base']}, and updates start from {layer.UPDATE_BASE[0]}")
        if v[x]["build"] >= v[new]["build"]: sys.exit(f"[!!]  {new} (build {v[new]['build']}) is not newer than {x} (build {v[x]['build']})")
    with tempfile.TemporaryDirectory(prefix="update-", dir=f"{ROOT}/downloads") as tmp:
        put, gone, src, apps, rest = compare(new, olds, tmp)
        put.pop(VERSION, None)
        size = sum(os.path.getsize(src + p) for p in put)
        print(f"[ok]   {len(put)} files, {size / 1048576:,.1f} MB, {len(gone)} deleted; {len(apps)} apps differ in their signature only and stay")
        for p in sorted(put, key=lambda p: -os.path.getsize(src + p))[:25]: print(f"       {os.path.getsize(src + p) / 1048576:8.1f} MB  {p}")
        for p in gone: print("       deleted     ", p)
        if check: return
        for p in put:
            os.makedirs(os.path.dirname(f"{tmp}/up{p}"), exist_ok=True); shutil.copyfile(src + p, f"{tmp}/up{p}")
        old = {**v[olds[0]], "build": max(v[x]["build"] for x in olds)}      # the tool wants the installed identity: NEW's build must be above all of them
        os.makedirs(os.path.dirname(f"{tmp}/up{VERSION}"), exist_ok=True); json.dump(old, open(f"{tmp}/up{VERSION}", "w"))
        code = sorted({package(src + p) for p in put if p.endswith(".apk") and "/overlay/" not in p} - {""})
        json.dump({"files": {p: dict(zip(("mode", "uid", "gid", "label"), x)) for p, x in put.items()}, "delete": gone, "compile": code}, open(f"{tmp}/spec.json", "w"))
        rec = tool.build_patch(to, v[new]["build"], new, f"{tmp}/up", f"{tmp}/spec.json", base=layer.UPDATE_BASE[0])
        prove(f"{to}/releases/{rec['build']}/{rec['payload_file']}", new, olds, rest, v[new])
    print(f"[ok]   {to}/releases/{rec['build']}/{rec['payload_file']}: {rec['bundle']['size'] / 1048576:,.1f} MB, sha256 {rec['bundle']['sha256']}; compiled after the start: {', '.join(code) or 'nothing'}")


if __name__ == "__main__":
    main(sys.argv[1:])
