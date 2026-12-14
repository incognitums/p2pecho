//! Comprehensive positive and negative security tests for `p2ptalk::pq_crypto`.

use p2ptalk::pq_crypto::{HsInitMessage, HsRespMessage};
use p2ptalk::{
    CryptoError, FrameType, HybridSignature, IdentityKeypair, PqHandshakeInitiator,
    PqHandshakeResponder, ReplayWindow, SessionCipher,
};

fn test_psk() -> [u8; 32] {
    [0x42u8; 32]
}

fn establish_pair() -> (
    IdentityKeypair,
    IdentityKeypair,
    SessionCipher,
    SessionCipher,
) {
    let alice_id = IdentityKeypair::from_seeds([0x10; 32], [0x11; 32]);
    let bob_id = IdentityKeypair::from_seeds([0x20; 32], [0x21; 32]);
    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();
    let psk = test_psk();

    let initiator = PqHandshakeInitiator::new(alice_id, bob_fp, psk).expect("init handshake");
    let init_wire = initiator.init_message().encode();
    let init_decoded = HsInitMessage::decode(&init_wire).expect("decode HS_INIT");

    let responder = PqHandshakeResponder::new(bob_id, alice_fp, psk);
    let (resp_msg, bob_cipher) = responder.respond(&init_decoded).expect("respond handshake");
    let resp_wire = resp_msg.encode();
    let resp_decoded = HsRespMessage::decode(&resp_wire).expect("decode HS_RESP");

    let alice_cipher = initiator.finish(&resp_decoded).expect("finish handshake");

    let alice_id_reloaded = IdentityKeypair::from_seeds([0x10; 32], [0x11; 32]);
    let bob_id_reloaded = IdentityKeypair::from_seeds([0x20; 32], [0x21; 32]);
    (alice_id_reloaded, bob_id_reloaded, alice_cipher, bob_cipher)
}

#[test]
fn test_handshake_and_thai_utf8_chat_roundtrip() {
    let (_alice_id, _bob_id, mut alice, mut bob) = establish_pair();

    let thai_msg = "สวัสดีครับ ทดสอบโทรส่วนตัวกันควอนตัม 🔐";
    let ct = alice
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), thai_msg.as_bytes())
        .expect("encrypt Thai UTF-8 message");
    let pt = bob
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct)
        .expect("decrypt Thai UTF-8 message");
    assert_eq!(String::from_utf8(pt).expect("valid UTF-8"), thai_msg);

    // Reverse direction (Responder -> Initiator)
    let reply = "รับทราบครับ เสียงคมชัดปลอดภัยระดับ Post-Quantum 🇹🇭";
    let ct_reply = bob
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), reply.as_bytes())
        .expect("encrypt reply");
    let pt_reply = alice
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct_reply)
        .expect("decrypt reply");
    assert_eq!(String::from_utf8(pt_reply).expect("valid UTF-8"), reply);
}

#[test]
fn test_reject_wrong_psk() {
    let alice_id = IdentityKeypair::from_seeds([0x31; 32], [0x32; 32]);
    let bob_id = IdentityKeypair::from_seeds([0x41; 32], [0x42; 32]);
    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();

    let alice_psk = [0xAAu8; 32];
    let bob_psk = [0xBBu8; 32];

    let initiator =
        PqHandshakeInitiator::new(alice_id, bob_fp, alice_psk).expect("init handshake");
    let responder = PqHandshakeResponder::new(bob_id, alice_fp, bob_psk);
    let (resp_msg, mut bob_cipher) = responder
        .respond(initiator.init_message())
        .expect("respond handshake");
    let mut alice_cipher = initiator.finish(&resp_msg).expect("finish handshake");

    // Derived session keys diverge when PSK mismatches, so AEAD authentication MUST fail.
    let ct = alice_cipher
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), b"secret payload")
        .expect("encrypt");
    let err = bob_cipher
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct)
        .expect_err("must reject wrong PSK");
    assert_eq!(err, CryptoError::DecryptionFailed);
}

