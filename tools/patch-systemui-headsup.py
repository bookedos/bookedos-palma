#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""LineageOS SystemUI (Android 17): the status bar goes away again after a pop-up notification (2026-12-31: over the
Reader's page the bar came up now and then and stayed).

While a pop-up shows, StatusBarHeadsUpChangeListener forces the status bar on, over full-screen apps too. When the pop-up has
gone and the shade is shut, its own code never takes that back: it waits for ShadeControllerImpl.makeExpandedInvisible, which
does it only if the shade counted as open. If it did not, the bar stays forced over every full-screen app until the shade is
next opened and closed.

StatusBarHeadsUpChangeListener's "the pop-up's animation is over" step (ExternalSyntheticLambda0.run) already clears the
shade window's own flag when no other pop-up is up. It now clears the status bar's as well, in the same place.

    python3 -I tools/patch-systemui-headsup.py <SystemUI.apk> [--check]

In place, as the shared tools/patch-systemui-immersive.py: apktool d -r, the call added in its smali, apktool b, then
apk-splice-dex.py puts that one rebuilt dex into the APK, every other entry and the signing block byte for byte.
Exit 0 = patched or already patched, 1 = --check and not patched, 2 = unexpected shape (nothing written).
"""
import glob, os, shutil, subprocess, sys, tempfile, zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SPLICE = f"{ROOT}/downloads/base-src-5e4e01d/tools/apk-splice-dex.py"
HU = "Lcom/android/systemui/statusbar/notification/headsup/StatusBarHeadsUpChangeListener;"
NAME = "com/android/systemui/statusbar/notification/headsup/StatusBarHeadsUpChangeListener$$ExternalSyntheticLambda0.smali"
SHADE, STORE = "Lcom/android/systemui/shade/domain/interactor/ShadeDisplaysInteractorImpl;", "Lcom/android/systemui/statusbar/data/repository/StatusBarPerDisplayStoreImpl;"
WIN = "Lcom/android/systemui/statusbar/window/StatusBarWindowControllerImpl;"
FLOW = "Lkotlinx/coroutines/flow/StateFlowImpl;"
MARK = "HeadsUpChangeListener#popUpGone"
ANCHOR = f"    invoke-virtual {{p0, v2}}, {HU}->setHeadsAnimatingAway(Z)V\n"
CALL = f"""
    # BookedOS: no pop-up is up any more, so the status bar is not forced on either (tools/patch-systemui-headsup.py)
    iget-object v1, p0, {HU}->mShadeDisplaysInteractor:{SHADE}

    iget-object v1, v1, {SHADE}->displayId:{FLOW}

    invoke-virtual {{v1}}, {FLOW}->getValue()Ljava/lang/Object;

    move-result-object v1

    check-cast v1, Ljava/lang/Integer;

    invoke-virtual {{v1}}, Ljava/lang/Integer;->intValue()I

    move-result v1

    iget-object v0, p0, {HU}->mStatusBarWindowControllerStore:Lcom/android/systemui/statusbar/window/StatusBarWindowControllerStore;

    check-cast v0, {STORE}

    invoke-virtual {{v0, v1}}, {STORE}->forDisplay(I)Ljava/lang/Object;

    move-result-object v0

    check-cast v0, {WIN}

    if-eqz v0, :cond_0

    const-string v1, "{MARK}"

    invoke-virtual {{v0, v1, v2}}, {WIN}->setForceStatusBarVisible(Ljava/lang/String;Z)V
"""


def patched(apk):
    with zipfile.ZipFile(apk) as z:
        return any(MARK.encode() in z.read(n) for n in z.namelist() if n.startswith("classes") and n.endswith(".dex"))


def no(why):
    print(f"!! {why}: unexpected shape, nothing written"); return 2


def main():
    apk = sys.argv[1]
    if patched(apk):
        print("pop-up's status bar: already patched"); return 0
    if "--check" in sys.argv:
        print("pop-up's status bar: not patched"); return 1
    with tempfile.TemporaryDirectory() as tmp:
        d = f"{tmp}/src"; subprocess.run(["apktool", "d", "-r", "-f", "-o", d, apk], check=True, capture_output=True)
        at = glob.glob(f"{d}/smali*/{glob.escape(NAME)}")
        if len(at) != 1: return no("the pop-up's end step")
        t = open(at[0]).read()
        if t.count(ANCHOR) != 1 or t.count(":cond_0\n") != 2 or "    .locals 3\n" not in t or t.index("const/4 v2, 0x0") > t.index(ANCHOR): return no("the pop-up's end step")
        smali = "".join(open(p).read() for p in glob.glob(f"{d}/smali*/{glob.escape(NAME.split('$$')[0])}.smali") + glob.glob(f"{d}/smali*/{WIN[1:-1]}.smali"))
        for need in (f"mStatusBarWindowControllerStore:Lcom/android/systemui/statusbar/window/StatusBarWindowControllerStore;", f"{STORE}->forDisplay(I)Ljava/lang/Object;", "public final setForceStatusBarVisible(Ljava/lang/String;Z)V"):
            if need not in smali: return no(need)
        open(at[0], "w").write(t.replace(ANCHOR, ANCHOR + CALL))
        sub = os.path.relpath(at[0], d).split("/")[0]; dex = "classes" + sub[len("smali"):].lstrip("_").replace("classes", "") + ".dex"
        subprocess.run(["apktool", "b", "-o", f"{tmp}/built.apk", d], check=True, capture_output=True)
        with zipfile.ZipFile(f"{tmp}/built.apk") as z: open(f"{tmp}/{dex}", "wb").write(z.read(dex))
        subprocess.run([sys.executable, "-I", SPLICE, apk, f"{tmp}/out.apk", f"{dex}={tmp}/{dex}"], check=True, stdout=subprocess.DEVNULL)
        if not patched(f"{tmp}/out.apk"): return no("the rebuilt file")
        shutil.copyfile(f"{tmp}/out.apk", apk)
    print(f"pop-up's status bar: {dex} -> released when no pop-up is up any more"); return 0


if __name__ == "__main__": sys.exit(main())
