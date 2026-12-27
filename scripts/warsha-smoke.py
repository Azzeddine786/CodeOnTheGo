#!/usr/bin/env python3
"""Installs a Warsha APK on the connected emulator and drives its screens like a user would.

Needs a rootable image: apart from the launcher entry, no Warsha screen is exported.
Usage: warsha-smoke.py <app.apk> <unsigned sample.apk>
"""

import base64
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "org.appdevforall.codeonthego"
failures = []


def adb(*args, check=True, binary=False):
    r = subprocess.run(["adb", *args], capture_output=True)
    if check and r.returncode:
        raise SystemExit(f"adb {' '.join(args)}: {r.stderr.decode()}{r.stdout.decode()}")
    return r.stdout if binary else r.stdout.decode("utf-8", "replace").strip()


def sh(command, check=False):
    return adb("shell", command, check=check)


def nodes():
    for _ in range(5):
        sh("uiautomator dump /data/local/tmp/ui.xml")
        text = sh("cat /data/local/tmp/ui.xml")
        if text.startswith("<?xml"):
            return list(ET.fromstring(text).iter("node"))
        time.sleep(2)
    return []


def texts():
    return [n.get("text") for n in nodes() if n.get("text")]


def tap(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    time.sleep(1)


def find(pred, tries=8):
    for _ in range(tries):
        for n in nodes():
            if pred(n):
                return n
        time.sleep(1.5)
    return None


def alive():
    return sh(f"pidof {PKG}")


def crashes():
    return sh("logcat -b crash -d")


def picture(name):
    png = adb("exec-out", "screencap", "-p", binary=True)
    Path(f"{name}.png").write_bytes(png)
    # Screens that show secrets refuse to be captured; some Android versions then return nothing.
    if subprocess.run(["convert", f"{name}.png", "-resize", "300x", "-quality", "55", f"{name}.jpg"], capture_output=True).returncode:
        return print(f"no picture of {name}")
    # The log is the one output of a run that anybody can read without a login.
    print(f"@@IMAGE {name} {base64.b64encode(Path(name + '.jpg').read_bytes()).decode()}")


def report(name, ok, detail=""):
    print(f"@@{'PASS' if ok else 'FAIL'} {name}: {detail}")
    if not ok:
        failures.append(name)


def screen(name, component, *extras, expect=None):
    before = crashes()
    out = sh(f"am start -W -n {component} {' '.join(extras)}")
    time.sleep(4)
    seen = texts()
    new = crashes()[len(before):]
    ok = bool(alive()) and not new and "Error" not in out and (expect is None or any(expect.lower() in t.lower() for t in seen))
    report(name, ok, " | ".join(seen)[:900] or out)
    if new:
        print(new[:6000])
    picture(name)
    return seen


def main():
    app, sample = sys.argv[1:3]
    print("abis", sh("getprop ro.product.cpu.abilist"), "android", sh("getprop ro.build.version.release"))
    adb("root"); time.sleep(3); adb("wait-for-device")
    sh("settings put secure show_ime_with_hard_keyboard 0")
    sh("logcat -c; logcat -b crash -c")
    print(adb("install", "-g", app))
    sh(f"appops set --uid {PKG} MANAGE_EXTERNAL_STORAGE allow")

    # The IDE closes itself on emulators unless this file exists (FeatureFlags.EMULATOR_FILE_NAME).
    sh("mkdir -p /sdcard/Download; touch /sdcard/Download/S153.txt")
    sh(f"am force-stop {PKG}")
    sh(f"monkey -p {PKG} -c android.intent.category.LAUNCHER 1")
    time.sleep(20)
    crash = crashes()
    first = texts()
    report("launch", bool(alive()) and not crash and any("Warsha" in t for t in first), " | ".join(first)[:600])
    print(crash[:8000])
    picture("launch")
    following = find(lambda n: (n.get("resource-id") or "").endswith("/next"), tries=2)
    if following is not None:
        tap(following); time.sleep(3)
        report("setup-page", bool(alive()) and not crashes(), " | ".join(texts())[:900])
        picture("setup-page")

    ui = f"{PKG}/dev.warsha.ui"
    screen("hub", f"{ui}.HubActivity", expect="Warsha center")
    screen("ai-settings", f"{ui}.AiSettingsActivity")
    screen("sdk", f"{ui}.SdkActivity")
    screen("signing", f"{ui}.SigningActivity", expect="Create key")

    # Create a real key, then open it with the JDK's own tool.
    create = find(lambda n: n.get("text") == "Create key")
    tap(create)
    values = ["smoke", "smoke", "Smoke Test", "MA", "Smoke-pass-1", "Smoke-pass-1"]
    for i, value in enumerate(values):
        if i in (0, 1):
            continue  # defaults: upload / upload
        fields = [n for n in nodes() if n.get("class") == "android.widget.EditText"]
        if len(fields) <= i:
            sh("input swipe 500 1400 500 700 300"); time.sleep(1)
            fields = [n for n in nodes() if n.get("class") == "android.widget.EditText"]
            i -= len(values) - len(fields)
        tap(fields[i])
        sh(f"input text '{value.replace(' ', '%s')}'")
        time.sleep(0.7)
    print("form", [(n.get("text"), n.get("password")) for n in nodes() if n.get("class") == "android.widget.EditText"])
    ok = find(lambda n: n.get("resource-id") == "android:id/button1")
    if ok is not None:
        tap(ok)
    shown = find(lambda n: "SHA-256" in (n.get("text") or ""), tries=15)
    report("create-key", shown is not None, (shown.get("text") if shown is not None else " | ".join(texts()))[:500].replace("\n", " "))
    path = sh(f"find /data/data/{PKG} -name 'upload.p12'")
    print("key file", path)
    if path:
        adb("pull", path.splitlines()[0], "upload.p12")
        r = subprocess.run(["keytool", "-list", "-v", "-keystore", "upload.p12", "-storepass", "Smoke-pass-1"], capture_output=True, text=True)
        report("keytool-opens-key", r.returncode == 0 and "Smoke Test" in r.stdout, r.stdout[:700].replace("\n", " "))

    adb("push", sample, "/sdcard/Download/sample.apk")
    screen("release", f"{ui}.ReleaseActivity", "--es file /sdcard/Download/sample.apk")

    before = crashes()
    sh(f"am start-foreground-service -n {ui}.AgentService -a resume")
    time.sleep(5)
    report("background-service", bool(alive()) and crashes() == before, "started and stopped by itself: " + str("AgentService" not in sh(f"dumpsys activity services {PKG}")))
    print(crashes()[len(before):][:5000])

    print("@@ERRORS")
    print("\n".join(l for l in sh("logcat -d *:E").splitlines() if "warsha" in l.lower() or PKG in l)[:6000])
    if failures:
        raise SystemExit("failed: " + ", ".join(failures))


main()
