# p2ptalk — Specification (draft v0.3)

**Status:** design draft (Rust-first pivot). No runnable code yet.
**Transport Baseline:** `iroh` QUIC (reusing patterns from [`p2pgate-rs`](../p2pgate-rs)) + optional `p2pgate` fallback.
**License (planned):** Apache-2.0, same as `p2pgate`, `p2pgate-rs`, and `p2pbeam`.
**Owner:** incognitums

Keywords **MUST / SHOULD / MAY** are used as in RFC 2119.
Items tagged `[OPEN]` are unresolved design questions (see §11).
Numeric limits tagged `[PROPOSED]` are initial engineering estimates subject to prototype measurement.

---

## 1. Purpose & Positioning

A small, auditable, serverless **Post-Quantum Hybrid 1:1 Private Voice Call & Chat** application across **phones (Android `arm64-v8a`), PCs, and Linux/NAS**.

No cloud account, no central relay operated by us, and no push notification provider.

### Why Rust-First (Pivot from v0.2)
1. **Real-time Voice over Internet (20 ms Opus frames):** Classical TCP/HyperDHT reliable streams suffer from head-of-line blocking under packet loss. `iroh` QUIC natively supports **QUIC Unreliable Datagrams (RFC 9221)** alongside reliable bi-streams, allowing dropped voice packets to be skipped without stalling playback.
2. **True Post-Quantum Hybrid E2EE Everywhere (including Android):** While Node 24 (`OpenSSL 3.5+`) supports ML-KEM/ML-DSA on desktop, `nodejs-mobile` on Android lags behind and introduces GC pauses on 20 ms audio loops. A **Rust-first core** runs identical NIST FIPS 203 (`ML-KEM-768`) + FIPS 204 (`ML-DSA-65`) + `X25519`/`Ed25519` + AEAD cryptography on Windows, Linux, and Android (`arm64-v8a`), eliminates `libnode.so` from the APK, and keeps APK size small.
3. **Why a separate app (not a tab in `p2pbeam`):** `p2pbeam` stays focused on files / Air-Drive with a stable surface; `p2ptalk` owns real-time audio pipelines, PQ-hybrid session ratcheting/rekeying, and room/call state.

---

## 2. Goals / Non-goals

### Goals
1. **Post-Quantum Hybrid E2EE from Day 1:** Every call and session uses **Hybrid Key Exchange (`X25519 + ML-KEM-768 + 256-bit PSK`)** and **Hybrid Signatures (`Ed25519 + ML-DSA-65`)** using standard NIST FIPS 203/204 + standard 256-bit AEAD primitives (never custom/rolled cryptography).
2. **Low-latency Private Voice Calls:** 20 ms Opus frames over QUIC Unreliable Datagrams (with reliable stream / Push-to-Talk fallback when UDP datagrams are blocked).
3. **Zero Cloud Dependency:** Direct P2P / LAN connections via `iroh` QUIC (self-hosted or standard public `iroh` discovery/relay only for NAT traversal; zero plaintext or room keys ever leave member devices).
4. **Transparent & Auditable:** Every layer (PQ handshake, framing, audio pipeline, storage) is code we own and can inspect.
5. **Familiar Pairing UX:** Compact `TALK1.` code / QR onboarding matching `p2pbeam`'s `B2.` ergonomics.
6. **Minimal Dependencies & Loopback-Only Local APIs:** Local web/control UIs MUST bind only to `127.0.0.1`.

### Non-goals (v0.x)
- Wallets, payments, identity attestations (Nostr/PGP/DID), mini-app stores, bots/AI agents.
- Video calls, iOS, or public discovery directories / open federation.
- Third-party cloud OAuth / login flows inside the app (e.g., no embedded Google Sign-In).
- Custom cryptographic primitives (all crypto MUST use audited standard crates).
- Onion routing / network-layer anonymity (explicitly non-claimed in §9).

---

## 3. Architecture (Two-Layer Defense-in-Depth)

