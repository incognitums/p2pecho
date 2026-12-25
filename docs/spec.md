# p2pecho — Specification (v1.0-beta)

**Status:** `v0.5.4` Released (`Phase 2` Complete on `main` — Ringtone Manager & E2EE Caller Tune, 1-Way Verified Pair Request, Lock-Screen Call UI & Active-Call Heartbeat Stability)  
**Repository:** `https://github.com/incognitums/p2pecho`  
**Transport Baseline:** `iroh` `1.7.0` QUIC (`presets::N0`, ALPN `b"p2pecho/1"`)  
**License:** `GPL-3.0-or-later` (`LICENSE` = GNU General Public License v3.0)  
**Owner:** `incognitums`

Keywords **MUST / SHOULD / MAY** are used as in RFC 2119.

---

## 1. Purpose & Positioning

A small, auditable, serverless **Post-Quantum Hybrid 1:1 Private Voice Call, Direct Chat & File Transfer** application for **Android (`arm64-v8a`)** with a shared **Rust core** (`p2pecho`) portable to PCs and Linux/NAS.

No cloud account, no central server operated by us, and no push notification provider.

### Why Rust-First
1. **Real-Time Voice over Internet (20 ms frames):** Classical TCP/HyperDHT reliable streams suffer from head-of-line blocking under packet loss. `iroh` QUIC natively supports **QUIC Unreliable Datagrams (RFC 9221)** alongside reliable bi-streams, allowing dropped voice packets to be skipped without stalling playback.
2. **True Post-Quantum Hybrid E2EE Everywhere (including Android):** A pure-Rust core runs identical NIST FIPS 203 (`ML-KEM-768`), FIPS 204 (`ML-DSA-65`), `X25519`/`Ed25519`, and `AES-256-GCM` cryptography on Windows, Linux, and Android (`arm64-v8a`), eliminating `libnode.so` and GC pauses on 20 ms audio loops.
3. **Why a separate app (not a tab in `p2pbeam`):** `p2pbeam` stays focused on files / Air-Drive; `p2pecho` owns real-time audio pipelines, PQ-hybrid session ratcheting/rekeying, call signaling, and unified 1:1 direct messaging.

---

## 2. Goals / Non-goals

### Goals
1. **Post-Quantum Hybrid E2EE from Day 1:** Every call and direct message/file session uses **Hybrid Key Exchange (`X25519 + ML-KEM-768 + 256-bit PSK`)** and **Hybrid Signatures (`Ed25519 + ML-DSA-65`)** using standard RustCrypto crates (`ml-kem 0.3`, `ml-dsa 0.1`, `x25519-dalek 3.0`, `ed25519-dalek 3.0`, `aes-gcm`).
2. **Low-Latency Private Voice Calls:** 20 ms voice frames over QUIC Unreliable Datagrams (with `VOICE_STREAM` reliable stream fallback when datagrams are unavailable).
3. **Zero Cloud Dependency:** Direct P2P / LAN connections via `iroh` QUIC (`presets::N0` public discovery/relay only for NAT traversal; zero plaintext, identity keys, or PSKs ever leave member devices).
4. **Transparent & Auditable:** Every layer (PQ handshake, framing, audio pipeline, storage, Android JNI) is source-available under `GPL-3.0-or-later`.
5. **Familiar Pairing UX:** Compact `ECHO1.` pairing code / QR onboarding (CameraX live scanner + gallery image decode).
6. **Direct Chat & Media Without Ringing:** Silent PQ-Hybrid 1:1 text, emoji, voice notes, images, and arbitrary files with local persistence, offline outbox queuing, and `SHA-256` verification.

### Non-goals (v0.x)
- Wallets, payments, identity attestations (Nostr/PGP/DID), mini-app stores, bots/AI agents.
- Video calls, iOS, or public discovery directories / open federation.
- Third-party cloud OAuth / login flows inside the app.
- Custom cryptographic primitives.
- Onion routing / network-layer anonymity (explicitly non-claimed in §8).

---

## 3. Architecture (Two-Layer Defense-in-Depth)

