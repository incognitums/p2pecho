# p2pecho — Session Handoff Guide

**Last Updated:** 2026-12-16  
**Target Audience:** Future AI coding sessions and human contributors resuming work on `p2pecho`.

---

## 1. Project & Release Snapshot

- **Local Repository:** `D:/tunnel/p2pecho`
- **GitHub Repository:** `https://github.com/incognitums/p2pecho` (branch `main`, code baseline commit `f0c72d0`)
- **License:** `GPL-3.0-or-later` (`LICENSE` = GNU GPL v3.0, `35,149` bytes)
- **Latest Release:** `v0.1.0-beta` (`https://github.com/incognitums/p2pecho/releases/tag/v0.1.0-beta`)
  - **Asset:** `p2pecho-android-0.1.0-debug.apk` (`14,863,596` bytes)
  - **APK SHA-256:** `6837e9e9a95884e67a310fe58984062f4773733268492f6ad98b178467f4c413`
  - **Embedded Native Lib:** `lib/arm64-v8a/libp2pecho.so` (`8,424,504` bytes)
- **Local Shared APK Drop Path:** `C:\Users\csuti\beam-share\p2pecho-android-0.1.0-debug.apk`
- **GitHub CLI Note:** `gh` is authenticated as `incognitums` (cached account label may appear as `dhammawatthumpra-coder`, which was the previous GitHub username).

---

## 2. Repository Map

### Rust Core (`D:/tunnel/p2pecho/src/`)
| File | Responsibility |
|---|---|
| `lib.rs` | Public crate exports (`ALPN = b"p2pecho/1"`) |
| `main.rs` | Minimal CLI entry point |
| `pq_crypto.rs` | `X25519 + ML-KEM-768 + PSK` KEX, `Ed25519 + ML-DSA-65` dual signatures, `AES-256-GCM`, 128-packet anti-replay window, `zeroize` |
| `wire.rs` | Control stream framing (`0x01`–`0x0C`, `0x20`–`0x21`), `MAX_FRAME_BYTES = 1 MiB`, `FILE_CHUNK_SIZE = 64 KiB` |
| `transport.rs` | `iroh` `1.7.0` (`presets::N0`) endpoint wrapper, `network_change()`, `relay_health()` watcher |
| `pairing.rs` | `ECHO1.` pairing code encode/decode (`PAIRING_VERSION = 1`) |
| `storage.rs` | Local encrypted identity & contact store |
| `chat_store.rs` | Persistent 1:1 chat history, unread state, and offline outbox queue |
| `jitter.rs` | Adaptive voice datagram jitter buffer |
| `call.rs` | `CallSession`, `CallCtrl`, `180s` auto-rekey, dial/ring/handshake timeouts |
| `engine.rs` | `TalkEngine`, non-blocking `tokio::spawn` accept loop, call waiting, direct text/file send & receive, `network_status_json` |
| `android_jni.rs` | 27 JNI exports (`--features android-jni`) |

### Rust Test Suite (`D:/tunnel/p2pecho/tests/`) — **29/29 Passing**
- `call_session_test.rs`
- `direct_chat_test.rs`
- `engine_test.rs`
- `iroh_e2e_test.rs`
- `jitter_test.rs`
- `pairing_test.rs`
- `pq_crypto_test.rs`

### Android Client (`D:/tunnel/p2pecho/android/app/src/main/java/com/incognitums/p2pecho/`)
| File | Responsibility |
|---|---|
| `NativeTalkBridge.kt` | Loads `libp2pecho.so`, declares 27 JNI `external fun`s, `TalkEngineManager` event pump, `DebugLogStore` (500-line opt-in ring buffer) |
| `VoiceAudioEngine.kt` | 20 ms `AudioRecord`/`AudioTrack` (`16 kHz` mono `PCM16`), AEC/NS, `AudioRouteOption`, `AudioRecord.setPreferredDevice` mic binding, `AudioDeviceCallback` hot-plug |
| `CallForegroundService.kt` | Dual-mode foreground service (`dataSync` standby / `microphone` in-call), `200 ms` event poller, `ConnectivityManager.NetworkCallback`, lock-screen incoming call notifications |
| `MainActivity.kt` | Portrait-locked 3-tab/overlay UI: Contacts (expandable actions), My QR (`ECHO1.` + Advanced/Debug Log/Storage), Unified 1:1 Direct Chat (`directChatOverlay`), Active Call overlay + Call Waiting banner + Audio Route picker |
| `ScanQrActivity.kt` | CameraX + MLKit/ZXing live QR scanner & gallery image QR decode |
| `ImageViewerActivity.kt` | Full-screen image zoom, draw/text annotation, save, and send-back in chat |

---

## 3. Verified Build & Test Commands

