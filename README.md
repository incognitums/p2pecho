# p2pecho

<p align="center">
  <img src="docs/logo.png" alt="p2pecho logo" width="160" />
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPLv3-blue.svg" alt="License: GPL v3" /></a>
  <img src="https://img.shields.io/badge/Status-v0.1.0--beta-orange.svg" alt="Status: v0.1.0-beta" />
  <img src="https://img.shields.io/badge/Rust-Core-black.svg" alt="Rust Core" />
  <img src="https://img.shields.io/badge/Android-arm64--v8a-green.svg" alt="Android arm64-v8a" />
  <img src="https://img.shields.io/badge/Crypto-X25519%20%2B%20ML--KEM--768-10B981.svg" alt="PQ-Hybrid E2EE" />
</p>

**Serverless, Post-Quantum Hybrid 1:1 private voice call, encrypted chat & file messenger** built **Rust-first** over [`iroh`](https://github.com/n0-computer/iroh) QUIC (`ALPN: p2pecho/1`) — **no central servers, no accounts, no phone numbers**.

> **ภาษาไทย:** แอปโทรเสียงส่วนตัว แชท และส่งไฟล์แบบ P2P 1:1 ไร้คลาวด์กลาง ออกแบบด้วย **Rust Core** และเข้ารหัส **Post-Quantum Hybrid (`X25519 + ML-KEM-768` และ `Ed25519 + ML-DSA-65`)** ตั้งแต่เริ่มต้น ไม่ต้องสมัครบัญชี ไม่ใช้เบอร์โทร และไม่ผ่านเซิร์ฟเวอร์เก็บข้อมูลกลาง

---

## Features / ความสามารถหลัก (`v0.1.0-beta`)

- **Post-Quantum Hybrid E2EE from Day 1:**
  - Key exchange: **`X25519 + ML-KEM-768 (FIPS 203) + 256-bit PSK`**
  - Identity authentication: **`Ed25519 + ML-DSA-65 (FIPS 204)`**
  - Session encryption: **`AES-256-GCM`** with deterministic 96-bit nonces, 128-packet anti-replay window, and automatic mid-call **Rekey** every 3 minutes (or manual Rekey button) with `zeroize`.
- **Real-Time Private Voice (20 ms PCM16) & Call Controls:**
  - Runs over **QUIC Unreliable Datagrams (RFC 9221)** to avoid TCP head-of-line blocking, with automatic stream fallback.
  - **Call Waiting** banner with reject / switch-call support.
  - **Audio Output & Mic Picker** (`🎧 Bluetooth/AirPods`, `USB-C`, `Wired`, `📱 Earpiece`, `🔊 Speaker`) with automatic headset routing & `AudioRecord.preferredDevice` mic binding.
- **Direct 1:1 Encrypted Chat & Streaming File Transfer (No Ringing Required):**
  - Send UTF-8 messages (Thai/Emoji), quick emoji picker, camera photos, gallery images, documents, and **AAC Voice Notes (`🎙️`)**.
  - **Streaming File Transfer** (`<= 64 KiB` chunks, constant RAM, end-to-end **SHA-256** verification) + offline outbox with automatic flush on network recovery.
  - **LINE-style Chat UI** with borderless image previews, in-app zoomable image viewer + quick draw/annotate-and-reply, and inline MP3/voice-note player.
- **Mobile Reliability & Diagnostics:**
  - **Background Standby Service** (`dataSync` / `microphone`) with lock-screen full-screen incoming call wakeup and one-tap battery optimization prompt.
  - **Automatic Android Network-Change Recovery** (`ConnectivityManager.NetworkCallback` → `iroh::Endpoint::network_change()`) + live 3-state Network/Relay indicator (`🟢 Ready`, `🟡 Connecting Relay`, `🔴 No Internet`).
  - **Opt-in Privacy-Safe Debug Log** (disabled by default; never logs message plaintext or keys; exportable via Android Share Sheet).
- **Zero-Server `ECHO1.` Pairing:**
  - Exchange identity out-of-band via QR code (camera scan or image import) or `ECHO1.` pairing string.

---

## Security & Beta Notice

`p2pecho` is currently in **`v0.1.0-beta`**. While the cryptographic primitives use standard RustCrypto/PQ crates (`ml-kem`, `ml-dsa`, `x25519-dalek`, `ed25519-dalek`, `aes-gcm`, `hkdf`) and pass the automated E2E/negative test suite (`cargo test`), the protocol and implementation **have not yet undergone a formal third-party cryptographic audit**.

---

## Android Quick Start (Beta Testers)

1. Install the APK (`arm64-v8a`, Android 8.0+ / API 26+) on both devices.
2. Grant **Microphone**, **Notifications**, and **Unrestricted Battery** (plus **Background Autostart** on Xiaomi/HyperOS/MIUI devices so calls arrive when the app is closed).
3. On Device A: open **QR ของฉัน (My QR)** → show QR or copy `ECHO1.` code.
4. On Device B: open **รายชื่อ (Contacts) → `+ เพิ่มเพื่อน`** → scan QR (or paste `ECHO1.` code).
5. Both devices can now call (`📞`), direct chat (`💬`), or send files (`+` / `📷` / `🖼️` / `🎙️`) 1:1.

---

## Building from Source

### 1. Rust Core & Tests
```bash
cargo test
cargo run -- --version
cargo run -- verify
```

### 2. Android Native Library (`arm64-v8a`) + APK
Requires Android NDK (`aarch64-linux-android26-clang`) and Android SDK 34:

```powershell
# Cross-compile Rust JNI library
$ndkBin = "$env:ANDROID_HOME\ndk\26.1.10909125\toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:CC_aarch64_linux_android = "$ndkBin\aarch64-linux-android26-clang.cmd"
$env:AR_aarch64_linux_android = "$ndkBin\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndkBin\aarch64-linux-android26-clang.cmd"
cargo build --target aarch64-linux-android --profile release-android --features android-jni --lib

Copy-Item target\aarch64-linux-android\release-android\libp2pecho.so android\app\src\main\jniLibs\arm64-v8a\libp2pecho.so

# Build Android Debug APK
cd android
.\gradlew :app:assembleDebug
```

Normative protocol & architecture notes: [`docs/spec.md`](docs/spec.md).

---

## Ecosystem

- [`p2pgate-rs`](https://github.com/incognitums/p2pgate-rs) — Native Rust P2P TCP/UDP/SOCKS5 gateway
- [`p2pbeam`](https://github.com/incognitums/p2pbeam) — Cross-platform P2P file sharing & Air-Drive

---

## License

Copyright (C) 2026 incognitums.

This program is free software: you can redistribute it and/or modify it under the terms of the **GNU General Public License** as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version (`GPL-3.0-or-later`). See [`LICENSE`](LICENSE) for the full text.
