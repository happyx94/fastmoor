# Fastmoor

[![ci](https://github.com/happyx94/fastmoor/actions/workflows/ci.yml/badge.svg)](https://github.com/happyx94/fastmoor/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

**Android automation with ADB powers, run from the phone itself. No root, no computer.**

Fastmoor by Lu Labs, maintained by [@happyx94](https://github.com/happyx94).

## Why Fastmoor

Most automation apps hit a wall at the things only ADB can do: toggling Wi-Fi or mobile data, writing secure settings,
tapping the screen, running shell commands. They send you to root, to Shizuku, or to a computer.

Fastmoor builds the ADB client into the app. You pair it with your phone's own **Wireless debugging** once, and from
then on its macros run `adb shell` commands over an on-device link to the phone's own `adbd`. You don't need a computer
after setup, and there's no root, no Shizuku and no companion app.

- **Pairing without leaving Settings.** Open *Pair device with pairing code*, and Fastmoor asks for the 6-digit code
  in a notification reply. The ADB pairing protocol (SPAKE2 and TLS key export) is implemented in the app.
- **Wireless debugging that stays on.** The built-in *Keep Wireless debugging on* macro switches it back on after a
  reboot, a network change, or when Android turns it off by itself. It can also open a fixed port (5555) so an ADB
  client always finds the phone. Per-network backoff and a loop guard stop it fighting the system.
- **A full macro engine.** WHEN any trigger fires → IF constraints hold (all or any) → DO steps in order, with
  if/else, variables and `${var}` substitution in every text field.

## Features

All of these are defined in the source today (`app/src/main/java/com/lulabs/fastmoor/engine/Registry.kt`).

**Triggers (31):** phone restarted, Wi-Fi connected/disconnected, network changed, a setting changed, Wireless debugging
turned off, charger in/out, battery level, headphones, screen on/off, phone unlocked, time of day, repeating timer,
arrive at or leave a place, app opened/closed, notification received, incoming call, call ended, text message
received, Bluetooth device connected/disconnected, NFC tag, Quick Settings tile, home-screen shortcut, home-screen
widget, webhook (web request), agent or `adb` command, and Fastmoor updated.

**Actions (38):**
- Radios and debugging: Wi-Fi, mobile data, airplane mode, Bluetooth and Wireless debugging on/off; make sure
  Wireless debugging is on; USB debugging on; open fixed ADB port 5555.
- Settings and shell: change a setting; run an `adb shell` command (its output can be saved to a variable).
- Input: tap, swipe, press a key, type text.
- Screen reading (accessibility service): tap text on screen, wait for text, read the screen.
- Apps and web: open an app, force-stop an app, send an intent, open a web page, web request.
- Feedback: notification, pop-up, speak text, vibrate.
- Sound and display: volume, ringer mode, Do Not Disturb, brightness, screen timeout, flashlight.
- Flow: wait, if/else, set variable, run another macro, stop, write to the event log.

**Constraints (9):** time window, days of the week, battery level, charging, on Wi-Fi, screen on, setting value,
variable check, ADB link ready.

**Also:**
- Starter templates, plus import and export of all macros and variables as JSON.
- Quick Settings tiles, home-screen widgets and shortcuts.
- An optional local webhook with a secret token per macro. It's off by default; see [Security](#security).
- An `adb shell am broadcast` interface for scripts, CI and AI agents, with a stable logcat contract
  ([docs/AUTOMATION.md](docs/AUTOMATION.md)).
- An event log that keeps the last 200 events across reboots.
- Native Kotlin with no AndroidX and no third-party libraries, and a light and a dark theme.

## Requirements

- **Android 11 or newer** (minSdk 30, targetSdk 34).
- **Developer options with Wireless debugging**, and a Wi-Fi connection when you pair.
- **In-app pairing needs TLS key export**, which Android 12 and newer provide. On Android 11 Fastmoor tries a hidden
  platform API, and if that isn't available you grant the permission once from a computer instead:
  `adb shell pm grant com.lulabs.fastmoor android.permission.WRITE_SECURE_SETTINGS`.
- Some phone makers add their own switches. For example, Xiaomi, Redmi and POCO phones (MIUI / HyperOS) put home-screen
  widgets and shortcuts behind their own permission, and Fastmoor explains how to allow it. Fastmoor has been tested on
  Android emulators (API 30, 34, 35 and 36) and a Xiaomi HyperOS phone. Reports from other devices are welcome.
- Some features need extra permissions: notification access, usage access, the accessibility service, location, or
  exact alarms. You only need the ones your macros use.

## Screenshots

| Macros | Pairing setup | Macro editor | Event log |
|---|---|---|---|
| <img src="docs/screenshots/01-home.png" width="200" alt="Macros"> | <img src="docs/screenshots/02-pairing.png" width="200" alt="Pairing setup"> | <img src="docs/screenshots/03-macro-editor.png" width="200" alt="Macro editor"> | <img src="docs/screenshots/04-run.png" width="200" alt="Event log"> |

## Install

1. Download `fastmoor-<version>.apk` and `SHA256SUMS` from [Releases](https://github.com/happyx94/fastmoor/releases).
2. Check the download:
   ```bash
   sha256sum -c SHA256SUMS
   apksigner verify --print-certs fastmoor-<version>.apk
   ```
   Release APKs are signed by `CN=Lu Labs, O=Lu Labs`. The signing certificate's SHA-256 is:
   ```
   c0f3f9f990c0a152386db5a533a4a1a2eeeccf5d164242eea519384ec5d5ebb2
   ```
   Don't install an APK whose certificate doesn't match.
3. Install it, open Fastmoor, and follow the setup page to pair with Wireless debugging.

## Build from source

There's no Gradle. `tools/build_manual.sh` runs aapt2 → kotlinc → d8 → zipalign → apksigner directly.

You need JDK 17, Python 3, the Android SDK (`platforms;android-34`, `build-tools;34.0.0`) and the Kotlin compiler.
CI and releases use Kotlin 1.9.22, and `tools/ci_toolchain.sh` installs that exact toolchain on a GitHub runner.

```bash
export ANDROID_HOME=/path/to/android-sdk KOTLINC=/path/to/kotlinc/bin/kotlinc
bash tools/build_manual.sh all      # -> dist/Fastmoor-<VNAME>.apk, signed with a throwaway debug key
KS=my.p12 KS_ALIAS=mykey KS_PASS=... bash tools/build_manual.sh all   # sign with your own key (KS_KEY_PASS optional)
bash tools/jvm_test.sh              # pairing / crypto self-test (JVM)
bash tools/engine_test.sh           # macro engine tests (JVM)
```

Your own build is signed with a different key, so Android won't install it over a release build. Uninstall the release
build first.

**CI:**
- `.github/workflows/ci.yml` builds the APK and runs both JVM suites on every push and pull request.
- `release.yml` builds the signed APK and publishes a release for `v*` tags. A tag with a `-`, such as `v1.0.0-beta.1`,
  is marked as a prerelease.
- Emulator end-to-end tests run only when started by hand. See `.github/workflows/emulator-e2e.yml` and
  [ci/README.md](ci/README.md).

More docs: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) (packages, key APIs) and
[docs/AUTOMATION.md](docs/AUTOMATION.md) (broadcasts and log markers).

## Security

Fastmoor deliberately gives itself **ADB shell access to the phone it runs on**. Treat it like leaving a computer
plugged in with USB debugging authorized:

- Keep Wireless debugging on only for networks you trust.
- Import only macros you have read.
- Leave the fixed port and the webhook off unless you need them.

The app has no analytics and no server. [SECURITY.md](SECURITY.md) has the full risk model and how to report a
vulnerability privately.

## Related projects

- **[KeepADB](https://github.com/m00sfett/KeepADB)** (AGPL-3.0, on F-Droid) only keeps Wireless debugging on, with a
  tile, a widget and trusted-network rules. If that's all you need, use it. Fastmoor is for people who also want macros
  with ADB-level actions.
- **[Shizuku](https://github.com/RikkaApps/Shizuku)** (Apache-2.0) offers ADB or root privileges as a service that
  other apps call. Fastmoor keeps its ADB link to itself.
- **MacroDroid and Tasker** are mature proprietary automation apps. For ADB-only actions they need a helper, such as
  Shizuku or a computer.
- **Credits:** Fastmoor's SPAKE2 code is a Kotlin port of BoringSSL's, and its ADB wire formats follow AOSP
  `packages/modules/adb`. Shizuku and Kadb were used as references only. See [NOTICE](NOTICE) and
  [LICENSE-NOTICES.md](LICENSE-NOTICES.md).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[Apache License 2.0](LICENSE). Copyright 2026 Lu Labs contributors.
