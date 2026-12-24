//! Deterministic adversarial fuzz & parser-hardening tests covering all untrusted input boundaries
//! in `p2pecho`: wire framing, `ECHO1.` pairing decode, PQ-Hybrid crypto decoders & replay window,
//! `.p2pecho-backup` & `contacts.json`, `chats/*.jsonl` & `sanitize_filename`, and Opus/JitterBuffer.

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use p2pecho::call::CallControl;
use p2pecho::pq_crypto::{HsInitMessage, HsRespMessage};
use p2pecho::wire::{
    read_frame, DirectAckPayload, DirectTextPayload, FileEndPayload, FileStartPayload, FrameType,
    WireError, MAX_FRAME_BYTES,
};
use p2pecho::{
    append_record_with_key, export_encrypted_backup, import_encrypted_backup, load_history_with_key,
    sanitize_filename, ChatRecord, ContactStore, HybridSignature, IdentityKeypair,
    IdentityPublicKey, JitterBuffer, OpusVoiceCodec, PairingBundle, PqHandshakeInitiator,
    PqHandshakeResponder, RekeyInitMessage, RekeyRespMessage, ReplayWindow, StoredIdentity,
    VoiceCodec, DEFAULT_FRAME_SAMPLES, DEFAULT_MAX_CAPACITY, DEFAULT_TARGET_DELAY_FRAMES,
    VOICE_DATAGRAM_MAGIC,
};
use std::fs;
use std::path::PathBuf;
use tokio::io::BufReader;

/// Deterministic SplitMix64 PRNG so every adversarial fuzz run is 100% reproducible without external crates.
struct SplitMix64(u64);

impl SplitMix64 {
    fn new(seed: u64) -> Self {
        Self(seed)
    }

    fn next_u64(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        z ^ (z >> 31)
    }

    fn next_usize(&mut self, upper_exclusive: usize) -> usize {
        if upper_exclusive == 0 {
            return 0;
        }
        (self.next_u64() as usize) % upper_exclusive
    }

    fn next_bytes(&mut self, len: usize) -> Vec<u8> {
        let mut out = Vec::with_capacity(len);
        while out.len() < len {
            let chunk = self.next_u64().to_le_bytes();
            let take = (len - out.len()).min(8);
            out.extend_from_slice(&chunk[..take]);
        }
        out
    }

    fn next_random_bytes(&mut self, max_exclusive: usize) -> Vec<u8> {
        let len = self.next_usize(max_exclusive);
        self.next_bytes(len)
    }

    fn next_lossy_string(&mut self, max_len: usize) -> String {
        let len = self.next_usize(max_len + 1);
        let bytes = self.next_bytes(len);
        String::from_utf8_lossy(&bytes).into_owned()
    }
}

struct TempDirGuard(PathBuf);

