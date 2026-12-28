<div align="center">

<img src="docs/images/banner.png" alt="Warsha AI: build Android apps on your phone, with AI agents that ask first" width="100%">

<br>

[![Download](https://img.shields.io/badge/Download-beta-0F4C5C?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Azzeddine786/CodeOnTheGo/releases/latest)
[![Support](https://img.shields.io/badge/Support-PayPal-F4A259?style=for-the-badge&logo=paypal&logoColor=white)](https://paypal.me/azzddine)

[![Build](https://github.com/Azzeddine786/CodeOnTheGo/actions/workflows/warsha.yml/badge.svg)](https://github.com/Azzeddine786/CodeOnTheGo/actions/workflows/warsha.yml)
![Android 9+](https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white)
![arm64](https://img.shields.io/badge/arm64-64--bit-555)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)

**English** · [العربية](README.ar.md)

</div>

**Warsha** (ورشة, *workshop*) is a full Android IDE that runs on your phone. Write Kotlin and Java, build with real Gradle, sign, and check the result before release. Eleven AI agents can do the work with you: they plan, edit, test and repair, and **no change reaches your project until you approve it**.

## See it

| Say what you want | Watch the agents | Approve every line |
|:---:|:---:|:---:|
| <img src="docs/images/agents-new.jpg" width="250" alt="Typing a goal for the agents"> | <img src="docs/images/agents-review.jpg" width="250" alt="Agents at work, waiting for a review"> | <img src="docs/images/review.jpg" width="250" alt="Reviewing a change line by line"> |
| **Code in a real editor** | **One place for every tool** | **Check before you publish** |
| <img src="docs/images/editor.jpg" width="250" alt="Kotlin code in the editor"> | <img src="docs/images/hub.jpg" width="250" alt="The Warsha center"> | <img src="docs/images/release.jpg" width="250" alt="The release report"> |

<sub>Screenshots of the app itself, taken on an Android 12 emulator. The answers of the AI model in them are scripted.</sub>

## What you get

**AI agents that ask first**
- Project manager, architect, Android developer, Gradle, UI/UX, QA, security, performance, release and documentation agents, led by a supervisor.
- Every edit is shown as a diff. Deleting files and changing build scripts always waits for you.
- When a build fails, the agents repair it, and undo a repair that did not help.
- Work goes on with the screen off, and continues where it stopped if Android closes the app.
- Bring your own key: Anthropic, OpenAI, Google Gemini, or any OpenAI-compatible server, including one on your own network.

**From code to a signed app**
- Editor with Java, Kotlin and XML support, file tree, Git, terminal and app logs.
- Build center for debug and release APKs and AABs. Testing center for unit tests.
- Create, import and back up signing keys. Passwords are never stored.
- Release center that inspects an APK or AAB and lists what Google Play is likely to reject.

**Made for the phone**
- Works in English, Arabic (right to left) and French, in light and dark.
- API keys are encrypted with Android Keystore. Secrets found in your files are hidden before anything is sent.

## Install

You need a 64-bit phone with Android 9 or newer and about 6 GB of free space.

1. Open [**Releases**](https://github.com/Azzeddine786/CodeOnTheGo/releases/latest) and download both files:
   - `Warsha-AI-…-arm64.apk`, the app
   - `assets-arm64-v8a.zip`, the JDK, Android SDK and Gradle for the phone
2. Leave the zip in the phone's **Download** folder. Do not unpack or rename it.
3. Install the APK, open it and finish the setup.
4. Create or open a project, wait for the sync, then open the **Warsha center** from the side bar.
5. Add an AI provider key under **Settings** if you want the agents.

> [!IMPORTANT]
> If the original Code on the Go is installed, uninstall it first: both use the same app id. Projects in `CodeOnTheGoProjects` stay.

## State of the project

This is a **beta**. The build, the agents, key creation, the release report and recovery after a kill are tested automatically, on every change or on an emulator. Building a project on a physical phone still needs reports from real devices. The full list, with what is missing and why, is in [STATUS](docs/warsha/STATUS.md).

Warsha is not on Google Play and cannot be: running a compiler on the phone needs an older `targetSdk` than Play accepts.

## Support the project

Warsha is free and has no ads. If it saves you time, you can help pay for test phones and more work on it:

<a href="https://paypal.me/azzddine"><img src="https://img.shields.io/badge/Donate_with-PayPal-F4A259?style=for-the-badge&logo=paypal&logoColor=white" alt="Donate with PayPal"></a>

A star, a [bug report](https://github.com/Azzeddine786/CodeOnTheGo/issues) or a translation helps too.

## Build it yourself

```sh
python3 scripts/warsha-google-services.py   # placeholder, belongs to no real Firebase project
./gradlew :app:assembleV8Small
```

| | |
|---|---|
| [Build guide](docs/warsha/BUILD.md) | GitHub Actions, your computer, Android Studio |
| [Architecture](docs/warsha/ARCHITECTURE.md) | How the engine, the screens and the IDE fit together |
| [Test report](docs/warsha/TEST_REPORT.md) | What was run and what was not |
| [Contributing](CONTRIBUTING.md) | Where to start |

## Author

Warsha AI is created and maintained by **[Azzeddine](https://github.com/Azzeddine786)**.

## Built on

Warsha AI is a modified version of [**Code on the Go**](https://github.com/appdevforall/CodeOnTheGo) by App Dev for All, which continues [AndroidIDE](https://github.com/AndroidIDEOfficial/AndroidIDE) by Akash Yadav and uses [Termux](https://github.com/termux) for its terminal. The editor, the terminal, the language servers and the on-device Gradle service are their work. The agents, the Warsha center and its build, signing, testing and release tools were added here, starting on 2026-12-27. App Dev for All did not make this version and does not endorse it.

Third-party material and its licenses: [upstream README](docs/upstream/README.md) · [license inventory](docs/warsha/LICENSES.md).

## License

[GPL-3.0](LICENSE). You may use, share and change Warsha, and if you hand out a changed version you must share its source under the same license. It comes without any warranty.
