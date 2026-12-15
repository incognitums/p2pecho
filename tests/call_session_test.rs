//! End-to-end 1:1 call & chat integration test over real local `iroh` QUIC endpoints:
//! `ECHO1.` pairing -> `RING` -> `ACCEPT` -> Thai UTF-8 `CHAT_MSG` -> 30 encrypted voice frames
//! through `SessionCipher` + `JitterBuffer` -> mid-call `REKEY` (`epoch 0 -> 1`) -> `HANGUP`.

use p2pecho::{
    CallConfig, CallControl, CallEvent, CallSession, ContactRecord, JitterPop, PairingBundle,
    StoredIdentity, TalkEndpoint,
};
use std::time::Duration;

fn sine_pcm16_le_frame(frame_idx: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(640);
    for i in 0..320usize {
        let sample_index = (frame_idx * 320 + i) as f32;
        let phase = 2.0 * std::f32::consts::PI * 440.0 * sample_index / 16_000.0;
        let sample = (phase.sin() * 14_000.0).round() as i16;
        out.extend_from_slice(&sample.to_le_bytes());
    }
    out
}

fn pcm16_le_rms(pcm_le: &[u8]) -> f64 {
    let mut sum_sq = 0.0f64;
    let mut count = 0usize;
    for chunk in pcm_le.chunks_exact(2) {
        let s = i16::from_le_bytes([chunk[0], chunk[1]]) as f64;
        sum_sq += s * s;
        count += 1;
    }
    if count == 0 {
        0.0
    } else {
        (sum_sq / count as f64).sqrt()
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_e2e_1to1_call_thai_chat_30_voice_frames_rekey_and_hangup() {
    let alice_id = StoredIdentity::generate("อลิซ").expect("generate Alice identity");
    let bob_id = StoredIdentity::generate("บ็อบ").expect("generate Bob identity");

    let bob_ep = TalkEndpoint::bind_with_secret_key(bob_id.iroh_secret_key())
        .await
        .expect("bind Bob endpoint");
    let alice_ep = TalkEndpoint::bind_with_secret_key(alice_id.iroh_secret_key())
        .await
        .expect("bind Alice endpoint");

    let bob_addr = bob_ep.addr().await;
    let bob_direct_hint = bob_addr.ip_addrs().next().map(|s| s.to_string());

    // 1. Pair Alice & Bob via ECHO1. bundle encoding/decoding
    let bob_bundle = bob_id.pairing_bundle(bob_direct_hint);
    let bob_echo1 = bob_bundle.encode().expect("encode Bob ECHO1.");
    let decoded_bob_bundle = PairingBundle::decode(&bob_echo1).expect("decode Bob ECHO1.");
    assert_eq!(decoded_bob_bundle.name, "บ็อบ");

    let bob_contact_for_alice = ContactRecord::from_pairing_bundle(&decoded_bob_bundle, None);
    let alice_bundle = alice_id.pairing_bundle(None);
    let mut alice_contact_for_bob = ContactRecord::from_pairing_bundle(&alice_bundle, None);
    // Shared session PSK from Bob's ECHO1. bundle
    alice_contact_for_bob.psk = bob_contact_for_alice.psk.clone();

    let call_cfg = CallConfig {
        rekey_interval: None, // trigger manual mid-call rekey deterministically
        jitter_target_frames: 3,
        jitter_max_capacity: 64,
        prefer_opus: true,
    };

    // 2. Bob listens and auto-accepts incoming RING -> sends ACCEPT
    let bob_id_clone = bob_id.clone();
    let bob_cfg = call_cfg.clone();
    let bob_task = tokio::spawn(async move {
        let mut bob_session = tokio::time::timeout(
            Duration::from_secs(15),
            CallSession::accept_from_stored_contact(
                &bob_ep,
                &bob_id_clone,
                &alice_contact_for_bob,
                bob_cfg,
                |caller_name| {
                    assert_eq!(caller_name, "อลิซ");
                    true
                },
            ),
        )
        .await
        .expect("Bob accept timeout")
        .expect("Bob accept call");

        assert_eq!(bob_session.epoch().await, 0);
        assert_eq!(bob_session.codec_name(), "opus-16k-20ms");
        eprintln!(
            "[call_e2e] Bob accepted call from '{}' | codec={} | route={} | mode={}",
            bob_session.peer_name(),
            bob_session.codec_name(),
            bob_session.route_status(),
            bob_session.transport_mode()
        );

        // 3. Receive encrypted Thai UTF-8 CHAT_MSG from Alice and reply in Thai
        let mut received_thai = None;
        for _ in 0..10 {
            if let Some(CallEvent::ChatReceived { text, .. }) =
                tokio::time::timeout(Duration::from_secs(10), bob_session.next_event())
                    .await
                    .expect("wait chat timeout")
            {
                received_thai = Some(text);
                break;
            }
        }
        assert_eq!(
            received_thai.as_deref(),
            Some("สวัสดีบ็อบ! ทดสอบโทร 1:1 ผ่าน ECHO1. และ PQ-Hybrid 🔐")
        );

        bob_session
            .send_chat("รับสายแล้วครับอลิซ เสียงชัดเจนมาก 🎙️")
            .await
            .expect("Bob send Thai reply");

        // 4. Receive 30 encrypted 20 ms voice frames into JitterBuffer and decode PCM16
        let mut received_voice_events = 0usize;
        while received_voice_events < 30 {
            match tokio::time::timeout(Duration::from_secs(10), bob_session.next_event())
                .await
                .expect("wait voice frame timeout")
            {
                Some(CallEvent::VoiceFrameReceived { .. }) => {
                    received_voice_events += 1;
                }
                Some(other) => {
                    panic!("unexpected event while receiving voice frames: {:?}", other);
                }
                None => panic!("session ended early"),
            }
        }

        let mut popped_frames = Vec::with_capacity(30);
        for _ in 0..30 {
            let pcm_le = bob_session
                .pop_voice_pcm_le()
                .await
                .expect("expected decoded 640B PCM16 LE frame");
            popped_frames.push(pcm_le);
        }
        assert_eq!(popped_frames.len(), 30);
        for (idx, pcm_le) in popped_frames.iter().enumerate() {
            assert_eq!(pcm_le.len(), 640);
            if idx >= 3 {
                assert!(
                    pcm16_le_rms(pcm_le) > 1000.0,
                    "decoded frame {} RMS too low: {}",
                    idx,
                    pcm16_le_rms(pcm_le)
                );
            }
        }
        let jstats = bob_session.jitter_stats().await;
        assert_eq!(jstats.received, 30);
        assert_eq!(jstats.dropped_late, 0);
        assert_eq!(jstats.dropped_dup, 0);
        eprintln!("[call_e2e] Bob verified all 30 Opus voice frames: {:?}", jstats);

        // Send 5 Opus frames back to Alice so Alice can verify compressed wire packet size (< 160B)
        for idx in 0..5usize {
            let pcm_le = sine_pcm16_le_frame(idx);
            bob_session
                .send_voice_pcm_le(&pcm_le)
                .await
                .expect("Bob send Opus voice frame");
            tokio::time::sleep(Duration::from_millis(2)).await;
        }

        // 5. Observe mid-call REKEY (epoch 0 -> 1) and post-rekey Thai CHAT_MSG
        let mut saw_rekey = false;
        let mut post_rekey_text = None;
        let mut saw_hangup = false;
        for _ in 0..10 {
            match tokio::time::timeout(Duration::from_secs(10), bob_session.next_event())
                .await
                .expect("wait post-voice events")
            {
                Some(CallEvent::Rekeyed { new_epoch }) => {
                    assert_eq!(new_epoch, 1);
                    saw_rekey = true;
                }
                Some(CallEvent::ChatReceived { text, .. }) => {
                    post_rekey_text = Some(text);
                }
                Some(CallEvent::Hangup { .. }) => {
                    saw_hangup = true;
                    break;
                }
                Some(_) => {}
                None => break,
            }
        }
        assert!(saw_rekey, "Bob must observe mid-call REKEY to epoch 1");
        assert_eq!(bob_session.epoch().await, 1);
        assert_eq!(
            post_rekey_text.as_deref(),
            Some("ข้อความหลังหมุนคีย์ Epoch 1 สำเร็จ ✅")
        );
        assert!(saw_hangup, "Bob must observe clean HANGUP");

        bob_ep.close().await;
    });

    // Initiator (Alice) dials Bob
    let mut alice_session = tokio::time::timeout(
        Duration::from_secs(15),
        CallSession::dial(&alice_ep, &alice_id, &bob_contact_for_alice, call_cfg),
    )
    .await
    .expect("Alice dial timeout")
    .expect("Alice dial Bob");

    assert_eq!(alice_session.epoch().await, 0);
    assert_eq!(alice_session.codec_name(), "opus-16k-20ms");
    eprintln!(
        "[call_e2e] Alice connected to '{}' | codec={} | route={} | mode={}",
        alice_session.peer_name(),
        alice_session.codec_name(),
        alice_session.route_status(),
        alice_session.transport_mode()
    );

    // 3. Exchange encrypted Thai UTF-8 CHAT_MSG
    alice_session
        .send_chat("สวัสดีบ็อบ! ทดสอบโทร 1:1 ผ่าน ECHO1. และ PQ-Hybrid 🔐")
        .await
        .expect("Alice send Thai CHAT_MSG");

    let reply_ev = tokio::time::timeout(Duration::from_secs(10), alice_session.next_event())
        .await
        .expect("Alice wait reply timeout");
    assert!(matches!(
        reply_ev,
        Some(CallEvent::ChatReceived { ref text, .. })
            if text == "รับสายแล้วครับอลิซ เสียงชัดเจนมาก 🎙️"
    ));

    // 4. Send 30 encrypted 20 ms voice frames (640 bytes PCM16 LE each -> Opus compressed)
    for idx in 0..30usize {
        let pcm_le = sine_pcm16_le_frame(idx);
        alice_session
            .send_voice_pcm_le(&pcm_le)
            .await
            .expect("Alice send encrypted Opus voice frame");
        tokio::time::sleep(Duration::from_millis(2)).await;
    }

    // Verify compressed wire frames returned by Bob are < 160 bytes
    let mut alice_voice_events = 0usize;
    while alice_voice_events < 5 {
        match tokio::time::timeout(Duration::from_secs(10), alice_session.next_event())
            .await
            .expect("Alice wait voice frame event")
        {
            Some(CallEvent::VoiceFrameReceived { .. }) => {
                alice_voice_events += 1;
            }
            Some(other) => panic!("unexpected event while waiting for Bob voice: {:?}", other),
            None => panic!("session closed before Bob voice frames arrived"),
        }
    }
    for _ in 0..5 {
        match alice_session.pop_voice_frame().await {
            JitterPop::Frame(wire_bytes) => {
                assert!(
                    wire_bytes.len() < 160,
                    "raw Opus wire frame must be < 160 bytes (got {})",
                    wire_bytes.len()
                );
            }
            other => panic!("expected JitterPop::Frame on Alice, got {:?}", other),
        }
    }

    // 5. Trigger mid-call REKEY (epoch 0 -> 1)
    let new_epoch = alice_session
        .trigger_rekey()
        .await
        .expect("Alice trigger mid-call rekey");
    assert_eq!(new_epoch, 1);
    assert_eq!(alice_session.epoch().await, 1);

    // Send post-rekey encrypted Thai CHAT_MSG in epoch 1
    alice_session
        .send_chat("ข้อความหลังหมุนคีย์ Epoch 1 สำเร็จ ✅")
        .await
        .expect("Alice send post-rekey chat");
    tokio::time::sleep(Duration::from_millis(50)).await;

    // 6. Clean HANGUP
    alice_session.hangup().await.expect("Alice hangup");

    bob_task.await.expect("Bob task joined cleanly");
    alice_ep.close().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_codec_negotiation_fallback_v010_pcm16() {
    // 1. Wire backward compatibility with v0.1.0-beta JSON
    let legacy_accept_bytes = CallControl::Accept { codec: None }
        .encode()
        .expect("encode legacy Accept");
    let legacy_accept_json = String::from_utf8(legacy_accept_bytes).expect("utf8 JSON");
    assert!(legacy_accept_json.contains(r#""kind":"ACCEPT""#));
    assert!(
        !legacy_accept_json.contains("codec"),
        "Accept {{ codec: None }} must omit 'codec' field, got: {}",
        legacy_accept_json
    );

    let legacy_ring = CallControl::decode(br#"{"kind":"RING","caller_name":"Alice"}"#)
        .expect("decode v0.1.0-beta RING without codecs field");
    assert_eq!(
        legacy_ring,
        CallControl::Ring {
            caller_name: "Alice".to_string(),
            codecs: None,
        }
    );

    // 2. Live E2E negotiation fallback to pcm16-passthrough when prefer_opus = false
    let alice_id = StoredIdentity::generate("อลิซ").expect("generate Alice identity");
    let bob_id = StoredIdentity::generate("บ็อบ").expect("generate Bob identity");

    let bob_ep = TalkEndpoint::bind_with_secret_key(bob_id.iroh_secret_key())
        .await
        .expect("bind Bob endpoint");
    let alice_ep = TalkEndpoint::bind_with_secret_key(alice_id.iroh_secret_key())
        .await
        .expect("bind Alice endpoint");

    let bob_addr = bob_ep.addr().await;
    let bob_direct_hint = bob_addr.ip_addrs().next().map(|s| s.to_string());
    let bob_bundle = bob_id.pairing_bundle(bob_direct_hint);
    let bob_contact_for_alice = ContactRecord::from_pairing_bundle(&bob_bundle, None);

    let alice_bundle = alice_id.pairing_bundle(None);
    let mut alice_contact_for_bob = ContactRecord::from_pairing_bundle(&alice_bundle, None);
    alice_contact_for_bob.psk = bob_contact_for_alice.psk.clone();

    let alice_cfg = CallConfig {
        rekey_interval: None,
        prefer_opus: false,
        ..Default::default()
    };
    let bob_cfg = CallConfig {
        rekey_interval: None,
        prefer_opus: true,
        ..Default::default()
    };

    let bob_id_clone = bob_id.clone();
    let bob_task = tokio::spawn(async move {
        let mut bob_session = tokio::time::timeout(
            Duration::from_secs(15),
            CallSession::accept_from_stored_contact(
                &bob_ep,
                &bob_id_clone,
                &alice_contact_for_bob,
                bob_cfg,
                |_| true,
            ),
        )
        .await
        .expect("Bob accept timeout")
        .expect("Bob accept call");

        assert_eq!(bob_session.codec_name(), "pcm16-passthrough");

        let mut received = 0usize;
        while received < 5 {
            match tokio::time::timeout(Duration::from_secs(10), bob_session.next_event())
                .await
                .expect("wait voice timeout")
            {
                Some(CallEvent::VoiceFrameReceived { .. }) => received += 1,
                Some(other) => panic!("unexpected event: {:?}", other),
                None => panic!("session closed early"),
            }
        }
        for idx in 0..5usize {
            let pcm_le = bob_session
                .pop_voice_pcm_le()
                .await
                .expect("pop PCM16 LE frame");
            assert_eq!(pcm_le, sine_pcm16_le_frame(idx));
        }

        let _ = tokio::time::timeout(Duration::from_secs(10), bob_session.next_event()).await;
        bob_ep.close().await;
    });

    let alice_session = tokio::time::timeout(
        Duration::from_secs(15),
        CallSession::dial(&alice_ep, &alice_id, &bob_contact_for_alice, alice_cfg),
    )
    .await
    .expect("Alice dial timeout")
    .expect("Alice dial Bob");

    assert_eq!(alice_session.codec_name(), "pcm16-passthrough");

    for idx in 0..5usize {
        alice_session
            .send_voice_pcm_le(&sine_pcm16_le_frame(idx))
            .await
            .expect("send PCM16 LE frame");
        tokio::time::sleep(Duration::from_millis(2)).await;
    }

    alice_session.hangup().await.expect("Alice hangup");
    bob_task.await.expect("Bob task finished");
    alice_ep.close().await;
}