impl TempDirGuard {
    fn new(tag: &str) -> Self {
        let mut rnd = [0u8; 8];
        getrandom::fill(&mut rnd).expect("rng");
        let dir = std::env::temp_dir().join(format!("p2pecho_fuzz_{}_{}", tag, hex::encode(rnd)));
        fs::create_dir_all(&dir).expect("create temp fuzz dir");
        Self(dir)
    }
}

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[tokio::test]
async fn fuzz_wire_read_frame_and_json_payloads() {
    // Clean EOF on empty stream
    let empty: &[u8] = &[];
    let mut reader = BufReader::new(empty);
    assert!(matches!(read_frame(&mut reader).await, Err(WireError::CleanEof)));

    // Truncated 1..=3 byte length headers
    for n in 1..=3 {
        let hdr = vec![0x00u8; n];
        let mut r = BufReader::new(hdr.as_slice());
        assert!(matches!(read_frame(&mut r).await, Err(WireError::UnexpectedEof)));
    }

    // Zero-length frame header
    let zero_len = 0u32.to_be_bytes();
    let mut r_zero = BufReader::new(zero_len.as_slice());
    assert!(matches!(
        read_frame(&mut r_zero).await,
        Err(WireError::ZeroLengthFrame)
    ));

    // Oversized frame headers (MAX_FRAME_BYTES + 1 and u32::MAX) must reject immediately without OOM
    for bad_len in [(MAX_FRAME_BYTES + 1) as u32, u32::MAX] {
        let hdr = bad_len.to_be_bytes();
        let mut r_big = BufReader::new(hdr.as_slice());
        assert!(matches!(
            read_frame(&mut r_big).await,
            Err(WireError::FrameTooLarge { .. })
        ));
    }

    // Exhaustive FrameType byte check
    for b in 0u8..=u8::MAX {
        let is_known = matches!(b, 0x01..=0x0F | 0x20..=0x21);
        assert_eq!(FrameType::from_u8(b).is_ok(), is_known);
        if !is_known {
            let mut packet = Vec::from(1u32.to_be_bytes());
            packet.push(b);
            let mut r = BufReader::new(packet.as_slice());
            assert!(matches!(
                read_frame(&mut r).await,
                Err(WireError::UnknownFrameType(got)) if got == b
            ));
        }
    }

    // Truncated payload (declares 50 bytes, only 5 supplied)
    let mut truncated = Vec::from(50u32.to_be_bytes());
    truncated.extend_from_slice(&[FrameType::DirectText.as_u8(), 1, 2, 3, 4]);
    let mut r_trunc = BufReader::new(truncated.as_slice());
    assert!(matches!(read_frame(&mut r_trunc).await, Err(WireError::UnexpectedEof)));

    // 1,000 arbitrary fuzzed byte streams (including valid small-header shapes)
    let mut rng = SplitMix64::new(0x5032_5045_4348_0001);
    for i in 0..1_000 {
        let mut stream = if i % 4 == 0 {
            let body_len = 1 + rng.next_usize(128);
            let mut v = Vec::with_capacity(4 + rng.next_usize(140));
            v.extend_from_slice(&(body_len as u32).to_be_bytes());
            let tail = rng.next_usize(140);
            v.extend_from_slice(&rng.next_bytes(tail));
            v
        } else {
            let len = rng.next_usize(512);
            rng.next_bytes(len)
        };
        let mut r = BufReader::new(stream.as_slice());
        let _ = read_frame(&mut r).await;
        stream.clear();
    }

    // 500 fuzzed JSON slices against all untrusted wire payload structs
    for _ in 0..500 {
        let len = rng.next_usize(512);
        let bytes = rng.next_bytes(len);
        let _ = CallControl::decode(&bytes);
        let _ = serde_json::from_slice::<DirectTextPayload>(&bytes);
        let _ = serde_json::from_slice::<FileStartPayload>(&bytes);
        let _ = serde_json::from_slice::<FileEndPayload>(&bytes);
        let _ = serde_json::from_slice::<DirectAckPayload>(&bytes);
    }
}

#[test]
fn fuzz_pairing_echo1_decode() {
    let ep_sk = iroh::SecretKey::from_bytes(&[7u8; 32]);
    let valid_bundle = PairingBundle::new(
        [1u8; 32],
        [2u8; 32],
        *ep_sk.public().as_bytes(),
        Some("127.0.0.1:4433".to_string()),
        "Alice-ทดสอบ",
    );
    let encoded = valid_bundle.encode().expect("encode valid bundle");
    assert_eq!(
        PairingBundle::decode(&encoded).expect("decode valid bundle"),
        valid_bundle
    );

    // Every prefix truncation must fail safely (never panic)
    for cut in 0..encoded.len() {
        let _ = PairingBundle::decode(&encoded[..cut]);
    }

    // Single-char mutations across every byte of the payload must never panic
    let bytes = encoded.as_bytes();
    for idx in 0..bytes.len() {
        let mut mutated = bytes.to_vec();
        mutated[idx] = if mutated[idx] == b'A' { b'B' } else { b'A' };
        if let Ok(s) = std::str::from_utf8(&mutated) {
            let res = PairingBundle::decode(s);
            if idx < 6 {
                assert!(res.is_err(), "corrupted ECHO1. prefix at {} should fail", idx);
            }
        }
    }

    // Decode version != 1 rejection
    let mut bad_ver_raw = URL_SAFE_NO_PAD
        .decode(encoded.strip_prefix("ECHO1.").expect("prefix"))
        .expect("b64");
    bad_ver_raw[0] = 2;
    let bad_ver = format!("ECHO1.{}", URL_SAFE_NO_PAD.encode(&bad_ver_raw));
    assert!(PairingBundle::decode(&bad_ver).is_err());

    // 1,500 random/malformed/oversized (up to 16 KiB) ECHO1. inputs
    let mut rng = SplitMix64::new(0x5032_5045_4348_0002);
    for i in 0..1_500 {
        let max_len = if i % 50 == 0 { 16 * 1024 } else { 512 };
        let len = rng.next_usize(max_len);
        let candidate = if i % 2 == 0 {
            format!("ECHO1.{}", URL_SAFE_NO_PAD.encode(rng.next_bytes(len)))
        } else {
            rng.next_lossy_string(max_len)
        };
        let _ = PairingBundle::decode(&candidate);
    }
}