#[test]
fn test_reject_mitm_tampered_transcript() {
    let alice_id = IdentityKeypair::from_seeds([0x51; 32], [0x52; 32]);
    let bob_id = IdentityKeypair::from_seeds([0x61; 32], [0x62; 32]);
    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();
    let psk = test_psk();

    // Case A: MITM tampers with HS_INIT client_nonce in flight
    let initiator_a = PqHandshakeInitiator::new(alice_id, bob_fp, psk).expect("init A");
    let mut tampered_init = initiator_a.init_message().clone();
    tampered_init.client_nonce[0] ^= 0x01;

    let responder_a = PqHandshakeResponder::new(bob_id, alice_fp, psk);
    let err_a = responder_a
        .respond(&tampered_init)
        .expect_err("must reject tampered HS_INIT");
    assert!(matches!(
        err_a,
        CryptoError::InvalidEd25519Signature | CryptoError::InvalidMlDsaSignature
    ));

    // Case B: MITM tampers with HS_RESP server_nonce in flight
    let alice_id_b = IdentityKeypair::from_seeds([0x51; 32], [0x52; 32]);
    let bob_id_b = IdentityKeypair::from_seeds([0x61; 32], [0x62; 32]);
    let initiator_b = PqHandshakeInitiator::new(alice_id_b, bob_fp, psk).expect("init B");
    let responder_b = PqHandshakeResponder::new(bob_id_b, alice_fp, psk);
    let (mut tampered_resp, _) = responder_b
        .respond(initiator_b.init_message())
        .expect("respond B");
    tampered_resp.server_nonce[15] ^= 0x80;

    let err_b = initiator_b
        .finish(&tampered_resp)
        .expect_err("must reject tampered HS_RESP");
    assert!(matches!(
        err_b,
        CryptoError::InvalidEd25519Signature | CryptoError::InvalidMlDsaSignature
    ));
}

#[test]
fn test_reject_forged_ed25519_signature_with_valid_mldsa() {
    let alice_id = IdentityKeypair::from_seeds([0x71; 32], [0x72; 32]);
    let bob_id = IdentityKeypair::from_seeds([0x81; 32], [0x82; 32]);
    let alice_pk = alice_id.public_key();
    let bob_pk = bob_id.public_key();

    let transcript = b"p2ptalk-transcript-digest-sample";
    let valid_sig = alice_id.sign_transcript(transcript);
    assert!(IdentityKeypair::verify_transcript(&alice_pk, transcript, &valid_sig).is_ok());

    // Forge Ed25519 signature bytes while keeping genuine ML-DSA-65 signature intact
    let mut forged = valid_sig.clone();
    forged.ed25519[0] ^= 0xFF;
    let err = IdentityKeypair::verify_transcript(&alice_pk, transcript, &forged)
        .expect_err("must reject forged Ed25519 signature");
    assert_eq!(err, CryptoError::InvalidEd25519Signature);

    // Also verify handshake rejects forged Ed25519 signature in HS_RESP
    let initiator =
        PqHandshakeInitiator::new(alice_id, bob_pk.fingerprint(), test_psk()).expect("init");
    let responder = PqHandshakeResponder::new(bob_id, alice_pk.fingerprint(), test_psk());
    let (mut resp, _) = responder
        .respond(initiator.init_message())
        .expect("respond");
    resp.signature.ed25519[10] ^= 0x55;
    assert_eq!(
        initiator
            .finish(&resp)
            .expect_err("must reject forged Ed25519 in HS_RESP"),
        CryptoError::InvalidEd25519Signature
    );
}

#[test]
fn test_reject_forged_mldsa65_signature_with_valid_ed25519() {
    let alice_id = IdentityKeypair::from_seeds([0x91; 32], [0x92; 32]);
    let bob_id = IdentityKeypair::from_seeds([0xA1; 32], [0xA2; 32]);
    let alice_pk = alice_id.public_key();
    let bob_pk = bob_id.public_key();

    let transcript = b"p2ptalk-transcript-digest-sample-2";
    let valid_sig: HybridSignature = alice_id.sign_transcript(transcript);

    // Forge ML-DSA-65 signature bytes while keeping genuine Ed25519 signature intact
    let mut forged = valid_sig.clone();
    let last = forged.ml_dsa_65.len() - 1;
    forged.ml_dsa_65[last] ^= 0x5A;
    let err = IdentityKeypair::verify_transcript(&alice_pk, transcript, &forged)
        .expect_err("must reject forged ML-DSA-65 signature");
    assert_eq!(err, CryptoError::InvalidMlDsaSignature);

    // Also verify handshake rejects forged ML-DSA-65 signature in HS_RESP
    let initiator =
        PqHandshakeInitiator::new(alice_id, bob_pk.fingerprint(), test_psk()).expect("init");
    let responder = PqHandshakeResponder::new(bob_id, alice_pk.fingerprint(), test_psk());
    let (mut resp, _) = responder
        .respond(initiator.init_message())
        .expect("respond");
    resp.signature.ml_dsa_65[12] ^= 0x3C;
    assert_eq!(
        initiator
            .finish(&resp)
            .expect_err("must reject forged ML-DSA-65 in HS_RESP"),
        CryptoError::InvalidMlDsaSignature
    );
}

