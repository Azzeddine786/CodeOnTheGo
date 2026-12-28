# Security

Please do not open a public issue for a vulnerability. Use **Security › Report a vulnerability** in this repository instead.

What Warsha does to protect you:

- API keys are encrypted with a key held by Android Keystore and are never written into projects, logs or builds.
- Signing passwords are asked for every time and never stored.
- Files are sent to an AI provider only after you allow it for that run. Secrets found in them are replaced first.
- Agents have a closed list of tools. They cannot run free commands, publish, upload or install.

Beta builds are signed with the public test key in `signing/`. Download them only from this repository's Releases page.