```
  Peer A (Android / PC)                               Peer B (Android / PC)
 ┌──────────────────────────┐                       ┌──────────────────────────┐
 │ UI / Audio (Opus 20ms)   │                       │ UI / Audio (Opus 20ms)   │
 │ Layer 2: PQ-Hybrid E2EE  │                       │ Layer 2: PQ-Hybrid E2EE  │
 │  - X25519 + ML-KEM-768   │                       │  - X25519 + ML-KEM-768   │
 │  - Ed25519 + ML-DSA-65   │                       │  - Ed25519 + ML-DSA-65   │
 │  - AES-256-GCM / Rekey   │                       │  - AES-256-GCM / Rekey   │
 │ Layer 1: iroh QUIC       │                       │ Layer 1: iroh QUIC       │
 │  - Datagrams (Voice)     │◄══ Direct P2P / LAN ═►│  - Datagrams (Voice)     │
 │  - Bi-Stream (Control)   │   (or iroh Relay)     │  - Bi-Stream (Control)   │
 └──────────────────────────┘                       └──────────────────────────┘
```

### 3.1 Layer 1 — Transport (`iroh` QUIC)
- **QUIC Reliable Bi-Stream (ALPN `p2ptalk/1`):** Carries the PQ-Hybrid Handshake, call signaling (`RING`, `ACCEPT`, `HANGUP`, `REKEY`), in-call encrypted text messages, and **stream/PTT voice fallback** when QUIC datagrams are unavailable.
- **QUIC Unreliable Datagrams (RFC 9221):** Carries encrypted 20 ms Opus voice frames (no TCP head-of-line blocking).
- **Loopback-Only Control:** Any local Web UI or IPC bridge MUST bind exclusively to `127.0.0.1`.

### 3.2 Layer 2 — Post-Quantum Hybrid E2EE
Even if a future quantum adversary breaks the underlying QUIC/TLS 1.3 transport (`X25519`), all application payloads remain protected by Layer 2:

1. **Out-of-Band Pairing (`TALK1.` / QR):**
   - Contains: `v` (protocol version), `psk` (256-bit random pre-shared key), `peerFingerprint` (SHA-256 of `Ed25519Pub || MlDsa65Pub`), `irohEndpointId`, and optional `directAddr` (LAN hint) + display `name`.
   - `psk` never traverses the network in plaintext.
2. **Per-Call / Per-Session Hybrid Key Exchange:**
   - Initiator generates fresh ephemeral **`X25519`** keypair + fresh ephemeral **`ML-KEM-768`** (FIPS 203; optional `ML-KEM-1024` profile) encapsulation keypair.
   - Responder encapsulates against Initiator's `ML-KEM-768` public key + computes `X25519` ECDH.
   - Both sides derive directional 256-bit traffic keys:
     ```
     master_secret = HKDF-SHA256(
       ikm  = x25519_ss || ml_kem_ss || psk,
       salt = "p2ptalk-pq-v1",
       info = transcript_hash   // SHA-256 of full handshake messages
     )
     (tx_key, rx_key) = HKDF-Expand(master_secret, "dir-a->b" | "dir-b->a", 32)
     ```
3. **Hybrid Identity Authentication (Anti-MITM):**
   - Both peers sign `transcript_hash` using **both `Ed25519` and `ML-DSA-65` (FIPS 204)**.
   - Handshake MUST fail immediately if either signature fails verification or does not match the pinned `peerFingerprint`.