### 1) Run Rust Tests
```powershell
# In D:/tunnel/p2pecho
cargo test
```

### 2) Cross-Compile `libp2pecho.so` for Android (`arm64-v8a`)
```powershell
$env:ANDROID_NDK_HOME = "C:\Users\csuti\AppData\Local\Android\Sdk\ndk\26.1.10909125"
$env:PATH = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin;$env:PATH"
$env:CC_aarch64_linux_android = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android26-clang.cmd"
$env:AR_aarch64_linux_android = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$env:ANDROID_NDK_HOME\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android26-clang.cmd"

cargo build --target aarch64-linux-android --profile release-android --features android-jni
Copy-Item -Force target\aarch64-linux-android\release-android\libp2pecho.so android\app\src\main\jniLibs\arm64-v8a\libp2pecho.so
```

### 3) Build Android Debug APK (Offline Gradle)
```powershell
Set-Location D:\tunnel\p2pecho\android
$env:JAVA_HOME = "C:\Users\csuti\.p2pbeam\jdk-17"
$env:ANDROID_HOME = "C:\Users\csuti\AppData\Local\Android\Sdk"
& "C:\Users\csuti\.p2pbeam\gradle-8.9\bin\gradle.bat" `
  -g "C:\Users\csuti\.gradle-p2pbeam" `
  --project-cache-dir "C:\Users\csuti\.gradle-p2pbeam\p2pecho-project-cache" `
  --offline --no-daemon --console=plain :app:compileDebugKotlin :app:assembleDebug
```
Output APK: `D:\tunnel\p2pecho\android\app\build\outputs\apk\debug\app-debug.apk`

---

## 4. Known Pitfalls & Architectural Invariants

1. **Network Transitions (`iroh` on Android):** Switching Wi-Fi ↔ 4G/5G stalls QUIC sockets unless `nativeNetworkChange` (`iroh::Endpoint::network_change()`) is invoked from `ConnectivityManager.NetworkCallback` and `MainActivity.onResume()`.
2. **Incoming Accept Loop:** `TalkEngine::start_listen` MUST `tokio::spawn` each incoming connection with `DEFAULT_INCOMING_HANDSHAKE_TIMEOUT = 10s`. Never await handshake sequentially on the accept loop (causes head-of-line deadlock).
3. **Identity Regeneration:** Calling `nativeInitIdentity` stops the active listener. Android MUST immediately call `nativeStartListen` and `CallForegroundService.startStandby` afterward.
4. **Notification Auto-Accept Prevention:** Keep `ACTION_SHOW_INCOMING` and `ACTION_ACCEPT_INCOMING` as distinct `PendingIntent` actions and ignore `Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` in `MainActivity`.
5. **Headset Microphone Routing:** Calling `AudioManager.setCommunicationDevice(output)` alone is NOT sufficient on Android — `VoiceAudioEngine` must also call `AudioRecord.setPreferredDevice(matchingInput)` so Bluetooth/USB headsets use their own microphone instead of the phone mic.
6. **Shell / `fastsh` Quoting on Windows:** `fastsh` strips PowerShell `$` variables (`$_`, `$adb`) inside double-quoted strings. Use `python -c` for ZIP/SHA-256 verification or avoid PowerShell automatic variables inside double quotes.
7. **Work Orders Rule (`D:\tunnel\workorders\`):** Every new `ORDER-*.md` and worker dispatch prompt in `D:\tunnel\workorders\` MUST start verbatim with:
   `ก่อนเริ่มงานให้อ่านคู่มือการใช้ WinHelm ที่ D:\tunnel\workorders\WINHELM-AGENT-GUIDE.md และทำ Pre-Flight Checklist (winhelm_status, git_status_structured, อ่านใบงานและ D:\tunnel\workorders\reports\TEMPLATE-REPORT.md) ให้ครบก่อนลงมือแก้โค้ด`

---

## 5. Prioritized Next Tasks (Phase 2 Backlog)

1. **P1 — Release Keystore Signing + GitHub Actions CI:** Generate/configure release signing (keep keystore outside git) and CI workflow building `cargo test` + `libp2pecho.so` + signed release APK + `SHA256SUMS.txt`.
2. **P2 — Opus 20 ms Voice Codec:** Replace raw `16 kHz PCM16` passthrough (`640 B` / `20 ms` ≈ `256 kbps`) with Opus (`24–32 kbps`) to reduce cellular data usage ~10x and improve call stability on poor 4G/5G links.
3. **P3 — Auto-Start Standby on Boot / App Update:** Add `BroadcastReceiver` for `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` to restart `CallForegroundService` standby when enabled.
4. **P4 — Multi-Party / Blind Room Hub & Desktop UI:** Implement `talkd` blind relay room + group chat/calls and desktop/CLI UI.