```
  Peer A (Android / Rust)                            Peer B (Android / Rust)
 ┌──────────────────────────┐                       ┌──────────────────────────┐
 │ UI / Audio (20 ms PCM16) │                       │ UI / Audio (20 ms PCM16) │
 │ Layer 2: PQ-Hybrid E2EE  │                       │ Layer 2: PQ-Hybrid E2EE  │
 │  - X25519 + ML-KEM-768   │                       │  - X25519 + ML-KEM-768   │
 │  - Ed25519 + ML-DSA-65   │                       │  - Ed25519 + ML-DSA-65   │
 │  - AES-256-GCM / Rekey   │                       │  - AES-256-GCM / Rekey   │
 │ Layer 1: iroh 1.7.0 QUIC │                       │ Layer 1: iroh 1.7.0 QUIC │
 │  - Datagrams (Voice)     │◄══ Direct P2P / LAN ═►│  - Datagrams (Voice)     │
 │  - Bi-Stream (Ctrl/Chat) │   (or iroh Relay)     │  - Bi-Stream (Ctrl/Chat) │
 └──────────────────────────┘                       └──────────────────────────┘
```

### 3.1 Layer 1 — Transport (`iroh` QUIC)
- **QUIC Reliable Bi-Stream (ALPN `b"p2pecho/1"`):** Carries the PQ-Hybrid Handshake, call signaling (`RING`, `ACCEPT`, `REJECT`, `HANGUP`, `MUTE`), direct messaging/file transfer (`DirectText`, `FileStart`/`FileChunk`/`FileEnd`/`DirectAck`), and `VOICE_STREAM` fallback.
- **QUIC Unreliable Datagrams (RFC 9221):** Carries encrypted 20 ms voice frames (no TCP head-of-line blocking).
- **Non-blocking Incoming Accept Loop:** `TalkEngine::start_listen` spawns each accepted QUIC connection via `tokio::spawn` with `DEFAULT_INCOMING_HANDSHAKE_TIMEOUT = 10s` so stalled/half-open peers cannot block subsequent calls or messages.
- **Network Recovery & Health:** `TalkEndpoint::network_change()` notifies `iroh::Endpoint::network_change()` on Android `ConnectivityManager.NetworkCallback` transitions and `onResume()`, while `TalkEndpoint::relay_health()` watches `home_relay_status()`.
- **Implemented Timeouts (`src/call.rs` & `src/engine.rs`):**
  - `DEFAULT_DIAL_CONNECT_TIMEOUT = 20s`
  - `DEFAULT_DIAL_RING_TIMEOUT = 40s`
  - `DEFAULT_DIRECT_CONNECT_TIMEOUT = 10s`
  - `DEFAULT_INCOMING_HANDSHAKE_TIMEOUT = 10s`
  - Direct text / outbox flush timeout = `8s`

### 3.2 Layer 2 — Post-Quantum Hybrid E2EE
Even if a future quantum adversary breaks the underlying QUIC/TLS 1.3 transport (`X25519`), all application payloads remain protected by Layer 2:

1. **Out-of-Band Pairing (`ECHO1.` / QR):**
   - Encodes `v` (`1`), `psk` (256-bit random pre-shared key), `peerFingerprint` (SHA-256 of `Ed25519Pub || MlDsa65Pub`), `irohEndpointId`, optional `directAddr` (LAN hint), and UTF-8 `name`.
   - `psk` never traverses the network in plaintext.
2. **Per-Call / Per-Session Hybrid Key Exchange:**
   - Initiator generates fresh ephemeral **`X25519`** keypair + fresh ephemeral **`ML-KEM-768`** (FIPS 203) encapsulation keypair.
   - Responder encapsulates against Initiator's `ML-KEM-768` public key + computes `X25519` ECDH.
   - Both sides derive directional 256-bit traffic keys:
     ```
     master_secret = HKDF-SHA256(
       ikm  = x25519_ss || ml_kem_ss || psk,
       salt = "p2pecho-pq-v1",
       info = transcript_hash   // SHA-256 of full handshake messages
     )
     (tx_key, rx_key) = HKDF-Expand(master_secret, "dir-a->b" | "dir-b->a", 32)
     ```
3. **Hybrid Identity Authentication (Anti-MITM):**
   - Both peers sign `transcript_hash` using **both `Ed25519` and `ML-DSA-65` (FIPS 204)**.
   - Handshake fails immediately if either signature fails verification or does not match the pinned `peerFingerprint`.
