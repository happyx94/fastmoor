# Licenses and notices

Fastmoor © 2026 Lu Labs contributors. Licensed under the Apache License, Version 2.0 (see `LICENSE`).

## Third-party code included
- **SPAKE2 (edwards25519)** — `app/src/main/java/com/lulabs/fastmoor/adb/Spake2.kt` is a Kotlin port of BoringSSL
  `crypto/curve25519/spake25519.cc`. Copyright 2016 The BoringSSL Authors. Licensed under the Apache License, Version 2.0.
- **ADB protocol constants and wire formats** (pairing packet header, PeerInfo layout, HKDF info string, message
  constants, RSA public-key struct) follow the Android Open Source Project `packages/modules/adb`
  (Apache License, Version 2.0).

## Used as references only (no code copied)
- Shizuku (RikkaApps) — Apache License 2.0
- Kadb (flyfishxu) — Apache License 2.0

## Deliberately not used
- spake2-java (LGPL-3.0), libadb-android (license unclear), bundled Conscrypt (platform TLS used instead).

Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0
