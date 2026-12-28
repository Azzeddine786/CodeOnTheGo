#!/usr/bin/env python3
"""Installs a Warsha APK on the connected emulator and drives its screens like a user would.

Needs a rootable image: apart from the launcher entry, no Warsha screen is exported.
Usage: warsha-smoke.py <app.apk> <unsigned sample.apk>
"""

import re
import subprocess
import sys
import threading
import time
from http.server import ThreadingHTTPServer

from warsha_emulator import *

def agents(ui):
    """Provider set-up, a run with the screen off, a killed process, the review and the real edit."""
    server = ThreadingHTTPServer(("127.0.0.1", 8080), Model)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    adb("reverse", "tcp:8080", "tcp:8080")
    project, source = "/sdcard/CodeOnTheGoProjects/Smoke", "app/src/main/java/Hello.kt"
    sh(f"mkdir -p {project}/app/src/main/java")
    sh(f"""echo 'include(":app")' > {project}/settings.gradle.kts; echo 'fun greet() = "Hello"' > {project}/{source}""")
    text = lambda: sh(f"cat {project}/{source}")

    sh(f"am start -W -n {ui}.AiSettingsActivity"); time.sleep(3)
    tap(scroll_to("Anthropic"))
    tap(scroll_to("compatible"))
    time.sleep(1)
    tap([n for n in nodes() if n.get("class") == "android.widget.EditText"][1])
    sh(f"input text {Model.SECRET}")
    tap(scroll_to("Save and test connection"))
    time.sleep(4)
    tap(scroll_to("Not chosen"))
    choice = scroll_to("scripted-model", tries=2)
    report("provider", choice is not None, "models listed by the server appear in the app")
    if choice is None:
        return
    tap(choice)
    leaks = sh(f"grep -rl {Model.SECRET} /data/data/{PKG}")
    report("key-is-encrypted", not leaks, leaks or "the key is in no file of the app as plain text")

    sh(f"am start -W -n {ui}.AgentsActivity --es project {project}"); time.sleep(4)
    tap([n for n in nodes() if n.get("class") == "android.widget.EditText"][0])
    sh("input text 'Change%sthe%sgreeting'")
    tap(scroll_to("Send project files to"))
    picture("agents-new")
    tap(scroll_to("Start"))
    sh("input keyevent KEYCODE_SLEEP")
    report("runs-with-screen-off", Model.stalled.wait(60), f"requests: {[(r, d) for _, r, d, _ in Model.calls]}")
    print("notification", "warsha.progress" in sh("dumpsys notification --noredact"))
    report("key-reaches-provider", bool(Model.calls) and all(c[3] for c in Model.calls), "")

    def kill(name, then, seconds):
        old, before = alive(), len(Model.calls)
        killed = time.time()
        sh(f"kill -9 {old}")
        then()
        resumed = wait(lambda: len(Model.calls) > before, seconds)
        detail = f"pid {old} -> {alive()}"
        if resumed:
            t, role, done, _ = Model.calls[before]
            detail += f", continued after {t - killed:.0f}s as {role} at step {done}"
        report(name, resumed and Model.calls[before][2] == 2, detail)
        if not resumed:
            print("\n".join(l for l in sh("logcat -d").splitlines() if PKG in l)[-5000:])
        return resumed

    # Nothing but WorkManager brings it back when no screen is open.
    sh("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; input keyevent KEYCODE_HOME"); time.sleep(2)
    for task in re.findall(r"taskId=(\d+): " + re.escape(PKG), sh("am stack list")):
        sh(f"am stack remove {task}")
    kill("resumes-after-kill-by-itself", lambda: None, 480)
    kill("resumes-when-opened", lambda: (time.sleep(5), sh(f"am start -n {ui}.HubActivity")), 60)
    report("nothing-changed-before-approval", "Hello" in text(), text())
    sh(f"am start -W -n {ui}.AgentsActivity --es project {project}"); time.sleep(5)
    picture("agents-waiting")
    review = scroll_to("Review changes")
    report("asks-for-review", review is not None, "")
    if review is None:
        return
    tap(review); time.sleep(3)
    picture("review")
    tap(scroll_to("Approve selected"))
    report("edit-applied-after-approval", wait(lambda: "Marhaba" in text(), 20), text())
    time.sleep(4)
    seen = texts()
    report("waits-for-the-editor-to-build", any("Waiting for the project to open" in t for t in seen), " | ".join(seen)[:700])
    picture("agents-after")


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
    # It reads the file in the background while the process starts, so open the app twice.
    ui = f"{PKG}/dev.warsha.ui"
    sh(f"am start -W -n {ui}.HubActivity"); time.sleep(6)
    # What the icon starts, without the screen that is already open.
    print(sh(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --activity-clear-task -n {PKG}/.activities.SplashActivity"))
    time.sleep(12)
    first = texts()
    crash = crashes()
    report("launch", bool(alive()) and not crash and "Warsha AI" in first and "Warsha center" not in first, " | ".join(first)[:600])
    print(crash[:8000])
    picture("launch")
    following = find(lambda n: (n.get("resource-id") or "").endswith("/next"), tries=2)
    if following is not None:
        tap(following); time.sleep(3)
        report("setup-page", bool(alive()) and not crashes(), " | ".join(texts())[:900])
        picture("setup-page")

    ui = f"{PKG}/dev.warsha.ui"
    screen("hub", f"{ui}.HubActivity", "--activity-clear-task", expect="Warsha center")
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

    try:
        agents(ui)
    except Exception as e:  # a missing view must not hide the results so far
        report("agents-scenario", False, repr(e) + " | " + " | ".join(texts())[:600])
    report("no-crash", not crashes(), crashes()[:5000])

    print("@@ERRORS")
    print("\n".join(l for l in sh("logcat -d *:E").splitlines() if "warsha" in l.lower() or PKG in l)[:6000])
    if failures:
        raise SystemExit("failed: " + ", ".join(failures))


main()
