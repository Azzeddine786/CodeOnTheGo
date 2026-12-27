#!/usr/bin/env python3
"""Installs a Warsha APK on the connected emulator and drives its screens like a user would.

Needs a rootable image: apart from the launcher entry, no Warsha screen is exported.
Usage: warsha-smoke.py <app.apk> <unsigned sample.apk>
"""

import base64
import json
import re
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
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


class Model(BaseHTTPRequestHandler):
    """A scripted OpenAI-compatible server. The app cannot tell it from a real one, but it proves nothing about a real model's answers."""

    SECRET = "smoke-secret-4711"
    calls = []
    stalled = threading.Event()
    stalls = 2

    def log_message(self, *_):
        pass

    def do_GET(self):
        self.answer("application/json", json.dumps({"data": [{"id": "scripted-model"}]}))

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        tools = {t["function"]["name"] for t in request.get("tools", [])}
        done = sum(bool(m.get("tool_calls")) for m in request["messages"])
        role = "planner" if "submit_plan" in tools else "developer"
        self.calls.append((time.time(), role, done, self.headers.get("Authorization") == f"Bearer {self.SECRET}"))
        if role == "planner":
            call = ("submit_plan", {"tasks": [{"id": "greet", "title": "Change the greeting", "role": "DEVELOPER", "instructions": "Edit app/src/main/java/Hello.kt", "depends_on": []}]})
        elif done == 0:
            call = ("read_file", {"path": "app/src/main/java/Hello.kt"})
        elif done == 1:
            call = ("edit_file", {"path": "app/src/main/java/Hello.kt", "old_text": "Hello", "new_text": "Marhaba"})
        else:
            if Model.stalls:
                Model.stalls -= 1
                self.stalled.set()
                time.sleep(90)  # the app is killed meanwhile
                return
            call = ("finish", {"summary": "The greeting is changed.", "success": True})
        delta = {"tool_calls": [{"index": 0, "id": f"c{len(self.calls)}", "function": {"name": call[0], "arguments": json.dumps(call[1])}}]}
        chunks = [{"choices": [{"delta": delta}]}, {"choices": [{"delta": {}, "finish_reason": "tool_calls"}], "usage": {"prompt_tokens": 100, "completion_tokens": 10}}]
        self.answer("text/event-stream", "".join(f"data: {json.dumps(c)}\n\n" for c in chunks) + "data: [DONE]\n\n")

    def answer(self, kind, body):
        data = body.encode()
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def scroll_to(text, tries=9):
    for _ in range(tries):
        n = find(lambda n: text.lower() in (n.get("text") or "").lower(), tries=1)
        if n is not None:
            return n
        sh("input swipe 540 1500 540 800 250")
        time.sleep(1)
    print(f"not on screen: {text}; seen: {' | '.join(texts())[:600]}")
    return None


def wait(condition, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return True
        time.sleep(1)
    return False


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