#[test]
fn fuzz_pq_crypto_decoders_and_cipher() {
    let mut rng = SplitMix64::new(0x5032_5045_4348_0003);
    let init_id = IdentityKeypair::from_seeds([0x11u8; 32], [0x22u8; 32]);
    let resp_id = IdentityKeypair::from_seeds([0x33u8; 32], [0x44u8; 32]);
    let psk = [0x55u8; 32];

    let initiator = PqHandshakeInitiator::new(
        IdentityKeypair::from_seeds([0x11u8; 32], [0x22u8; 32]),
        resp_id.fingerprint(),
        psk,
    )
    .expect("hs init");
    let hs_init_bytes = initiator.init_message().encode();

    let responder = PqHandshakeResponder::new(
        IdentityKeypair::from_seeds([0x33u8; 32], [0x44u8; 32]),
        init_id.fingerprint(),
        psk,
    );
    let (hs_resp_msg, mut resp_cipher) = responder
        .respond(initiator.init_message())
        .expect("hs resp");
    let hs_resp_bytes = hs_resp_msg.encode();

    let mut init_cipher = initiator.finish(&hs_resp_msg).expect("hs finish");

    // Rekey messages for structural mutation tests
    let (rekey_state, rekey_init_msg) = init_cipher.begin_rekey(&init_id).expect("begin_rekey");
    let rekey_init_bytes = rekey_init_msg.encode();
    let rekey_resp_msg = resp_cipher
        .respond_rekey(&resp_id, &init_id.public_key(), &rekey_init_msg)
        .expect("respond_rekey");
    let rekey_resp_bytes = rekey_resp_msg.encode();
    init_cipher
        .finish_rekey(rekey_state, &resp_id.public_key(), &rekey_resp_msg)
        .expect("finish_rekey");

    let pk_bytes = init_id.public_key().to_bytes();
    let sig_bytes = init_id.sign_transcript(b"fuzz-transcript").to_bytes();

    // Random + truncated + bit-flipped mutations of all 6 PQ wire decoders (500 rounds)
    for i in 0..500 {
        let len = if i % 20 == 0 { 8192 } else { rng.next_usize(512) };
        let noise = rng.next_bytes(len);
        let _ = IdentityPublicKey::from_bytes(&noise);
        let _ = HybridSignature::from_bytes(&noise);
        let _ = HsInitMessage::decode(&noise);
        let _ = HsRespMessage::decode(&noise);
        let _ = RekeyInitMessage::decode(&noise);
        let _ = RekeyRespMessage::decode(&noise);

        // Mutate a byte of each real serialized message (40 rounds in unoptimized debug mode)
        if i < 40 {
            for orig in [
                &pk_bytes,
                &sig_bytes,
                &hs_init_bytes,
                &hs_resp_bytes,
                &rekey_init_bytes,
                &rekey_resp_bytes,
            ] {
                let mut flipped = orig.clone();
                let pos = rng.next_usize(flipped.len());
                flipped[pos] ^= 1u8 << rng.next_usize(8);
                let _ = IdentityPublicKey::from_bytes(&flipped);
                let _ = HybridSignature::from_bytes(&flipped);
                let _ = HsInitMessage::decode(&flipped);
                let _ = HsRespMessage::decode(&flipped);
                let _ = RekeyInitMessage::decode(&flipped);
                let _ = RekeyRespMessage::decode(&flipped);
            }
        }
    }

    // Valid cipher pair bombarded with 1,000 adversarial stream & voice packets
    let valid_stream = init_cipher
        .encrypt_stream_payload(FrameType::DirectText.as_u8(), b"hello")
        .expect("encrypt stream");
    let valid_voice = init_cipher
        .encrypt_voice_datagram(&[0xAAu8; 48])
        .expect("encrypt voice");

    for i in 0..1_000 {
        let pkt = match i % 5 {
            0 => rng.next_random_bytes(2048),
            1 => {
                let cut = rng.next_usize(valid_stream.len());
                valid_stream[..cut].to_vec()
            }
            2 => {
                let mut m = valid_stream.clone();
                let pos = rng.next_usize(m.len());
                m[pos] ^= 1u8 << rng.next_usize(8);
                m
            }
            3 => {
                let mut m = valid_voice.clone();
                m[0] = if i % 10 == 3 { VOICE_DATAGRAM_MAGIC ^ 0x01 } else { VOICE_DATAGRAM_MAGIC };
                let pos = rng.next_usize(m.len());
                m[pos] ^= 1u8 << rng.next_usize(8);
                m
            }
            _ => {
                // Wrong epoch header (epoch = 999)
                let mut m = valid_voice.clone();
                m[1] = 0x00;
                m[2] = 0x03;
                m[3] = 0xE7;
                m
            }
        };
        assert!(resp_cipher.decrypt_stream_payload(FrameType::DirectText.as_u8(), &pkt).is_err());
        assert!(resp_cipher.decrypt_voice_datagram(&pkt).is_err());
    }

    // ReplayWindow boundary & extreme u64 stress tests
    let mut win = ReplayWindow::new(1);
    assert!(win.check(2, 0).is_err()); // Wrong epoch
    assert!(win.commit(1, 0).is_ok());
    assert!(win.commit(1, 0).is_err()); // Duplicate 0
    assert!(win.commit(1, 127).is_ok());
    assert!(win.commit(1, 1).is_ok()); // Exactly 126 behind highest=127 (valid)
    assert!(win.commit(1, 128).is_ok());
    assert!(win.commit(1, 0).is_err()); // 128 behind highest=128 (ReplayTooOld)
    assert!(win.commit(1, 129).is_ok());
    assert!(win.commit(1, 1).is_err()); // 128 behind highest=129 (ReplayTooOld)
    assert!(win.commit(1, u64::MAX - 2).is_ok());
    assert!(win.commit(1, u64::MAX).is_ok());
    assert!(win.commit(1, u64::MAX - 1).is_ok()); // Reordered unseen seq within 128 of u64::MAX
    assert!(win.commit(1, u64::MAX - 2).is_err()); // Duplicate u64::MAX - 2
    assert!(win.commit(1, u64::MAX).is_err()); // Duplicate u64::MAX
}