#[test]
fn test_reject_mismatched_peer_fingerprint() {
    let alice_id = IdentityKeypair::from_seeds([0xB1; 32], [0xB2; 32]);
    let bob_id = IdentityKeypair::from_seeds([0xC1; 32], [0xC2; 32]);
    let mallory_id = IdentityKeypair::from_seeds([0xD1; 32], [0xD2; 32]);

    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();
    let psk = test_psk();

    // Alice pins Bob's fingerprint, but Mallory responds with Mallory's valid dual signature
    let initiator = PqHandshakeInitiator::new(alice_id, bob_fp, psk).expect("init");
    let mallory_responder = PqHandshakeResponder::new(mallory_id, alice_fp, psk);
    let (mallory_resp, _) = mallory_responder
        .respond(initiator.init_message())
        .expect("mallory respond");

    let err = initiator
        .finish(&mallory_resp)
        .expect_err("must reject unpinned peer fingerprint");
    assert_eq!(err, CryptoError::PeerFingerprintMismatch);
}

#[test]
fn test_replay_window_duplicate_old_and_out_of_order() {
    let mut win = ReplayWindow::new(0);

    // Accept seq 10 first, then out-of-order seq 8 and 9 within 128-packet window
    assert!(win.check_and_commit(0, 10).is_ok());
    assert!(win.check_and_commit(0, 8).is_ok());
    assert!(win.check_and_commit(0, 9).is_ok());

    // Duplicate seq 8 and seq 10 MUST be rejected
    assert_eq!(
        win.check_and_commit(0, 8),
        Err(CryptoError::ReplayDuplicate { epoch: 0, seq: 8 })
    );
    assert_eq!(
        win.check_and_commit(0, 10),
        Err(CryptoError::ReplayDuplicate { epoch: 0, seq: 10 })
    );

    // Advance highest to 200 -> window covers [73..=200] (diff 0..=127)
    assert!(win.check_and_commit(0, 200).is_ok());
    assert!(win.check_and_commit(0, 73).is_ok());

    // seq 72 has diff = 128 -> outside 128-packet window -> MUST be rejected
    assert_eq!(
        win.check_and_commit(0, 72),
        Err(CryptoError::ReplayTooOld {
            epoch: 0,
            seq: 72,
            highest: 200
        })
    );

    // End-to-end SessionCipher voice datagram replay & out-of-order check
    let (_alice_id, _bob_id, mut alice, mut bob) = establish_pair();
    let mut dgrams = Vec::new();
    for i in 0u8..12 {
        dgrams.push(
            alice
                .encrypt_voice_datagram(&[0x55, i])
                .expect("encrypt voice dgram"),
        );
    }
    // Deliver seq 10, then 8, then 9 out of order
    assert_eq!(
        bob.decrypt_voice_datagram(&dgrams[10]).expect("seq 10"),
        vec![0x55, 10]
    );
    assert_eq!(
        bob.decrypt_voice_datagram(&dgrams[8]).expect("seq 8"),
        vec![0x55, 8]
    );
    assert_eq!(
        bob.decrypt_voice_datagram(&dgrams[9]).expect("seq 9"),
        vec![0x55, 9]
    );
    // Replay seq 8 fails
    assert_eq!(
        bob.decrypt_voice_datagram(&dgrams[8])
            .expect_err("replay seq 8"),
        CryptoError::ReplayDuplicate { epoch: 0, seq: 8 }
    );
}

