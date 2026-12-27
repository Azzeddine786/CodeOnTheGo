#!/usr/bin/env python3
"""Packs the committed source into a zip that opens in Android Studio as it is.

It adds what a clone lacks (a placeholder google-services.json) and lowers the memory limits, which
upstream sets for its build servers. Usage: warsha-studio-zip.py <target.zip>
"""

import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PREFIX = "Warsha-AI/"
MEMORY = {
    "org.gradle.jvmargs=-Xmx8192M": "org.gradle.jvmargs=-Xmx6144M",
    'options\\="-Xmx8192M"': 'options\\="-Xmx4096M"',
    "android.aapt2.daemonHeapSize=8192M": "android.aapt2.daemonHeapSize=4096M",
    "org.gradle.workers.max=30": "org.gradle.workers.max=4",
}

target = Path(sys.argv[1]).resolve()
with tempfile.TemporaryDirectory() as work:
    work = Path(work)
    properties = subprocess.check_output(["git", "show", "HEAD:gradle.properties"], cwd=ROOT, text=True)
    for old, new in MEMORY.items():
        if properties.count(old) != 1:
            sys.exit(f"gradle.properties changed upstream, not found once: {old}")
        properties = properties.replace(old, new)
    (work / "gradle.properties").write_text(properties, "utf-8")
    subprocess.check_call([sys.executable, str(ROOT / "scripts/warsha-google-services.py"), str(work / "google-services.json")])
    subprocess.check_call(
        [
            "git", "archive", "--format=zip", "-9", "-o", str(target),
            f"--prefix={PREFIX}app/", f"--add-file={work / 'google-services.json'}",
            f"--prefix={PREFIX}", f"--add-file={work / 'gradle.properties'}",
            f"--add-file={ROOT / 'docs/warsha/START-HERE.md'}",
            "HEAD", ":(exclude)gradle.properties",
        ],
        cwd=ROOT,
    )