#[test]
fn fuzz_storage_backup_and_contacts() {
    let src_dir = TempDirGuard::new("bak_src");
    let dst_dir = TempDirGuard::new("bak_dst");

    let id = StoredIdentity::generate("BackupFuzzUser").expect("gen identity");
    id.save_to_state_dir(&src_dir.0, None).expect("save identity");
    let skey = id.derive_storage_key();

    // Perform a single real encrypted backup export, then mutate each field & fuzz 500 adversarial blobs
    let (valid_bak, _summary) =
        export_encrypted_backup(&src_dir.0, &id, "fuzzed-pass-9876", false).expect("export backup");

    // 8 targeted byte-flips across magic, version, log_n, r, p, salt, nonce, and ciphertext/tag
    for &pos in &[0usize, 11, 12, 16, 20, 25, 40, valid_bak.len() - 1] {
        let mut flipped = valid_bak.clone();
        flipped[pos] ^= 0xFF;
        // Keep flipped log_n within fast bounds if 0xFF happens to land <= 20
        if pos == 12 && flipped[12] > 14 && flipped[12] <= 20 {
            flipped[12] = 21;
        }
        assert!(
            import_encrypted_backup(&dst_dir.0, &flipped, "fuzzed-pass-9876").is_err(),
            "flipped backup byte at {} must be rejected",
            pos
        );
    }

    let mut rng = SplitMix64::new(0x5032_5045_4348_0004);
    for i in 0..500 {
        let mut blob = match i % 5 {
            0 => Vec::new(), // empty
            1 => rng.next_random_bytes(49), // truncated header
            2 => {
                // DoS KDF parameter header values (must fail instantly on bounds checks)
                let mut b = valid_bak.clone();
                let bad_log_n = 21 + (rng.next_usize(10) as u8);
                let bad_r = 33 + (rng.next_usize(32) as u32);
                let bad_p = 17 + (rng.next_usize(16) as u32);
                b[12] = bad_log_n;
                b[13..17].copy_from_slice(&bad_r.to_be_bytes());
                b[17..21].copy_from_slice(&bad_p.to_be_bytes());
                b
            }
            3 => {
                // Arbitrary non-magic 49..=2048B blob
                let len = 49 + rng.next_usize(2000);
                rng.next_bytes(len)
            }
            _ => {
                // Valid magic + fast-bounded KDF params + random salt/nonce/ciphertext
                let len = 49 + rng.next_usize(2000);
                let mut b = rng.next_bytes(len);
                b[..12].copy_from_slice(b"P2PECHO_BAK\x01");
                b[12] = 10;
                b[13..17].copy_from_slice(&1u32.to_be_bytes());
                b[17..21].copy_from_slice(&1u32.to_be_bytes());
                b
            }
        };
        let res = import_encrypted_backup(&dst_dir.0, &blob, "fuzzed-pass-9876");
        assert!(res.is_err(), "adversarial backup case {} must be rejected", i);
        blob.clear();
    }

    // Corrupted / truncated P2PECHO_CT1\x01 contacts.json must fail cleanly with zero panics
    let ct_store = ContactStore::from_state_dir_with_key(&dst_dir.0, *skey);
    ct_store.replace_all(&[]).expect("write empty encrypted contacts");
    let valid_ct = fs::read(dst_dir.0.join("contacts.json")).expect("read encrypted contacts");

    // Empty 0-byte file behaves safely as empty; corrupted / truncated P2PECHO_CT1\x01 must error
    fs::write(dst_dir.0.join("contacts.json"), []).expect("write 0B contacts");
    assert!(ct_store.list().expect("0B contacts treated as empty").is_empty());

    for case in 1..50usize {
        let bad = if case < 24 {
            valid_ct[..case.min(valid_ct.len())].to_vec()
        } else if case < 40 {
            let mut b = valid_ct.clone();
            let pos = rng.next_usize(b.len());
            b[pos] ^= 0x5A;
            b
        } else {
            let mut b = b"P2PECHO_CT1\x01".to_vec();
            b.extend_from_slice(&rng.next_random_bytes(64));
            b
        };
        fs::write(dst_dir.0.join("contacts.json"), bad).expect("write corrupt contacts");
        assert!(ct_store.list().is_err(), "corrupt encrypted contacts case {} must error", case);
    }
}

