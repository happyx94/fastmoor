# Contributing

Thanks for helping. Small, focused pull requests are easiest to review.

- **Build and test before you open a PR:** `bash tools/build_manual.sh check`, `bash tools/jvm_test.sh`,
  `bash tools/engine_test.sh`. New pure (android-free) logic should get a JVM test next to the existing ones.
- **No new dependencies.** The app is plain Kotlin on the Android SDK with no AndroidX or third-party libraries; keep it
  that way unless a PR explains why it's worth it.
- **Phone-maker quirks** (Samsung, Xiaomi/HyperOS, OnePlus/OPPO, …) are welcome in `util/Oem.kt` and the Setup page.
  Say which phone and Android version you tested on.
- **New triggers/actions** go in `engine/Registry.kt` (spec) plus their implementation; list any permission or setup
  step they need so the Setup page can explain it.
- UI text: plain wording, readable in light and dark themes (WCAG AA contrast).
- By contributing you agree your contribution is licensed under the Apache License 2.0.

Security issues: see `SECURITY.md` (please report privately).
