#!/usr/bin/env python3
"""Takes the screenshots of the README on an emulator.

The screens and what they do are real; the model's answers are scripted. The on-device JDK cannot run here:
it aborts inside the emulator's arm64 translation, so nothing is built.
Usage: warsha-tour.py <app.apk> <apk to inspect> <name of the editor's project extra>
"""

import json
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


DEMO = "/sdcard/CodeOnTheGoProjects/DailyNotes"
SRC = "app/src/main/java/com/example/notes"
FILES = {
    "settings.gradle.kts": 'rootProject.name = "DailyNotes"\ninclude(":app")\n',
    "build.gradle.kts": 'plugins {\n    id("com.android.application") version "8.11.0" apply false\n    id("org.jetbrains.kotlin.android") version "2.1.21" apply false\n}\n',
    "app/build.gradle.kts": """plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.notes"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.notes"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
}
""",
    f"{SRC}/Note.kt": """package com.example.notes

data class Note(
    val id: Long,
    val title: String,
    val text: String,
)
""",
    f"{SRC}/NoteStore.kt": """package com.example.notes

/** Keeps the notes of the user, newest first. */
class NoteStore {
    private val notes = mutableListOf<Note>()

    fun add(note: Note) {
        notes.add(0, note)
    }

    fun remove(id: Long) {
        notes.removeAll { it.id == id }
    }

    fun all(): List<Note> = notes.toList()
}
""",
    f"{SRC}/MainActivity.kt": """package com.example.notes

import android.app.Activity
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView

class MainActivity : Activity() {
    private val store = NoteStore()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val list = ListView(this)
        setContentView(list)

        store.add(Note(1, "Shopping", "Milk, bread, mint"))
        store.add(Note(2, "Ideas", "A search box for the notes"))

        val titles = store.all().map { it.title }
        list.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            titles,
        )
    }
}
""",
}
GOAL = "Let people search their notes"


class Demo(Model):
    """Plays a small, plausible run, so that the screenshots show the real screens with readable content."""

    def reply(self, role, done, request):
        time.sleep(1)
        if role == "planner":
            task = lambda id, title, who, what, after=(): {"id": id, "title": title, "role": who, "instructions": what, "depends_on": list(after)}
            return ("submit_plan", {"tasks": [
                task("search", "Search notes by title and text", "DEVELOPER", f"Add search() to {SRC}/NoteStore.kt"),
                task("tests", "Test the search", "QA", "Cover search() with unit tests", ["search"]),
            ]})
        if "Test the search" in json.dumps(request["messages"][:2]):
            path = "app/src/test/java/com/example/notes/NoteStoreTest.kt"
            content = """package com.example.notes

import org.junit.Assert.assertEquals
import org.junit.Test

class NoteStoreTest {
    private val store = NoteStore().apply {
        add(Note(1, "Shopping", "Milk and mint"))
        add(Note(2, "Ideas", "A search box"))
    }

    @Test fun findsByTitleIgnoringCase() =
        assertEquals(listOf(1L), store.search("shop").map { it.id })

    @Test fun emptyQueryShowsEverything() =
        assertEquals(2, store.search(" ").size)
}
"""
            return ("write_file", {"path": path, "content": content}) if done == 0 else ("finish", {"summary": "Two unit tests cover the search.", "success": True})
        if done == 0:
            return ("read_file", {"path": f"{SRC}/NoteStore.kt"})
        if done == 1:
            old = "    fun all(): List<Note> = notes.toList()\n"
            new = old + """
    /** Notes whose title or text contains [query], ignoring case. */
    fun search(query: String): List<Note> {
        val wanted = query.trim()
        if (wanted.isEmpty()) return all()
        return notes.filter {
            it.title.contains(wanted, ignoreCase = true) ||
                it.text.contains(wanted, ignoreCase = true)
        }
    }
"""
            return ("edit_file", {"path": f"{SRC}/NoteStore.kt", "old_text": old, "new_text": new})
        return ("finish", {"summary": "NoteStore.search() finds notes by title and text.", "success": True})


def install():
    adb("root"); time.sleep(3); adb("wait-for-device")
    sh("settings put secure show_ime_with_hard_keyboard 0; settings put system screen_off_timeout 86400000")
    print(adb("install", "-g", sys.argv[1]))
    for op in ("REQUEST_INSTALL_PACKAGES", "SYSTEM_ALERT_WINDOW", "MANAGE_EXTERNAL_STORAGE"):
        sh(f"appops set {PKG} {op} allow")
    sh("mkdir -p /sdcard/Download; touch /sdcard/Download/S153.txt")
    for name, content in FILES.items():
        Path("demo", name).parent.mkdir(parents=True, exist_ok=True)
        Path("demo", name).write_text(content)
    sh("mkdir -p /sdcard/CodeOnTheGoProjects")
    adb("push", "demo", DEMO)
    adb("push", sys.argv[2], "/sdcard/Download/app-release.apk")
    tidy()
    server = ThreadingHTTPServer(("127.0.0.1", 8080), Demo)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    adb("reverse", "tcp:8080", "tcp:8080")
    sh(f"am start -W -n {UI}.HubActivity"); time.sleep(8)