4. **AEAD Media & Message Encryption + Anti-Replay:**
   - Cipher: **`AES-256-GCM`**.
   - **Deterministic 96-bit (`12B`) Nonce:** `[4B: direction (1B) || rekey_epoch (3B)][8B: monotonic packet_seq]`. Nonce reuse is impossible by construction; reaching `u64::MAX` or epoch overflow forces rekey/close.
   - **Sliding Anti-Replay Window (Datagrams):** Voice datagrams carry unencrypted `epoch (3B) + seq (8B)` as AAD alongside `ciphertext + 16B tag`, checked against a **128-packet sliding replay window** before decryption/playback.
5. **Forward Secrecy & In-Call Rekey:**
   - Ephemeral `X25519` and `ML-KEM` secret keys are zeroized from RAM (`zeroize` crate) immediately after deriving `tx_key`/`rx_key`.
   - Automatic in-call **Rekey every `180s`** (`DEFAULT_REKEY_INTERVAL`) plus manual trigger (`nativeTriggerRekey`), exchanging fresh ephemeral `X25519 + ML-KEM-768` keys over the control stream.

---

## 4. Wire Framing (Control Stream & Voice Datagrams)

### 4.1 Control Bi-Stream Framing (`src/wire.rs`)
```
frame := [len: uint32 BE][type: uint8][payload]      MAX_FRAME_BYTES = 1 MiB
```

| type | name | direction | payload |
|-----:|------|-----------|---------|
| `0x01` | `HsInit` | I → R | `v`, ephemeral `X25519_pk`, `ML-KEM-768_ek`, `client_nonce`, hybrid identity cert + sig |
| `0x02` | `HsResp` | R → I | `v`, ephemeral `X25519_pk`, `ML-KEM-768_ct`, `server_nonce`, hybrid identity cert + sig |
| `0x03` | `CallCtrl` | I ↔ R | Encrypted `{kind: RING \| ACCEPT \| REJECT \| HANGUP \| MUTE}` (with optional backward-compatible `codecs` / `codec` negotiation for `opus` and `pcm16`) |
| `0x04` | `ChatMsg` | I ↔ R | Legacy in-call encrypted UTF-8 message/file_offer (retained for backward compatibility) |
| `0x05` | `RekeyInit` | I ↔ R | Encrypted fresh ephemeral `X25519 + ML-KEM-768` rekey initiation |
| `0x06` | `RekeyResp` | I ↔ R | Encrypted fresh ephemeral `X25519 + ML-KEM-768` rekey response |
| `0x07` | `VoiceStream` | I ↔ R | Encrypted voice frame fallback when QUIC datagrams are unavailable |
| `0x08` | `DirectText` | I ↔ R | Encrypted direct UTF-8 text/emoji message (silent, no call ringing) |
| `0x09` | `FileStart` | I ↔ R | Encrypted file transfer metadata (`id`, `name`, `size`, `sha256`, `mime`) |
| `0x0A` | `FileChunk` | I ↔ R | Encrypted file data chunk (`<= 64 KiB` plaintext, `FILE_CHUNK_SIZE = 65536`) |
| `0x0B` | `FileEnd` | I ↔ R | Encrypted completion frame & `SHA-256` verification |
| `0x0C` | `DirectAck` | I ↔ R | Encrypted delivery / transfer acknowledgement |
| `0x20` | `Ping` | I ↔ R | Keep-alive / RTT probe request |
| `0x21` | `Pong` | I ↔ R | Keep-alive / RTT probe response |

### 4.2 Voice Datagram Format (QUIC Unreliable Datagram)
```
[magic/ver: 1B][epoch: 3B BE][seq: 8B BE][ciphertext + 16B AEAD tag]
AAD = magic/ver || epoch || seq  (12 bytes, authenticated, never forged)
```

---

## 5. Voice & Audio Pipeline

