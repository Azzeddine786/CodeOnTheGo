# Contributing to Warsha AI

Bug reports, ideas, translations and pull requests are welcome, in Arabic, English or French.

1. Fork the repository and create a branch from `main`.
2. Build it as described in [docs/warsha/BUILD.md](docs/warsha/BUILD.md).
3. Run the tests that cover your change:
   ```sh
   ./gradlew :warsha:engine:test
   ./gradlew :app:testV8DebugUnitTest --tests "org.appdevforall.codeonthego.warsha.*"
   ```
4. Open a pull request that says what changes for the user.

Where things live: [docs/warsha/ARCHITECTURE.md](docs/warsha/ARCHITECTURE.md). Kotlin is indented with tabs. New texts go into the English, Arabic and French `warsha_strings.xml`.

Changes to the editor, the terminal or the Gradle service that are not specific to Warsha help more people in the original project, [Code on the Go](https://github.com/appdevforall/CodeOnTheGo).

By contributing you agree that your work is released under the [GPL-3.0](LICENSE).