#[test]
fn fuzz_chat_store_and_sanitize_filename() {
    let hostile_names = [
        "",
        ".",
        "..",
        "...",
        "../../etc/passwd",
        "..\\..\\Windows\\System32\\cmd.exe",
        "a\0b.txt",
        "C:\\evil.exe",
        "\u{202E}txt.exe",
        " \t\r\n ",
        "สวัสดี/../ทดสอบ.jpg",
    ];
    let long_name = "x".repeat(10_000);

    let check_safe_filename = |raw: &str| {
        let safe = sanitize_filename(raw);
        assert!(!safe.is_empty(), "sanitized name must never be empty for {:?}", raw);
        assert!(safe.len() <= 255, "sanitized name byte len > 255: {}", safe.len());
        assert!(!safe.contains('/'), "sanitized name contains '/': {:?}", safe);
        assert!(!safe.contains('\\'), "sanitized name contains '\\': {:?}", safe);
        assert!(!safe.contains('\0'), "sanitized name contains NUL: {:?}", safe);
        assert!(!safe.contains(".."), "sanitized name contains '..': {:?}", safe);
        assert_ne!(safe, ".");
        assert_ne!(safe, "..");
    };

    for h in hostile_names {
        check_safe_filename(h);
    }
    check_safe_filename(&long_name);

    let mut rng = SplitMix64::new(0x5032_5045_4348_0005);
    for _ in 0..500 {
        let s = rng.next_lossy_string(600);
        check_safe_filename(&s);
    }

    // Tampered ENC1. chat lines, bad base64, short nonce, flipped tag, wrong key, cross-peer AAD swap
    let dir = TempDirGuard::new("chat_fuzz");
    let peer_a = "aaaa1111bbbb2222cccc3333dddd4444eeee5555ffff66667777888899990000";
    let peer_b = "1111aaaa2222bbbb3333cccc4444dddd5555eeee6666ffff0000999988887777";
    let key_a = [0x11u8; 32];
    let key_b = [0x22u8; 32];

    let rec = ChatRecord {
        id: "msg-1".to_string(),
        peer_fingerprint: peer_a.to_string(),
        direction: "out".to_string(),
        kind: "text".to_string(),
        text: Some("ลับเฉพาะ".to_string()),
        file_name: None,
        file_path: None,
        file_size: None,
        sha256: None,
        ts: 1_700_000_000,
        status: "sent".to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    };
    append_record_with_key(&dir.0, &rec, Some(&key_a)).expect("append valid enc line");
    let valid_line = fs::read_to_string(dir.0.join("chats").join(format!("{}.jsonl", peer_a)))
        .expect("read valid enc line");

    // Wrong key must reject
    assert!(load_history_with_key(&dir.0, peer_a, 0, Some(&key_b)).is_err());

    // Cross-peer AAD swap must reject
    fs::write(
        dir.0.join("chats").join(format!("{}.jsonl", peer_b)),
        &valid_line,
    )
    .expect("write swapped peer file");
    assert!(load_history_with_key(&dir.0, peer_b, 0, Some(&key_a)).is_err());

    // Malformed / truncated / tampered ENC1. lines must reject without panic
    let valid_b64 = valid_line.trim().strip_prefix("ENC1.").expect("ENC1 prefix");
    let mut raw_enc = URL_SAFE_NO_PAD.decode(valid_b64).expect("decode ENC1 b64");
    *raw_enc.last_mut().expect("non-empty") ^= 0x01;
    let tampered_tag_line = format!("ENC1.{}\n", URL_SAFE_NO_PAD.encode(&raw_enc));

    let hostile_lines = [
        "ENC1.not!!valid@@b64\n",
        "ENC1.AAAA\n", // short (< 12B nonce + 16B tag)
        "ENC1.\n",
        &tampered_tag_line,
        "{not_json_either}\n",
    ];
    for (idx, line) in hostile_lines.iter().enumerate() {
        fs::write(dir.0.join("chats").join(format!("{}.jsonl", peer_a)), line)
            .expect("write hostile line");
        assert!(
            load_history_with_key(&dir.0, peer_a, 0, Some(&key_a)).is_err(),
            "hostile chat line {} must error safely",
            idx
        );
    }
}

