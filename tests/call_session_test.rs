//! End-to-end 1:1 call & chat integration test over real local `iroh` QUIC endpoints:
//! `ECHO1.` pairing -> `RING` -> `ACCEPT` -> Thai UTF-8 `CHAT_MSG` -> 30 encrypted voice frames
//! through `SessionCipher` + `JitterBuffer` -> mid-call `REKEY` (`epoch 0 -> 1`) -> `HANGUP`.

use p2pecho::{
    CallConfig, CallEvent, CallSession, ContactRecord, JitterPop, PairingBundle,
    PassthroughCodec, StoredIdentity, TalkEndpoint, VoiceCodec,
};
use std::time::Duration;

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
        eprintln!(
            "[call_e2e] Bob accepted call from '{}' | route={} | mode={}",
            bob_session.peer_name(),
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

        let mut codec = PassthroughCodec::default();
        let mut popped_frames = Vec::with_capacity(30);
        for _ in 0..30 {
            match bob_session.pop_voice_frame().await {
                JitterPop::Frame(encoded) => {
                    let pcm = codec.decode_frame(&encoded).expect("decode PCM16 frame");
                    popped_frames.push(pcm);
                }
                other => panic!("expected JitterPop::Frame, got {:?}", other),
            }
        }
        assert_eq!(popped_frames.len(), 30);
        for (idx, pcm) in popped_frames.iter().enumerate() {
            assert_eq!(pcm.len(), 320);
            assert_eq!(pcm[0], idx as i16);
            assert_eq!(pcm[319], -(idx as i16));
        }
        let jstats = bob_session.jitter_stats().await;
        assert_eq!(jstats.received, 30);
        assert_eq!(jstats.dropped_late, 0);
        assert_eq!(jstats.dropped_dup, 0);
        eprintln!("[call_e2e] Bob verified all 30 encrypted voice frames: {:?}", jstats);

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
    eprintln!(
        "[call_e2e] Alice connected to '{}' | route={} | mode={}",
        alice_session.peer_name(),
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

    // 4. Send 30 encrypted 20 ms voice frames (320 samples PCM16 each)
    for idx in 0..30usize {
        let mut pcm = vec![0i16; 320];
        pcm[0] = idx as i16;
        pcm[319] = -(idx as i16);
        alice_session
            .send_voice_pcm(&pcm)
            .await
            .expect("Alice send encrypted voice frame");
        tokio::time::sleep(Duration::from_millis(2)).await;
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
