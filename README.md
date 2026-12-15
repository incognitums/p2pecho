# p2pecho

<p align="center">
  <img src="docs/logo.png" alt="p2pecho logo" width="160" />
</p>

**Status: design draft (v0.3 — Rust-first Post-Quantum Hybrid pivot).** No runnable code yet. The normative document is [`docs/spec.md`](docs/spec.md).

Serverless, **Post-Quantum Hybrid** 1:1 private voice call & chat messenger built **Rust-first** over `iroh` QUIC (reusing patterns from [`p2pgate-rs`](../p2pgate-rs)):

- **Post-Quantum Hybrid E2EE from Day 1:** Every call and session uses **`X25519 + ML-KEM-768 (FIPS 203) + 256-bit PSK`** for key exchange, **`Ed25519 + ML-DSA-65 (FIPS 204)`** for identity authentication, **`AES-256-GCM`** with deterministic nonces + anti-replay sliding window, and automatic in-call **Rekey** with `zeroize`.
- **Real-Time Private Voice (20 ms Opus):** Uses **QUIC Unreliable Datagrams (RFC 9221)** to avoid TCP head-of-line blocking under packet loss, with reliable stream / Push-to-Talk fallback.
- **Rust-First Across PC, Linux/NAS, and Android (`arm64-v8a`):** Eliminates `libnode.so` from Android APK and ensures identical PQ cryptography across all platforms.
- **Zero Cloud & Familiar Pairing:** `ECHO1.` QR / pairing codes inspired by [`p2pbeam`](../p2pbeam); Phase 2 adds the `talkd` Blind Room Hub, direct `file_offer` transfers, and single-file encrypted `.p2pecho-backup` snapshots.

ภาษาไทย: แอปโทรเสียงส่วนตัวและแชทแบบ P2P ไร้คลาวด์กลาง ออกแบบด้วย **Rust-First** และเข้ารหัส **Post-Quantum Hybrid (`X25519 + ML-KEM-768 + PSK` และ `Ed25519 + ML-DSA-65`)** ตั้งแต่ต้น
- **กันดักเก็บวันนี้เพื่อถอดย้อนหลังในยุค Quantum (HNDL):** ผสานคีย์มาตรฐาน NIST FIPS 203/204 + หมุนคีย์ระหว่างสายอัตโนมัติ (Rekey) โดยไม่เพิ่มความหน่วงของเสียง
- **เสียงสด 20 ms ผ่าน QUIC Unreliable Datagrams:** ไม่ค้างแบบ TCP เวลาเน็ตมือถือมี packet loss และสลับเป็น PTT/Stream ได้เมื่อถูกบล็อก UDP
- **เบาและปลอดภัยบน Android:** รัน Native Rust โดยตรง ไม่ต้องพก `libnode.so`

- Planned license: Apache-2.0
- Not a fork or port of any other messenger (clean-room design)