#[test]
fn fuzz_jitter_buffer_and_opus_codec() {
    let mut rng = SplitMix64::new(0x5032_5045_4348_0006);
    let mut opus = OpusVoiceCodec::new().expect("init OpusVoiceCodec");

    // Verify encode/decode baseline produces exact 320 samples (20 ms @ 16 kHz)
    let silent_pcm = vec![0i16; DEFAULT_FRAME_SAMPLES];
    let encoded_valid = opus.encode_frame(&silent_pcm).expect("encode valid frame");
    assert_eq!(
        opus.decode_frame(&encoded_valid).expect("decode valid frame").len(),
        DEFAULT_FRAME_SAMPLES
    );

    // 1,000 random/empty/1-byte/oversized garbage packets into Opus decode + PLC
    for i in 0..1_000 {
        let pkt = match i % 4 {
            0 => Vec::new(),
            1 => vec![(rng.next_u64() & 0xFF) as u8],
            2 => rng.next_bytes(4096),
            _ => rng.next_random_bytes(160),
        };
        if let Ok(samples) = opus.decode_frame(&pkt) {
            assert!(!samples.is_empty() && samples.len() <= DEFAULT_FRAME_SAMPLES);
        }
        if i % 25 == 0 {
            let plc = opus.decode_plc().expect("plc");
            assert_eq!(plc.len(), DEFAULT_FRAME_SAMPLES);
        }
    }

    // 2,000 adversarial pushes/pops on JitterBuffer enforcing bounded capacity
    let mut jb = JitterBuffer::new(DEFAULT_TARGET_DELAY_FRAMES, DEFAULT_MAX_CAPACITY);
    for i in 0..2_000 {
        let seq = match i % 6 {
            0 => (i as u64) / 2,
            1 => 1_000_000u64.wrapping_add(rng.next_u64() % 500),
            2 => u64::MAX - (rng.next_u64() % 32),
            3 => 0,
            4 => rng.next_u64() % 10_000,
            _ => (i as u64).wrapping_sub(rng.next_u64() % 16),
        };
        let payload = rng.next_random_bytes(80);
        jb.push(seq, payload);
        assert!(
            jb.len() <= jb.max_capacity(),
            "JitterBuffer exceeded max_capacity: {} > {}",
            jb.len(),
            jb.max_capacity()
        );
        if i % 3 == 0 {
            let _ = jb.pop_next();
            assert!(jb.len() <= jb.max_capacity());
        }
    }
}