- **Current Audio Frame Format (`v0.2.0+`):** Pure-Rust **Opus `20 ms` VoIP** (`rusty-opus 1.2.1`, `16 kHz` mono, `24 kbps` target bitrate, in-band FEC + native Opus PLC, ARM NEON on `arm64-v8a`), reducing wire voice frames ~8–10x vs raw `640-byte` `PCM16`, with automatic backward-compatible `pcm16-passthrough` fallback for `v0.1.0-beta` peers.
- **Jitter Buffer (`src/jitter.rs`):** Adaptive jitter buffer absorbing 4G/Wi-Fi packet jitter and out-of-order datagrams using `seq`.
- **Android Audio Hardware (`VoiceAudioEngine.kt`):**
  - `AudioRecord` + `AudioTrack` in `AudioManager.MODE_IN_COMMUNICATION` with hardware `AcousticEchoCanceler` and `NoiseSuppressor` attached.
  - **Explicit Mic + Output Routing (`AudioRouteOption`):** Supports Earpiece, Speakerphone, Bluetooth SCO/LE (e.g., AirPods), USB Audio, and Wired Headset. Calls both `AudioManager.setCommunicationDevice(...)` (API 31+) / legacy SCO and **`AudioRecord.setPreferredDevice(matchingInput)`** so connected headsets use the headset mic rather than staying on the phone mic, with `AudioDeviceCallback` hot-plug auto-switching and an in-call route picker dialog.

---

## 6. Android Client & JNI Architecture (`com.incognitums.p2pecho`)

- **Native Bridge (`NativeTalkBridge.kt` & `src/android_jni.rs`):**
  - Packages `libp2pecho.so` (`arm64-v8a`) and exposes **36 `external fun` JNI methods** (27 baseline methods + backup export/import + clear/prune chat + custom relay get/set + `nativeSendDirectTextReply` + `nativeDeleteChatMessage` + `nativeRenameContact`).
- **Dual-Mode Background Service (`CallForegroundService.kt`):**
  - `foregroundServiceType="remoteMessaging|dataSync|microphone"`, `stopWithTask="false"`, `START_STICKY`.
  - Runs in low-priority `remoteMessaging` / `dataSync` standby mode while listening (no mic active), upgrades to `microphone` mode during active calls, and downgrades back to standby on hangup.
  - Polls `TalkEngineManager.pollAndDispatchEvents()` every `200 ms`, monitors `ConnectivityManager.NetworkCallback` (triggering `nativeNetworkChange` + delayed outbox flush), and posts high-priority lock-screen incoming call notifications (`ACTION_SHOW_INCOMING` vs `ACTION_ACCEPT_INCOMING` separated to prevent stale auto-accept).
  - **Boot & Package-Update Auto-Start (`BootReceiver.kt`, `ORDER-P` / `ORDER-S`):** Listens for `BOOT_COMPLETED`, `QUICKBOOT_POWERON`, and `MY_PACKAGE_REPLACED`; uses `FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING` on API 34+ (`dataSync` on API 29–33); guards cold-start standby via `hasExistingIdentity()`, `isAutoStartEnabled()`, and `isStandbyDesired()`; recovers network listeners after cold boot; detects missed boots via `Settings.Global.BOOT_COUNT`; and displays an in-app OEM Auto-Launch setup banner & checklist (`Realme/OPPO`, `Xiaomi`, `Vivo`, `Samsung`).
  - **Bilingual EN/TH UI (`AppLang.kt`, `ORDER-T1` / `ORDER-T2`):** Supports `Auto` (system locale), `th`, and `en` in `p2pecho_prefs` with a 1-tap `🌐` switcher across all activities, dialogs, and foreground service notifications.