#[test]
fn test_reject_voice_datagram_aad_bitflip() {
    let (_alice_id, _bob_id, mut alice, mut bob) = establish_pair();
    let dgram = alice
        .encrypt_voice_datagram(b"opus-20ms-frame-data")
        .expect("encrypt voice datagram");

    // Flip a bit in the 3-byte epoch header (byte 3)
    let mut flipped_epoch = dgram.clone();
    flipped_epoch[3] ^= 0x01;
    assert!(bob.decrypt_voice_datagram(&flipped_epoch).is_err());

    // Flip a bit in the 8-byte seq header (byte 11)
    let mut flipped_seq = dgram.clone();
    flipped_seq[11] ^= 0x01;
    assert_eq!(
        bob.decrypt_voice_datagram(&flipped_seq)
            .expect_err("tampered seq in AAD must fail AEAD auth"),
        CryptoError::DecryptionFailed
    );

    // Original untampered datagram still decrypts cleanly (failed packet did not poison window)
    assert_eq!(
        bob.decrypt_voice_datagram(&dgram)
            .expect("original datagram still valid"),
        b"opus-20ms-frame-data"
    );
}

#[test]
fn test_rekey_epoch_rotation_and_old_key_isolation() {
    let (alice_id, bob_id, mut alice, mut bob) = establish_pair();
    assert_eq!(alice.epoch(), 0);
    assert_eq!(bob.epoch(), 0);

    // Snapshot Bob at epoch 0 before rekeying to prove old-epoch keys cannot decrypt epoch 1
    let (_, _, _, mut bob_stale_epoch0) = establish_pair();

    // Perform forward-secure PQ-Hybrid rekey (epoch 0 -> 1)
    SessionCipher::rekey_pair(&mut alice, &alice_id, &mut bob, &bob_id)
        .expect("rekey epoch 0 -> 1");
    assert_eq!(alice.epoch(), 1);
    assert_eq!(bob.epoch(), 1);

    // Messages in epoch 1 succeed between rotated ciphers
    let msg_e1 = "ข้อความลับใน Epoch 1 หลังหมุนคีย์ PQ-Hybrid";
    let ct_e1 = alice
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), msg_e1.as_bytes())
        .expect("encrypt in epoch 1");
    let pt_e1 = bob
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct_e1)
        .expect("decrypt in epoch 1");
    assert_eq!(String::from_utf8(pt_e1).expect("utf8"), msg_e1);

    // Voice datagrams in epoch 1 succeed
    let dgram_e1 = alice
        .encrypt_voice_datagram(b"opus-epoch-1-frame")
        .expect("encrypt voice epoch 1");
    assert_eq!(
        bob.decrypt_voice_datagram(&dgram_e1)
            .expect("decrypt voice epoch 1"),
        b"opus-epoch-1-frame"
    );

    // Stale epoch 0 cipher CANNOT decrypt epoch 1 traffic
    assert!(bob_stale_epoch0
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct_e1)
        .is_err());
    assert!(bob_stale_epoch0
        .decrypt_voice_datagram(&dgram_e1)
        .is_err());
}

#[test]
fn test_interleaved_voice_datagrams_then_stream_chat_no_seq_mismatch() {
    let (alice_id, bob_id, mut alice, mut bob) = establish_pair();

    // Send 50 voice datagrams first (previously bumped shared tx_seq and broke stream seq=0).
    for i in 0u8..50 {
        let dg = alice
            .encrypt_voice_datagram(&[0xF0, i, 0x01])
            .expect("encrypt datagram");
        let pt = bob.decrypt_voice_datagram(&dg).expect("decrypt datagram");
        assert_eq!(pt, vec![0xF0, i, 0x01]);
    }

    // Stream chat/control must still start at stream seq 0 without SequenceMismatch.
    let msg = "อะหยัง ทดสอบแชทหลังส่งเสียง 50 เฟรม";
    let ct = alice
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), msg.as_bytes())
        .expect("encrypt stream chat after datagrams");
    let pt = bob
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct)
        .expect("decrypt stream chat after datagrams");
    assert_eq!(String::from_utf8(pt).expect("utf8"), msg);

    // Rekey and interleave again in epoch 1.
    SessionCipher::rekey_pair(&mut alice, &alice_id, &mut bob, &bob_id).expect("rekey");
    for i in 0u8..10 {
        let dg = bob
            .encrypt_voice_datagram(&[0xA0, i])
            .expect("encrypt post-rekey datagram");
        let pt = alice
            .decrypt_voice_datagram(&dg)
            .expect("decrypt post-rekey datagram");
        assert_eq!(pt, vec![0xA0, i]);
    }
    let ct2 = bob
        .encrypt_stream_payload(FrameType::CallCtrl.as_u8(), b"mute")
        .expect("encrypt post-rekey call_ctrl");
    let pt2 = alice
        .decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &ct2)
        .expect("decrypt post-rekey call_ctrl");
    assert_eq!(pt2, b"mute");
}
