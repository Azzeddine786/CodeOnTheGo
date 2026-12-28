"""Shared by the Warsha emulator scripts: adb, the view tree, screenshots and a scripted model server."""

import base64
import json
import re
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PKG = "org.appdevforall.codeonthego"
failures = []


def adb(*args, check=True, binary=False):
    try:
        r = subprocess.run(["adb", *args], capture_output=True, timeout=240)
    except subprocess.TimeoutExpired:
        raise SystemExit(f"adb hangs: {' '.join(args)[:200]}")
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


def picture(name, width=300, quality=55):
    png = adb("exec-out", "screencap", "-p", binary=True)
    Path(f"{name}.png").write_bytes(png)
    # Screens that show secrets refuse to be captured; some Android versions then return nothing.
    if subprocess.run(["convert", f"{name}.png", "-resize", f"{width}x", "-quality", str(quality), f"{name}.jpg"], capture_output=True).returncode:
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
        call = self.reply(role, done, request)
        if call is None:
            return
        delta = {"tool_calls": [{"index": 0, "id": f"c{len(self.calls)}", "function": {"name": call[0], "arguments": json.dumps(call[1])}}]}
        chunks = [{"choices": [{"delta": delta}]}, {"choices": [{"delta": {}, "finish_reason": "tool_calls"}], "usage": {"prompt_tokens": 100, "completion_tokens": 10}}]
        self.answer("text/event-stream", "".join(f"data: {json.dumps(c)}\n\n" for c in chunks) + "data: [DONE]\n\n")

    def reply(self, role, done, request):
        """The next tool call, or None to leave the app without an answer."""
        if role == "planner":
            return ("submit_plan", {"tasks": [{"id": "greet", "title": "Change the greeting", "role": "DEVELOPER", "instructions": "Edit app/src/main/java/Hello.kt", "depends_on": []}]})
        elif done == 0:
            return ("read_file", {"path": "app/src/main/java/Hello.kt"})
        elif done == 1:
            return ("edit_file", {"path": "app/src/main/java/Hello.kt", "old_text": "Hello", "new_text": "Marhaba"})
        else:
            if Model.stalls:
                Model.stalls -= 1
                self.stalled.set()
                time.sleep(90)  # the app is killed meanwhile
                return None
            return ("finish", {"summary": "The greeting is changed.", "success": True})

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