def tidy():
    """Full signal and battery, no notification icons, a fixed clock."""
    sh("settings put global sysui_demo_allowed 1")
    for c in ("enter", "clock -e hhmm 1000", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e mobile hide", "notifications -e visible false"):
        sh(f"am broadcast -a com.android.systemui.demo -e command {c}")


def start_screen():
    sh(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER --activity-clear-task -n {PKG}/.activities.SplashActivity"); time.sleep(10)
    shot("start")


def open_file():
    """Walks the file tree to MainActivity.kt like a finger would."""
    sh(f"am start -W -n {PKG}/.activities.editor.EditorActivityKt --es {sys.argv[3]} {DEMO}"); time.sleep(8)
    tap_text("Open project menu"); time.sleep(3)
    say("TREE", tree=True)
    for name in ("app", "src", "main", "java", "com", "example", "notes"):
        if any(t == "MainActivity.kt" for t in texts()):
            break
        n = next((n for n in nodes() if (n.get("text") or "") == name or (n.get("text") or "").endswith("." + name)), None)
        if n is not None:
            tap(n); time.sleep(1.5)
    say("TREE OPEN")
    shot("explorer")
    tap_text("MainActivity.kt", tries=2); time.sleep(6)
    say("FILE", tree=True)
    shot("editor")


def project_hub():
    """Through the button in the editor's side bar, the way a user gets there."""
    tap_text("Open project menu"); time.sleep(3)
    say("SIDEBAR", tree=True)
    tap_text("Warsha center"); time.sleep(5)
    say("HUB WITH PROJECT")
    shot("hub-project")
    tap_text("AI agents"); time.sleep(4)
    say("AGENTS FROM HUB")
    sh("input keyevent KEYCODE_BACK"); time.sleep(2)
    tap_text("Back to the editor"); time.sleep(3)
    print("back in", resumed())


def dark():
    sh("cmd uimode night yes"); time.sleep(4)
    sh(f"am start -W -n {PKG}/.activities.editor.EditorActivityKt --es {sys.argv[3]} {DEMO}"); time.sleep(8)
    say("DARK EDITOR")
    shot("dark-editor")
    for name, extra in (("HubActivity", ""), ("AgentsActivity", f"--es project {DEMO}")):
        sh(f"am start -W -n {UI}.{name} {extra}"); time.sleep(6)
        shot("dark-" + name.removesuffix("Activity").lower())
    sh("cmd uimode night no"); time.sleep(4)


def home():
    sh(f"am start -W -n {PKG}/.activities.editor.EditorActivityKt --es {sys.argv[3]} {DEMO}"); time.sleep(4)
    for _ in range(4):
        if "MainActivity" in resumed():
            break
        sh("input keyevent KEYCODE_BACK"); time.sleep(3)
        say("BACK", tree=True)
        for answer in ("Close without saving", "Close"):
            if tap_text(answer, tries=1):
                break
        time.sleep(3)
    say("HOME", tree=True)
    shot("home")


def provider():
    sh(f"am start -W -n {UI}.AiSettingsActivity"); time.sleep(3)
    tap(scroll_to("Anthropic")); tap(scroll_to("compatible")); time.sleep(1)
    tap([n for n in nodes() if n.get("class") == "android.widget.EditText"][1])
    sh(f"input text {Model.SECRET}")
    tap(scroll_to("Save and test connection")); time.sleep(5)
    tap(scroll_to("Not chosen")); tap(scroll_to("scripted-model", tries=2))


def agents():
    page = f"am start -W -n {UI}.AgentsActivity --es project {DEMO}"
    sh(page); time.sleep(4)
    tap([n for n in nodes() if n.get("class") == "android.widget.EditText"][0])
    sh(f"input text '{GOAL.replace(' ', '%s')}'")
    tap(scroll_to("Send project files to"))
    sh("input swipe 540 900 540 1500 200"); time.sleep(1)
    shot("agents-new")
    tap(scroll_to("Start")); time.sleep(10)
    shot("agents-review")
    tap(scroll_to("Review changes")); time.sleep(3)
    shot("review")
    tap(scroll_to("Approve selected")); time.sleep(10)
    sh(page); time.sleep(3)
    tap(scroll_to("Review changes")); time.sleep(3)
    shot("review-test")
    tap(scroll_to("Approve selected")); time.sleep(8)
    sh(page); time.sleep(3)
    say("AGENTS DONE")
    shot("agents-done")
    print(sh(f"cat {DEMO}/{SRC}/NoteStore.kt; ls {DEMO}/app/src/test/java/com/example/notes"))


def others():
    for name, extra in (("HubActivity", ""), ("ReleaseActivity", "--es file /sdcard/Download/app-release.apk"), ("SdkActivity", "")):
        sh(f"am start -W --activity-clear-task -n {UI}.{name} {extra}"); time.sleep(6)
        say(name)
        shot(name.removesuffix("Activity").lower())


def arabic():
    sh("setprop persist.sys.locale ar-MA; setprop ctl.restart zygote"); time.sleep(20)
    adb("wait-for-device")
    wait(lambda: sh("getprop sys.boot_completed") == "1" and "mCurrentFocus" in sh("dumpsys window"), 120); time.sleep(15)
    tidy()
    for name, extra in (("HubActivity", ""), ("AgentsActivity", f"--es project {DEMO}"), ("ReleaseActivity", "--es file /sdcard/Download/app-release.apk")):
        sh(f"am start -W --activity-clear-task -n {UI}.{name} {extra}"); time.sleep(8)
        say(name + " ar")
        shot("ar-" + name.removesuffix("Activity").lower())


def main():
    for f in (install, open_file, project_hub, home):
        step(f)
    print(crashes()[:6000])


main()
