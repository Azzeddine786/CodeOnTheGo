#!/usr/bin/env python3
"""Writes a placeholder google-services.json; the google-services plugin refuses to configure without one.

The values belong to no Firebase project, so nothing can be reported anywhere.
Usage: warsha-google-services.py [target], by default app/google-services.json.
"""

import json
import sys
from pathlib import Path

target = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent / "app/google-services.json"
config = {
    "project_info": {"project_number": "000000000000", "project_id": "warsha-placeholder"},
    "client": [
        {
            "client_info": {
                "mobilesdk_app_id": "1:000000000000:android:0000000000000000",
                "android_client_info": {"package_name": "org.appdevforall.codeonthego"},
            },
            "api_key": [{"current_key": "AIza" + "0" * 35}],
        }
    ],
    "configuration_version": "1",
}
target.write_text(json.dumps(config, indent=2) + "\n", "utf-8")
