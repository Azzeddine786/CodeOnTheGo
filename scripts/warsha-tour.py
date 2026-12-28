#!/usr/bin/env python3
"""Sets the IDE up on an emulator with its real tools, creates and builds a project, and takes screenshots.

Usage: warsha-tour.py <app.apk> <assets-arm64-v8a.zip>
"""

import re
import sys
import threading
import time
import traceback
from http.server import ThreadingHTTPServer

from warsha_emulator import *

UI = f"{PKG}/dev.warsha.ui"


def shot(name):
    picture(name, 540, 82)


def say(label, tree=False):
    print(f"@@{label} [{resumed()}] " + " | ".join(texts())[:1500], flush=True)
    if tree:
        for n in nodes():
            if n.get("clickable") == "true" or n.get("text"):
                print("   ", n.get("class", "").split(".")[-1], (n.get("resource-id") or "").split("/")[-1], repr(n.get("text")), repr(n.get("content-desc")), n.get("bounds"), "on" if n.get("enabled") == "true" else "off")


def resumed():
    return (re.findall(r"ResumedActivity: .*?/(\S+?) ", sh("dumpsys activity activities")) or ["?"])[0]


def tap_text(text, tries=6):
    """Prefers the view with exactly this text: "Keep offline" is a button and part of a sentence."""
    n = None
    for _ in range(tries):
        seen = [n for n in nodes() if text.lower() in (n.get("text") or n.get("content-desc") or "").lower()]
        n = next((n for n in seen if (n.get("text") or n.get("content-desc")).lower() == text.lower()), seen[0] if seen else None)
        if n is not None:
            break
        time.sleep(1.5)
    if n is None:
        print(f"no '{text}' on screen", flush=True)
        return False
    tap(n)
    return True


def step(f):
    print(f"@@STEP {f.__name__} {time.strftime('%H:%M:%S')}", flush=True)
    try:
        f()
    except Exception:
        traceback.print_exc()
        say("STUCK", tree=True)
        shot("stuck-" + f.__name__)


def install():
    app, tools = sys.argv[1:3]
    adb("root"); time.sleep(3); adb("wait-for-device")
    sh("settings put secure show_ime_with_hard_keyboard 0; settings put system screen_off_timeout 86400000")
    print(sh("getprop ro.product.cpu.abilist; ls /proc/sys/fs/binfmt_misc; free -m; df -h /data"))
    print(adb("install", "-g", app))
    for op in ("REQUEST_INSTALL_PACKAGES", "SYSTEM_ALERT_WINDOW", "MANAGE_EXTERNAL_STORAGE"):
        sh(f"appops set {PKG} {op} allow")
    sh("mkdir -p /sdcard/Download; touch /sdcard/Download/S153.txt")
    adb("push", tools, "/sdcard/Download/assets-arm64-v8a.zip")
    # A tidy status bar: full signal and battery, no notification icons, a fixed clock.
    sh("settings put global sysui_demo_allowed 1")
    demo = "am broadcast -a com.android.systemui.demo -e command"
    for c in ("enter", "clock -e hhmm 1000", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e mobile hide", "notifications -e visible false"):
        sh(f"{demo} {c}")


def diagnose():
    """Can this image run the IDE's arm64 programs at all, as the app's own user?"""
    print("@@DIAGNOSE")
    owner = sh(f"stat -c %U /data/data/{PKG}")
    context = sh(f"ls -Zd /data/data/{PKG}").split()[0]
    print(owner, context, sh("cat /proc/sys/fs/binfmt_misc/arm64_dyn; getprop | grep -i 'native.bridge'; getenforce"))
    base = f"/data/data/{PKG}/files/diag"
    print(sh(f"mkdir -p {base} && cd {base} && unzip -oq /sdcard/Download/assets-arm64-v8a.zip bootstrap.zip && unzip -oq bootstrap.zip && ls && chmod -R 755 {base} && chown -R {owner}:{owner} {base} && chcon -R {context} {base}"))
    run = f"LD_LIBRARY_PATH={base}/lib {base}/bin/bash --version"
    print("as root:", sh(run + " 2>&1 | head -3"))
    print("as the app:", sh(f"su {owner} sh -c '{run}' 2>&1 | head -3"))
    print("\n".join(sh("dmesg | grep -iE 'avc|binfmt' | tail -8; logcat -d | grep -E 'avc: ' | tail -8").splitlines()))


def setup():
    sh(f"am start -W -n {UI}.HubActivity"); time.sleep(6)
    sh(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --activity-clear-task -n {PKG}/.activities.SplashActivity"); time.sleep(10)
    shot("start")
    tap(find(lambda n: (n.get("resource-id") or "").endswith("/next"))); time.sleep(3)
    tap_text("Keep offline"); time.sleep(2)
    shot("permissions")
    say("PERMISSIONS", tree=True)
    tap_text("Finish installation")
    for i in range(60):
        time.sleep(20)
        now = resumed()
        if i % 3 == 0:
            say(f"SETUP {i * 20}s")
        if i == 2:
            shot("installing")
        if "MainActivity" in now or any("Unable to install" in t for t in texts()):
            break
        if i == 1 and "Finish installation" in texts() and find(lambda n: n.get("text") == "Finish installation" and n.get("enabled") == "true", tries=1) is not None:
            say("SETUP DID NOT START", tree=True)
            tap_text("Finish installation")
    if "MainActivity" not in resumed():
        print("\n".join(l for l in sh("logcat -d").splitlines() if re.search(r"second.stage|ndk_transl|avc:.*(codeonthego|untrusted)|AssetsInst|TerminalInst|AppShell|binfmt|AssetsInstallation|Caused by", l))[-14000:])
        diagnose()
        shot("setup-failed")
        raise SystemExit("setup did not finish")
    say("HOME", tree=True)
    time.sleep(3)
    shot("home")


def project():
    tap_text("Create")
    time.sleep(4)
    say("TEMPLATES", tree=True)
    shot("templates")
    for name in ("Empty Activity", "Basic Activity", "Compose", "Empty"):
        if tap_text(name, tries=1):
            break
    time.sleep(3)
    say("DETAILS", tree=True)
    shot("new-project")
    for _ in range(6):
        sh("input swipe 540 1600 540 500 250"); time.sleep(0.7)
    finish = find(lambda n: (n.get("resource-id") or "").endswith("/finish") and n.get("enabled") == "true")
    tap(finish)
    for i in range(12):
        time.sleep(5)
        if "Editor" in resumed():
            break
    say("EDITOR", tree=True)
    shot("editor-first")
    for i in range(75):
        time.sleep(20)
        seen = " | ".join(texts())
        if i % 3 == 0:
            print(f"@@SYNC {i * 20}s [{resumed()}] {seen[:700]}", flush=True)
            print(sh("ps -A -o NAME,ARGS,RSS | grep -i java | head -5; free -m | sed -n 2p"), flush=True)
        if i == 3:
            shot("sync")
        if "initialized" in seen.lower() or "failed" in seen.lower():
            break
    say("SYNCED", tree=True)
    shot("editor")


def main():
    for f in (install, setup, project):
        step(f)
    print(crashes()[:6000])
    print("\n".join(l for l in sh("logcat -d *:W").splitlines() if "warsha" in l.lower() or "Gradle" in l or "tooling" in l.lower())[-6000:])


main()
