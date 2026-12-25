# p2pecho

<p align="center">
  <img src="docs/logo.png" alt="p2pecho logo" width="160" />
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue.svg" alt="License: GPL v3" /></a>
  <img src="https://img.shields.io/badge/Version-v0.5.4-10B981.svg" alt="Version: v0.5.4" />
  <img src="https://img.shields.io/badge/Rust-Core-black.svg" alt="Rust Core" />
  <img src="https://img.shields.io/badge/Android-arm64--v8a-green.svg" alt="Android arm64-v8a" />
  <img src="https://img.shields.io/badge/Crypto-X25519%20%2B%20ML--KEM--768-10B981.svg" alt="PQ-Hybrid E2EE" />
</p>

**Serverless, Post-Quantum Hybrid 1:1 private voice call, encrypted chat & file messenger** built **Rust-first** over [`iroh`](https://github.com/n0-computer/iroh) QUIC (`ALPN: p2pecho/1`) — **no central servers, no accounts, no phone numbers**.

> **ภาษาไทย:** แอปโทรเสียงส่วนตัว แชท และส่งไฟล์แบบ P2P 1:1 ไร้คลาวด์กลาง ออกแบบด้วย **Rust Core** และเข้ารหัส **Post-Quantum Hybrid (`X25519 + ML-KEM-768` และ `Ed25519 + ML-DSA-65`)** ตั้งแต่เริ่มต้น ไม่ต้องสมัครบัญชี ไม่ใช้เบอร์โทร และไม่ผ่านเซิร์ฟเวอร์เก็บข้อมูลกลาง

---

## Features / ความสามารถหลัก (`v0.5.4`)

- **Post-Quantum Hybrid E2EE from Day 1:**
  - Key exchange: **`X25519 + ML-KEM-768 (FIPS 203) + 256-bit PSK`**
  - Identity authentication: **`Ed25519 + ML-DSA-65 (FIPS 204)`**
  - Session encryption: **`AES-256-GCM`** with deterministic 96-bit nonces, 128-packet anti-replay window, and automatic mid-call **Rekey** every 3 minutes (or manual Rekey button) with `zeroize`.
- **Pure-Rust Opus 20 ms VoIP Voice & Call Controls:**
  - Compressed with pure-Rust **`rusty-opus 1.2.1`** (`16 kHz` mono VoIP @ `24 kbps`, in-band FEC + native Opus PLC, ARM NEON on `arm64-v8a`), saving **~8–10x cellular bandwidth** on 4G/5G while automatically falling back to `pcm16-passthrough` for `v0.1.0-beta` peers.
  - Runs over **QUIC Unreliable Datagrams (RFC 9221)** to avoid TCP head-of-line blocking, with automatic `VOICE_STREAM` fallback.
  - **Call Waiting** banner with reject / switch-call support, **Proximity screen-off WakeLock** for earpiece calls, **AudioFocus** pause/resume, **AGC**, **Audio Output & Mic Picker** (`🎧 Bluetooth/AirPods`, `USB-C`, `Wired`, `📱 Earpiece`, `🔊 Speaker`) with `AudioRecord.preferredDevice` mic binding, and **Completed Call Log** timeline pills in 1:1 chat.
- **Isolated Private Profiles ("Virtual Crypto SIM") & Optional Dual-Standby Watch:**
  - Create up to 8 isolated profiles with separate identity keys, contacts, chat history, custom relays, and optional per-profile passphrase.
  - Optional session-only **Dual-Standby Watch** (`1 Active + 1 Standby`, OFF by default) with independent SIM 1 / SIM 2 standby controls, quick toggle pill & Settings Switch, atomic handle-swap answer, and honest shared-IP privacy notice.
- **Direct 1:1 Encrypted Chat & Streaming File Transfer (No Ringing Required):**
  - Send UTF-8 messages, **Reply/Quote**, **single-message delete**, **inline in-memory search (`🔍`)**, quick emoji picker, camera photos, gallery images (**automatic EXIF stripping** on `.jpg`/`.png`/`.webp` before send), documents, and **AAC Voice Notes (`🎙️`)**.
  - **Streaming File Transfer** (`<= 64 KiB` chunks, constant RAM, end-to-end **SHA-256** verification) + offline outbox with automatic flush on network recovery.
  - **LINE-style Unified Chat UI** with inline previews, in-app zoomable image viewer + quick draw/annotate-and-reply, inline audio player, per-peer Mute/Block/Rename, and return-to-call banner during active calls.
- **3-Tab UI (`Contacts` | `My QR` | `Settings`), Boot Auto-Start & Bilingual EN/TH:**
  - Dedicated **Settings** tab organized into Privacy & Security, Background & Standby, Profile Backup & Storage, App & Updates, and collapsible Advanced & Diagnostics, keeping **My QR** focused cleanly on pairing identity.
  - **Boot & Package-Update Auto-Start (`BootReceiver`):** Resumes standby listening after reboot/app update (Android 14/15 `remoteMessaging` FGS, `QUICKBOOT_POWERON`, cold-boot network recovery, and `BOOT_COUNT` missed-boot detection) plus OEM Auto-Launch guidance.
  - **Bilingual EN / TH UI (`AppLang`):** Supports `Auto` (system locale), `English (EN)`, and `ไทย (TH)` with a 1-tap `🌐` switcher across all screens, dialogs, and notifications.
  - **Live Network/Relay Badge, Self-Hosted Custom Relay & Opt-In Debug Log:** 3-state indicator (`🟢 Ready`, `🟡 Relaying...`, `🔴 Offline`), self-hosted custom `iroh-relay` URL configuration (`Settings → Advanced & Diagnostics`, see [`deploy/iroh-relay/README.md`](deploy/iroh-relay/README.md)), and privacy-safe 500-line diagnostics log.
- **Opt-In Daily Update Check & 3-Layer Verified In-App APK Updater (`ORDER-AC`):**
  - Strictly **OFF by default**; when enabled in **Settings → App & Updates**, checks GitHub Releases once per 24 hours on app launch (never during active/ringing calls or while App Lock is locked) and surfaces a dismissible Home Update Banner with Skip/Release Notes.
  - Enforces a **3-layer verification pipeline** before launching Android's installer: strict HTTPS allowlist (`api.github.com`, `github.com`, `*.githubusercontent.com`) across redirects, `SHA256SUMS.txt` checksum + anti-downgrade guard, and official release signing certificate pinning (`4e403797...`).
- **At-Rest Storage Encryption & `.p2pecho-backup` Export/Restore:**
  - Encrypts local `contacts.json` (`P2PECHO_CT1\x01`) and per-line `chats/*.jsonl` (`ENC1.` peer-bound `AES-256-GCM`) via HKDF-SHA256 derived storage key with transparent auto-migration.
  - Export and atomically restore identity keys, contacts, and optional chat history as `.p2pecho-backup` (`scrypt` + `AES-256-GCM`) via Android SAF.
- **On-Device Privacy Hardening:** Biometric/PIN App Lock with `🔒` Quick Lock & `FLAG_SECURE` screen protection, per-contact disappearing messages, clear chat history, and joint Safety Number verification.
- **Missed Call Notifications & In-App History:** Missed-call notifications (`📞 Call Back`, `💬 Message`), plus in-app missed-call banner, unread contact badges, and persisted chat timeline entries (while suppressing alerts on local declines).
- **Signed Release APKs & Automated CI:**
  - R8-minified ~6.4 MB release APKs with reproducible GitHub Actions builds, `SHA256SUMS.txt`, and `apksigner` verification ([`docs/RELEASE_SIGNING.md`](docs/RELEASE_SIGNING.md)).
- **Zero-Server `ECHO1.` Pairing:**
  - Exchange identity out-of-band via QR code (camera scan or image import) or `ECHO1.` pairing string.

---

## Security & Release Notice

`p2pecho` is currently at **`v0.5.4`**. While the cryptographic primitives use standard RustCrypto/PQ crates (`ml-kem`, `ml-dsa`, `x25519-dalek`, `ed25519-dalek`, `aes-gcm`, `hkdf`, `scrypt`) and pass the automated E2E/negative test suite (`cargo test`, `71/71`), the protocol and implementation **have not yet undergone a formal third-party cryptographic audit**.

---

## Android Quick Start (`v0.5.4`)

1. **Upgrading from `v0.5.3` / `v0.5.2` / `v0.5.1` / `v0.5.0` / `v0.4.0` / `v0.3.0` / `v0.2.0`:** From `v0.5.0+`, you can update directly in-app via **Settings → App & Updates** (3-layer verified download + installer). Users on any signed `v0.2.0+` release APK can also **upgrade to `v0.5.4` in-place** while preserving existing data. Because `v0.1.0-beta` used a debug signing key, uninstall `v0.1.0-beta` once before installing the signed release APK.
2. **Verify your download** (recommended):
   ```bash
   sha256sum -c SHA256SUMS.txt
   apksigner verify --print-certs p2pecho-android-0.5.4-arm64-v8a-release.apk
   ```
   Confirm that `Signer #1 certificate SHA-256 digest` matches the official `p2pecho` release signing key:
   - **SHA-256 (`apksigner`):** `4e403797f416466de8f893170f9fc0cf030ca8e093b888b8880ab3a93b65a0ae`
   - **Subject DN:** `CN=p2pecho, O=Incognitums, L=Bangkok, C=TH`

   See [`docs/RELEASE_SIGNING.md`](docs/RELEASE_SIGNING.md) for full verification details.
3. Grant **Microphone** and **Notifications**, then tap the in-app **Background & Auto-Launch** banner (`Setup`) to allow unrestricted battery and **Auto-launch / Background activity** (especially on Realme/OPPO ColorOS, Xiaomi MIUI/HyperOS, Vivo, and Samsung).
4. Tap **`🌐 TH` / `🌐 EN`** in the top bar anytime to switch between **Auto**, **English**, and **Thai**.
5. **Navigate & Pair:** Use the 3-tab layout (**Contacts** | **My QR** | **Settings**). Device A opens **My QR** → Device B opens **Contacts → `+ Add Friend`** → scan QR or paste `ECHO1.` code, then call (`📞`), chat (`💬`), or send files directly 1:1.

### Distribution, Obtainium Auto-Update & Self-Hosted Relay
- **Full Distribution Guide:** See [`docs/DISTRIBUTION.md`](docs/DISTRIBUTION.md) for signed APKs, verification, Obtainium, and IzzyOnDroid / F-Droid readiness.
- **Obtainium Auto-Update:** Import [`docs/obtainium-p2pecho.json`](docs/obtainium-p2pecho.json) into [Obtainium](https://github.com/ImranR98/Obtainium) or point Obtainium at `https://github.com/incognitums/p2pecho` (filtering release assets matching `p2pecho-android-.*-arm64-v8a-release\.apk`).
- **In-App Update Check & Verified Installer:** Open **Settings → App & Updates** for on-demand checks or opt-in daily checks (**OFF by default**; never connects unless enabled or manually tapped, and never checks during calls or while App Lock is locked). Downloads verify HTTPS GitHub hosts, `SHA256SUMS.txt`, anti-downgrade, and the official release certificate (`4e403797...`) automatically before installing.
- **Self-Hosted `iroh-relay`:** Deploy your own private relay using Docker Compose ([`deploy/iroh-relay/README.md`](deploy/iroh-relay/README.md)), then set the URL under **Settings → Advanced & Diagnostics → Custom iroh-relay URL** (configured per profile).

---

## Building from Source

### 1. Rust Core & Tests
```bash
cargo test
cargo run -- --version
cargo run -- verify
```

### 2. Android Native Library (`arm64-v8a`) + APK
Requires Android NDK `26.1.10909125` (`aarch64-linux-android26-clang`), Android SDK 34, JDK 17, and Gradle 8.9:

```powershell
# Cross-compile Rust JNI library
$ndkBin = "$env:ANDROID_HOME\ndk\26.1.10909125\toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:CC_aarch64_linux_android = "$ndkBin\aarch64-linux-android26-clang.cmd"
$env:AR_aarch64_linux_android = "$ndkBin\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndkBin\aarch64-linux-android26-clang.cmd"
cargo build --target aarch64-linux-android --profile release-android --features android-jni --lib

Copy-Item target\aarch64-linux-android\release-android\libp2pecho.so android\app\src\main\jniLibs\arm64-v8a\libp2pecho.so

# Build Android Debug or Release APK
cd android
gradle --no-daemon --console=plain :app:assembleDebug
gradle --no-daemon --console=plain :app:assembleRelease
```
To sign release builds locally or in CI, follow [`docs/RELEASE_SIGNING.md`](docs/RELEASE_SIGNING.md). Normative protocol & architecture notes: [`docs/spec.md`](docs/spec.md).

---

## Ecosystem

- [`p2pgate-rs`](https://github.com/incognitums/p2pgate-rs) — Native Rust P2P TCP/UDP/SOCKS5 gateway
- [`p2pbeam`](https://github.com/incognitums/p2pbeam) — Cross-platform P2P file sharing & Air-Drive

---

## License

Copyright (C) 2026 incognitums.

This program is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License** as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version (`GPL-3.0-or-later`). See [`LICENSE`](LICENSE) for the full text.