- **UI & Media Features (`MainActivity.kt`, `ImageViewerActivity.kt`, `ScanQrActivity.kt`):**
  - **3-Tab Navigation (`Contacts` | `My QR` | `Settings`) & `ProfileStore`:** Consolidates settings under **Settings** (including `App & Updates` and `Advanced & Diagnostics`) with **Isolated Private Profiles (Virtual Crypto SIM)** and optional **Dual-Standby Watch** (SIM 1 / SIM 2 independent, session-only, off by default).
  - **Unified 1:1 Direct Chat (`directChatOverlay`):** Single chat UI used both from contact cards and during active calls (with a live active-call return banner; legacy in-call `chatOverlayPane` was removed in `ORDER-O`). Includes LINE-style collapsible composer, emoji grid, inline image thumbnails (`LruCache` 8 MiB), inline audio/MP3 player, `.m4a` AAC voice notes, `FileProvider` sharing, and offline outbox retry.
  - **Full-Screen Image Viewer & Annotator (`ImageViewerActivity.kt`):** Pinch-zoom, draw/text annotation, save, and send-back directly in chat.
  - **Call Waiting (`ORDER-N`):** Detects concurrent incoming calls while in an active call (`CallWaiting` / `CallWaitingEnded` events), plays call-waiting tone, and displays Reject / Switch Call banner without dropping the active call.
  - **Network Health, Codec Telemetry & Debug Log:** 3-state live relay/network indicator (`🟢 พร้อมรับสาย` / `🟡 กำลังต่อ Relay...` / `🔴 ไม่มีเน็ต`), live `OPUS` / `PCM16` codec display in the call status badge/notification telemetry, and opt-in privacy-safe 500-line `DebugLogStore` shareable as `.txt`.
- **Release Signing & CI (`.github/workflows/ci-release.yml`, `ORDER-Q`):** `buildTypes.release` uses R8 minification/shrinking and reads `P2PECHO_KEYSTORE_*` env vars or gitignored `android/keystore.properties` (never falling back to debug signing). See `docs/RELEASE_SIGNING.md` and `scripts/gen-release-keystore.ps1`.

---

## 7. Phases & Implementation Status

### Phase 0 — Rust PQ-Hybrid Crypto & QUIC Core — **DONE**
- [x] `Cargo.toml` + `src/pq_crypto.rs`, `src/wire.rs`, `src/transport.rs`, `src/jitter.rs`, `src/pairing.rs`, `src/storage.rs`, `src/call.rs`, `src/engine.rs`, `src/chat_store.rs`, `src/android_jni.rs`.
- [x] `X25519 + ML-KEM-768 + PSK`, `Ed25519 + ML-DSA-65`, `AES-256-GCM`, 128-packet anti-replay window, `zeroize`, `180s` auto-rekey + manual rekey.
- [x] **41/41** Rust unit & integration tests passing (`call_session_test`, `direct_chat_test`, `engine_test`, `iroh_e2e_test`, `jitter_test`, `pairing_test`, `pq_crypto_test`, `storage_backup_test`).

### Phase 1 — Android `arm64-v8a` App (`v0.1.0-beta`) — **DONE**
- [x] `ECHO1.` QR pairing (CameraX live scan + gallery decode) & local identity store.
- [x] Real-time 20 ms voice calls + `VOICE_STREAM` fallback + Call Waiting + Bluetooth/USB/Wired audio & mic routing.
- [x] Unified 1:1 Direct Chat, offline outbox, streaming encrypted file transfer (`SHA-256`), inline image/audio preview, voice notes, and image viewer/annotator.
- [x] Dual-mode Foreground Service background standby + lock-screen wakeup + `NetworkCallback` recovery + live relay health badge.
- [x] Public GPL-3.0-or-later repository & `v0.1.0-beta` GitHub Release.