4. **AEAD Media & Message Encryption + Anti-Replay:**
   - Cipher: **`AES-256-GCM`** (or `ChaCha20-Poly1305` — 256-bit key, quantum-resistant against Grover's algorithm).
   - **Deterministic 96-bit (`12B`) Nonce:** `[4B: direction (1B) || rekey_epoch (3B)][8B: monotonic packet_seq]`. Nonce reuse MUST be impossible by construction; reaching `u64::MAX` or epoch overflow forces rekey/close.
   - **Sliding Anti-Replay Window (Datagrams):** Voice datagrams carry unencrypted `epoch (3B) + seq (8B)` as AAD alongside `ciphertext + 16B tag`, checked against a **128-packet sliding replay window** before decryption/playback.
5. **Forward Secrecy & In-Call Rekey:**
   - Ephemeral `X25519` and `ML-KEM` secret keys MUST be **zeroized from RAM** (`zeroize` crate) immediately after deriving `tx_key`/`rx_key`.
   - Automatic in-call **Rekey every 2–5 minutes** `[PROPOSED]` (fresh ephemeral `X25519 + ML-KEM-768` exchange over the control stream), zeroizing previous traffic keys after grace window.

---

## 4. Wire Framing (Control Stream & Voice Datagrams)

### 4.1 Control Bi-Stream Framing
```
frame := [len: uint32 BE][type: uint8][payload]      max frame size = 1 MiB [PROPOSED]
```

| type | name | direction | payload |
|-----:|------|-----------|---------|
| 0x01 | `HS_INIT` | I → R | `v`, ephemeral `X25519_pk`, `ML-KEM-768_ek`, `client_nonce`, hybrid identity cert + sig |
| 0x02 | `HS_RESP` | R → I | `v`, ephemeral `X25519_pk`, `ML-KEM-768_ct`, `server_nonce`, hybrid identity cert + sig |
| 0x03 | `CALL_CTRL` | I ↔ R | Encrypted `{kind: RING | ACCEPT | REJECT | HANGUP | MUTE}` |
| 0x04 | `CHAT_MSG` | I ↔ R | Encrypted UTF-8 `{id, ts, kind: text | file_offer, body}` |
| 0x05 | `REKEY_INIT` / `RESP` | I ↔ R | Encrypted fresh ephemeral `X25519 + ML-KEM-768` exchange |
| 0x06 | `VOICE_STREAM` | I ↔ R | Encrypted Opus frame (fallback when QUIC datagrams unavailable) |
| 0x20 | `PING` / `PONG` | I ↔ R | Keep-alive / RTT probe |

### 4.2 Voice Datagram Format (QUIC Unreliable Datagram)
```
[magic/ver: 1B (0x54)][epoch: 3B BE][seq: 8B BE][ciphertext + 16B AEAD tag]
AAD = magic/ver || epoch || seq  (12 bytes, authenticated, never forged)
```

---

## 5. Voice Pipeline (Phase 1)

- **Codec:** **Opus**, `20 ms` frame duration (`48 kHz` or `16 kHz` wideband `[PROPOSED]`), CBR/VBR ~`24–32 kbps`.
- **Jitter Buffer:** Adaptive jitter buffer (`40–120 ms` target `[PROPOSED]`) absorbing 4G/Wi-Fi packet jitter and out-of-order datagrams using `seq`.
- **Audio Hardware:**
  - Desktop (Windows/Linux): OS audio backend (e.g., `cpal`) + optional AEC/NS.
  - Android (`arm64-v8a`): `Oboe` / `AudioRecord` + `AudioTrack` with hardware `AcousticEchoCanceler` & `NoiseSuppressor` enabled.
- **Degraded Network Fallback:** If QUIC datagrams are dropped/blocked or RTT spikes severely, client MAY switch seamlessly to `VOICE_STREAM` (reliable stream) or **Push-to-Talk (PTT)** mode.

---

## 6. Direct File Offers & Future Blind Room Hub (Phase 2)

1. **In-Call `file_offer` (Phase 1–2):** Reuses `p2pbeam` direct transfer pattern (encrypted pointer `{fileId, name, size, sha256, routeInfo, expiresAt}` sent over `CHAT_MSG`, direct P2P download with `SHA-256` verification).
2. **Blind Room Hub `talkd` & Group Chat (Phase 2 — preserved from v0.2):**
   - For asynchronous group chat / offline buffering, `talkd` stores **only encrypted envelopes** in append-only JSONL (`room-<roomId>.jsonl`) + in-memory `hubSeq -> byteOffset` index, upgraded to use the Rust PQ-Hybrid core.
   - Single-file encrypted snapshot backups (`.p2ptalk-backup` via `scrypt + AES-256-GCM`, Android SAF `ACTION_CREATE_DOCUMENT`, device private keys excluded from backups).

---

## 7. Phases & Acceptance Criteria

### Phase 0 — Rust PQ-Hybrid Crypto & QUIC Prototype (Current Target)
- [ ] Initialize Rust crate (`Cargo.toml` + `src/pq_crypto.rs`, `src/wire.rs`, `src/transport.rs`).
- [ ] Implement `X25519 + ML-KEM-768 + PSK` hybrid KEX, `Ed25519 + ML-DSA-65` hybrid signatures, `AES-256-GCM` deterministic nonce + 128-packet anti-replay window, `zeroize`, and in-call `REKEY`.
- [ ] E2E test over real `iroh` QUIC (bi-stream + unreliable datagrams) exchanging handshake, encrypted Thai UTF-8 `CHAT_MSG`, dummy 20 ms voice datagrams, and mid-call `REKEY`.
- [ ] Mandatory negative security tests: wrong `PSK`, tampered handshake transcript, forged `Ed25519` or `ML-DSA-65` signature, replayed voice datagram, out-of-window datagram, and nonce-epoch monotonic enforcement.

### Phase 1 — 1:1 Private Voice Call MVP (PC + Android `arm64-v8a`)
- [ ] `TALK1.` QR pairing & local identity store (encrypted at rest).
- [ ] Live 20 ms Opus voice call pipeline (Desktop `cpal` + Android `AudioRecord`/`AudioTrack` + jitter buffer + PTT/stream fallback).
- [ ] In-call encrypted text chat + call route badge (`DIRECT` / `RELAY` + RTT) + Foreground Service keep-alive on Android.
- [ ] Cross-compile `aarch64-linux-android` / `arm64-v8a` native `.so` with clean FFI boundary (no `libnode.so`).

### Phase 2 — Blind Room Hub (`talkd`), Group Chat & Backup
- [ ] `talkd` blind hub (permanent + temporary TTL rooms, JSONL + offset index, `sinceSeq` catch-up).
- [ ] Group room `roomKey` + Epoch rotation, embedded voice notes, direct `file_offer`, and `.p2ptalk-backup` (Android SAF).

---

## 8. Security & Threat Model

| Asset | Threat | Mitigation |
|---|---|---|
| Voice & chat plaintext | Quantum "Harvest Now, Decrypt Later" (HNDL) | Per-call `X25519 + ML-KEM-768 + PSK` hybrid KEX + `AES-256-GCM` (256-bit) + 2–5 min in-call rekey + `zeroize` |
| Caller identity | Classical or quantum key-forgery / MITM | Dual signature `Ed25519 + ML-DSA-65` over full handshake transcript pinned to out-of-band `TALK1.` fingerprint |
| Voice datagrams | Replay / packet injection / bit-flipping | `AEAD` (`16B` tag) + authenticated AAD `(epoch, seq)` + 128-packet sliding anti-replay window |
| Stolen device | Local key/history extraction | Android Keystore / `scrypt + AES-256-GCM` at-rest encryption + BiometricPrompt app lock |
| Supply chain | Tampered release | `SHA256SUMS.txt`, signed Git tags, minimal audited Rust dependencies |

**Explicit Non-Claims (MUST NOT be claimed in docs or marketing):**
- **No anonymity:** No onion routing; peer IP or `iroh` relay sees connection metadata.
- **No cryptographic deniability:** Messages/handshakes are signed with `Ed25519 + ML-DSA-65`.
- **Voice length/timing metadata:** Packet sizes and timing of 20 ms voice frames are visible on the wire (unless padded).

---

## 9. Local Storage & Key Hygiene

- Identity keys (`Ed25519` + `ML-DSA-65` secret keys) and paired contacts (`TALK1.` `psk` + `peerFingerprint`) MUST be stored with `0600` permissions on Unix and Android Keystore-wrapped on Android.
- Ephemeral handshake secrets MUST use `zeroize::Zeroizing` and never be written to disk or logs.
- All text is UTF-8; Thai text MUST be included in baseline `CHAT_MSG` and pairing-name tests.

---

## 10. Relationship to Sibling Projects

| Project | Role | Relation |
|---|---|---|
| `p2pgate-rs` | Rust `iroh` QUIC + Mux + Crypto patterns | Reference & sibling crate (`Apache-2.0`); `p2ptalk` reuses its `iroh` QUIC & `release-android` patterns |
| `p2pgate` | Node.js HyperDHT tunnel (`v1.16.0`) | Optional fallback only; unmodified |
| `p2pbeam` | File sharing + Air-Drive | Separate app; `B2.`/`TALK1.` QR UX and direct `file_offer` patterns reused |

---

## 11. Open Questions

1. `[OPEN-1]` Rust PQ crate selection for `ML-KEM-768` & `ML-DSA-65`: evaluate `ml-kem` + `ml-dsa` (RustCrypto, pure Rust, cross-compiles cleanly to `aarch64-linux-android` / `musl`) vs `aws-lc-rs` (requires CMake/NASM on Windows CI). **Pure-Rust RustCrypto is strongly preferred** for zero-friction cross-compilation.
2. `[OPEN-2]` Opus library on Android & Windows: `audiopus` / `opus` (C `libopus` via `cc` + NDK) vs Android `MediaCodec` (`audio/opus` built-in since API 29, or pure-Rust/static `libopus` for uniform `minSdk 26` support).
3. `[OPEN-3]` Android FFI boundary: hand-written thin `jni` crate interface (zero extra build complexity, matches `p2pbeam` native style) vs `uniffi`.