### Phase 2 — Hardening, Codec Optimization & Distribution Pack — **DONE (`v0.5.4`)**
- [x] **Release Keystore Signing & GitHub Actions CI (`ORDER-Q`):** Env/properties release signing (unsigned fallback, zero debug-key fallback), R8 ProGuard rules, `scripts/gen-release-keystore.ps1`, `docs/RELEASE_SIGNING.md`, and `.github/workflows/ci-release.yml` (`SHA256SUMS.txt` + tagged releases).
- [x] **Opus 20 ms Voice Codec (`ORDER-R`):** Pure-Rust `rusty-opus 1.2.1` (`24 kbps`, in-band FEC + native PLC) integrated into `CallSession`/`TalkEngine` with backward-compatible `RING`/`ACCEPT` negotiation for `v0.1.0-beta` peers.
- [x] **Boot / Package-Update Auto-Start (`ORDER-P`):** `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), cold-start identity/preference guards in `CallForegroundService`, and Advanced UI toggle.
- [x] **OEM Auto-Launch Guidance & Cold-Boot Hardening (`ORDER-S`):** Android 14/15 `remoteMessaging` FGS, `QUICKBOOT_POWERON`, cold-boot network listener recovery, `BOOT_COUNT` missed-boot banner, and device-specific OEM setup guide.
- [x] **Bilingual EN/TH UI (`ORDER-T1` / `ORDER-T2`):** `AppLang` manager (`Auto` / `TH` / `EN`), top header & Advanced switcher, and full translation of all 8 Android Kotlin files.
- [x] **Phase 2B / `v0.3.0` Privacy & Daily-Driver Pack (`ORDER-U` / `ORDER-V` / `ORDER-W` + In-App Missed Calls):** Encrypted `.p2pecho-backup` export/import, Biometric/PIN app lock & `FLAG_SECURE`, disappearing message pruning & joint safety number check, custom `iroh-relay` URL (`relay_config.json`), missed-call notifications with quick actions plus in-app banner/badges/chat timeline history, opt-in manual GitHub update check, and Obtainium manifest (`docs/obtainium-p2pecho.json`).
- [x] **`v0.4.0` Release — Hardening, Profiles, Dual-Standby & Distribution Pack (`ORDER-X`–`ORDER-AB`):** Proximity/AudioFocus/AGC + completed call log + auto EXIF strip, at-rest storage encryption (`contacts.json` `P2PECHO_CT1\x01` + per-line `ENC1.` `chats/*.jsonl`), reply/delete/search/mute/block/quick lock, isolated Private Profiles (Virtual Crypto SIM) + optional Dual-Standby watch (SIM 1 / SIM 2 independent), 3-tab Settings UI, self-hosted `iroh-relay` Docker kit (`deploy/iroh-relay/`), and Fastlane metadata (`fastlane/metadata/android/{en-US,th}/`).
- [x] **`v0.5.0` Release — Opt-In Daily Update Check & 3-Layer Verified In-App APK Updater (`ORDER-AC`):** `AppUpdater` (`update_auto_check_v1` default `false`, 24h interval, skip-version & release-notes home banner), dedicated background `updateExecutor`, strict HTTPS GitHub host allowlist across redirects (`instanceFollowRedirects = false`), `SHA256SUMS.txt` verification, anti-downgrade guard, and official release certificate pinning (`4e403797...`) before launching Android's package installer via `FileProvider` (`REQUEST_INSTALL_PACKAGES`).
- [x] **`v0.5.1` Release — Maintenance & Verified In-App Updater Release (`versionCode = 6`):** Version metadata bump and end-to-end upgrade target for verifying live `v0.5.0` → `v0.5.1` in-app GitHub Release download, `SHA256SUMS.txt` checksum validation, and signing certificate pinning.
- [x] **`v0.5.2` Release — Security Hardening, Google Play Readiness & Accept-Loop Resilience (`versionCode = 7`, `ORDER-AF` / `ORDER-AG`):** Adversarial fuzz suite & Security Audit CI, dual-flavor `foss`/`play` packaging (`targetSdk 36`, `16 KB` ELF alignment, Edge-to-Edge UI), non-blocking `TalkIncoming` accept loop (`15s` timeout, `32`-handshake cap, `30s` diagnostic rate-limit), and `NativeTalkBridge.kt` idle error queue hygiene (`61/61` Rust tests).
- [x] **`v0.5.3` Release — Phone-Centric Brand Icon Refresh (`versionCode = 8`):** Updated app launcher adaptive icon (`#131823` background + safe-zone `ic_launcher_foreground.png`), rounded `ic_brand_logo.png` / `docs/logo.png`, and full-bleed opaque `512x512` Fastlane/Play Store `icon.png`.
- [x] **`v0.5.4` Release — Ringtone & E2EE Caller Tune, 1-Way Verified Pairing, Lock-Screen Call UI & Stability (`versionCode = 9`, `ORDER-AH` / `ORDER-AI`):** Added unified Ringtone Manager, true `Calling->Ringing` signaling & E2EE remote caller tune up to 5 min (`300s` streaming preview with live progress), 1-Way Verified Pair Request (`FrameType` `0x0D–0x0F`, 6-digit SAS, encrypted `P2PECHO_PR1\x01` inbox, mandatory Biometric/PIN gate), dedicated lock-screen `IncomingCallActivity` (`MainActivity` no longer occludes Keyguard), and `3s`/`10s` active-call `Ping` heartbeat + explicit QUIC close + `onTaskRemoved()` swipe-away hangup (`71/71` Rust tests).
- [ ] **Desktop / CLI UI & Blind Room Hub (`talkd`):** Cross-platform desktop client and encrypted multi-party rooms.
- [ ] **Independent Cryptographic Audit:** External review of handshake transcript, nonce construction, and key zeroization.

---

## 8. Security & Threat Model

| Asset | Threat | Mitigation |
|---|---|---|
| Voice, chat & files | Quantum "Harvest Now, Decrypt Later" (HNDL) | Per-session `X25519 + ML-KEM-768 + PSK` hybrid KEX + `AES-256-GCM` + `180s` in-call rekey + `zeroize` |
| Peer identity | Classical or quantum key-forgery / MITM | Dual signature `Ed25519 + ML-DSA-65` over full handshake transcript pinned to out-of-band `ECHO1.` fingerprint |
| Voice datagrams | Replay / packet injection / bit-flipping | `AEAD` (`16B` tag) + authenticated AAD `(epoch, seq)` + 128-packet sliding anti-replay window |
| File integrity | Corrupted or tampered file transfer | `SHA-256` digest verified in `FileEnd` before committing received file |
| Local keys & state | Device extraction | Private state dir + `scrypt + AES-256-GCM` key storage; `DebugLogStore` redacts sensitive material |

**Explicit Non-Claims (MUST NOT be claimed in docs or marketing):**
- **No anonymity:** No onion routing; peer IP or `iroh` relay sees connection metadata.
- **Dual-Standby Watch linkability:** When optional Dual-Standby (`1 Active + 1 Standby`, session-only, OFF by default) is enabled, both profiles share the same device IP address and network while online, so a network observer or relay may correlate their online presence. Users requiring maximum unlinkability should switch profiles one at a time or use VPN/Tor and/or a self-hosted `iroh-relay`.
- **Opt-In Update Check metadata:** Auto-checking GitHub Releases is **OFF by default**; if explicitly enabled by the user (or checked manually), GitHub servers observe the device's IP address and request timestamp.
- **No cryptographic deniability:** Messages/handshakes are signed with `Ed25519 + ML-DSA-65`.
- **Voice length/timing metadata:** Packet sizes and timing of 20 ms voice frames are visible on the wire (unless padded).

---

## 9. Local Storage & Key Hygiene

- Identity keys (`Ed25519` + `ML-DSA-65` secret keys) and paired contacts (`ECHO1.` `psk` + `peerFingerprint`) are stored locally in `p2pecho-state` (with `0600` permissions on Unix and app-private storage on Android).
- **At-Rest Storage Encryption:** A dedicated storage key is derived via `HKDF-SHA256` from the 128-byte identity material to encrypt `contacts.json` (binary envelope prefix `P2PECHO_CT1\x01`) and per-line `chats/<peer_fp>.jsonl` entries (prefix `ENC1.`, `AES-256-GCM` bound to peer-scoped AAD).
- **Isolated Private Profiles (Virtual Crypto SIM):** The `default` profile lives in `filesDir/p2pecho-state`; additional profiles live in isolated `filesDir/p2pecho-profiles/<id>` directories with scoped `SharedPreferences`, per-profile custom `iroh-relay` configuration, and optional per-profile `identity.enc` passphrase protection.
- Ephemeral handshake secrets use `zeroize::Zeroizing` and are never written to disk or logs.
- All text is UTF-8; Thai text and emoji are covered in baseline `direct_chat_test` and `iroh_e2e_test`.

---

## 10. Relationship to Sibling Projects

| Project | Role | Relation |
|---|---|---|
| `p2pgate-rs` | Rust `iroh` QUIC + Mux + Crypto patterns | Reference & sibling crate; `p2pecho` reuses its `iroh` QUIC & `release-android` patterns |
| `p2pgate` | Node.js HyperDHT tunnel | Separate project; unmodified |
| `p2pbeam` | File sharing + Air-Drive | Separate app; `B2.`/`ECHO1.` QR UX and direct transfer patterns inspired `p2pecho` |
