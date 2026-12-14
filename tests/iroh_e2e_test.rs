//! End-to-end integration test over two real local `iroh::Endpoint` instances (`ALPN p2ptalk/1`).
//!
//! Exercises:
//! 1. Real QUIC connection establishment via `EndpointAddr`
//! 2. PQ-Hybrid Handshake (`X25519 + ML-KEM-768 + PSK` + `Ed25519 + ML-DSA-65`) on Bi-Stream
//! 3. Encrypted Thai UTF-8 `CHAT_MSG` exchange
//! 4. 20 encrypted Voice Datagrams over QUIC Unreliable Datagrams (with automatic `VOICE_STREAM`
//!    fallback if the test environment disables UDP datagrams)
//! 5. Mid-call `REKEY` (`REKEY_INIT` / `REKEY_RESP`, `epoch 0 -> 1`) followed by post-rekey traffic

use bytes::Bytes;
use p2ptalk::pq_crypto::{RekeyInitMessage, RekeyRespMessage};
use p2ptalk::{
    read_frame, write_frame, FrameType, IdentityKeypair, TalkEndpoint,
};
use std::time::Duration;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn test_iroh_quic_pq_hybrid_e2e_call_chat_and_rekey() {
    let alice_id = IdentityKeypair::from_seeds([0x01; 32], [0x02; 32]);
    let bob_id = IdentityKeypair::from_seeds([0x03; 32], [0x04; 32]);
    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();
    let alice_pk = alice_id.public_key();
    let bob_pk = bob_id.public_key();

    let psk = [0x99u8; 32];

    let bob_ep = TalkEndpoint::bind().await.expect("bind Bob iroh endpoint");
    let alice_ep = TalkEndpoint::bind().await.expect("bind Alice iroh endpoint");

    let bob_addr = bob_ep.addr().await;
    eprintln!(
        "[e2e] Bob EndpointId={} addrs={:?}",
        bob_ep.id(),
        bob_addr.ip_addrs().collect::<Vec<_>>()
    );

    let thai_greeting = "สวัสดีครับ ทดสอบโทรส่วนตัวกันควอนตัม 🔐";
    let thai_reply = "รับสายแล้วครับ เสียงผ่าน QUIC Datagram ชัดเจน 🚀";
    let post_rekey_chat = "ยืนยันการหมุนคีย์ Epoch 1 สำเร็จสมบูรณ์ ✅";

    // Spawn Responder (Bob)
    let bob_task = tokio::spawn(async move {
        let conn = tokio::time::timeout(Duration::from_secs(15), bob_ep.accept())
            .await
            .expect("Bob accept timeout")
            .expect("Bob accept connection");

        let mut ctrl = tokio::time::timeout(Duration::from_secs(10), conn.accept_control_stream())
            .await
            .expect("Bob accept_bi timeout")
            .expect("Bob accept_bi");

        let mut cipher = conn
            .handshake_responder(&mut ctrl, bob_id, alice_fp, psk)
            .await
            .expect("Bob PQ-Hybrid handshake");
        assert_eq!(cipher.epoch(), 0);
        eprintln!("[e2e] Bob completed PQ-Hybrid handshake (epoch=0)");

        // 1. Receive encrypted Thai CHAT_MSG from Alice
        let chat_frame = read_frame(&mut ctrl).await.expect("Bob read CHAT_MSG");
        assert_eq!(chat_frame.frame_type, FrameType::ChatMsg);
        let pt_chat = cipher
            .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &chat_frame.payload)
            .expect("Bob decrypt Thai CHAT_MSG");
        let received_text = String::from_utf8(pt_chat).expect("valid UTF-8");
        assert_eq!(received_text, thai_greeting);
        eprintln!("[e2e] Bob received Thai CHAT_MSG: {}", received_text);

        // Send encrypted Thai reply back to Alice
        let ct_reply = cipher
            .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), thai_reply.as_bytes())
            .expect("Bob encrypt reply");
        write_frame(&mut ctrl, FrameType::ChatMsg, &ct_reply)
            .await
            .expect("Bob write reply");

        // 2. Receive 20 encrypted Voice Datagrams (or VOICE_STREAM fallback frames)
        let mut received_voice_frames = Vec::with_capacity(20);
        for idx in 0u8..20 {
            if conn.max_datagram_size().is_some() {
                let dgram =
                    tokio::time::timeout(Duration::from_secs(10), conn.recv_voice_datagram())
                        .await
                        .unwrap_or_else(|_| panic!("timeout waiting for voice datagram {}", idx))
                        .expect("Bob recv voice datagram");
                let pcm_or_opus = cipher
                    .decrypt_voice_datagram(&dgram)
                    .expect("Bob decrypt & authenticate voice datagram");
                received_voice_frames.push(pcm_or_opus);
            } else {
                let vframe = read_frame(&mut ctrl)
                    .await
                    .expect("Bob read VOICE_STREAM fallback");
                assert_eq!(vframe.frame_type, FrameType::VoiceStream);
                let pcm_or_opus = cipher
                    .decrypt_stream_payload(FrameType::VoiceStream.as_u8(), &vframe.payload)
                    .expect("Bob decrypt VOICE_STREAM fallback");
                received_voice_frames.push(pcm_or_opus);
            }
        }
        assert_eq!(received_voice_frames.len(), 20);
        for (i, frame) in received_voice_frames.iter().enumerate() {
            assert_eq!(frame, &vec![0xF0, i as u8, 0x20, 0x48]);
        }
        eprintln!("[e2e] Bob verified all 20 encrypted voice frames");

        // 3. Handle mid-call REKEY_INIT -> REKEY_RESP (epoch 0 -> 1)
        let rekey_frame = read_frame(&mut ctrl).await.expect("Bob read REKEY_INIT");
        assert_eq!(rekey_frame.frame_type, FrameType::RekeyInit);
        let rekey_init =
            RekeyInitMessage::decode(&rekey_frame.payload).expect("decode REKEY_INIT");
        let rekey_resp = cipher
            .respond_rekey(&bob_rekey_id(), &alice_pk, &rekey_init)
            .expect("Bob respond_rekey");
        assert_eq!(cipher.epoch(), 1);
        write_frame(&mut ctrl, FrameType::RekeyResp, &rekey_resp.encode())
            .await
            .expect("Bob write REKEY_RESP");
        eprintln!("[e2e] Bob rotated keys to epoch={}", cipher.epoch());

        // 4. Receive post-rekey CHAT_MSG in epoch 1
        let post_frame = read_frame(&mut ctrl)
            .await
            .expect("Bob read post-rekey CHAT_MSG");
        assert_eq!(post_frame.frame_type, FrameType::ChatMsg);
        let pt_post = cipher
            .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &post_frame.payload)
            .expect("Bob decrypt post-rekey CHAT_MSG");
        assert_eq!(
            String::from_utf8(pt_post).expect("valid UTF-8"),
            post_rekey_chat
        );

        // Clean EOF signal: send Pong, finish send side, and wait for Alice to close stream.
        let _ = write_frame(&mut ctrl, FrameType::Pong, b"ok").await;
        let _ = ctrl.send.finish();
        let _ = tokio::time::timeout(Duration::from_secs(5), read_frame(&mut ctrl)).await;
        bob_ep.close().await;
    });

    // Initiator (Alice)
    let conn = tokio::time::timeout(Duration::from_secs(15), alice_ep.connect(bob_addr))
        .await
        .expect("Alice connect timeout")
        .expect("Alice connect to Bob");

    let mut ctrl = tokio::time::timeout(Duration::from_secs(10), conn.open_control_stream())
        .await
        .expect("Alice open_bi timeout")
        .expect("Alice open_bi");

    let mut cipher = conn
        .handshake_initiator(&mut ctrl, alice_id, bob_fp, psk)
        .await
        .expect("Alice PQ-Hybrid handshake");
    assert_eq!(cipher.epoch(), 0);
    eprintln!("[e2e] Alice completed PQ-Hybrid handshake (epoch=0)");

    // 1. Send encrypted Thai UTF-8 CHAT_MSG & read Bob's reply
    let ct_chat = cipher
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), thai_greeting.as_bytes())
        .expect("Alice encrypt Thai CHAT_MSG");
    write_frame(&mut ctrl, FrameType::ChatMsg, &ct_chat)
        .await
        .expect("Alice write CHAT_MSG");

    let reply_frame = read_frame(&mut ctrl).await.expect("Alice read reply");
    assert_eq!(reply_frame.frame_type, FrameType::ChatMsg);
    let pt_reply = cipher
        .decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &reply_frame.payload)
        .expect("Alice decrypt reply");
    assert_eq!(
        String::from_utf8(pt_reply).expect("valid UTF-8"),
        thai_reply
    );

    // 2. Send 20 encrypted Voice Datagrams (or automatic VOICE_STREAM fallback if unsupported)
    let datagram_mode = conn.max_datagram_size().is_some();
    if datagram_mode {
        eprintln!(
            "[e2e] Transport mode: QUIC Unreliable Datagrams (max_datagram_size={:?})",
            conn.max_datagram_size()
        );
    } else {
        eprintln!(
            "[e2e] Transport mode: VOICE_STREAM fallback (QUIC datagrams unavailable in test env)"
        );
    }

    for i in 0u8..20 {
        let dummy_opus = [0xF0, i, 0x20, 0x48];
        if datagram_mode {
            let dgram = cipher
                .encrypt_voice_datagram(&dummy_opus)
                .expect("Alice encrypt voice datagram");
            conn.send_voice_datagram(Bytes::from(dgram))
                .expect("Alice send voice datagram");
            tokio::time::sleep(Duration::from_millis(2)).await;
        } else {
            let stream_pkt = cipher
                .encrypt_stream_payload(FrameType::VoiceStream.as_u8(), &dummy_opus)
                .expect("Alice encrypt VOICE_STREAM fallback");
            write_frame(&mut ctrl, FrameType::VoiceStream, &stream_pkt)
                .await
                .expect("Alice write VOICE_STREAM fallback");
        }
    }

    // 3. Mid-call REKEY (epoch 0 -> 1)
    let (rekey_state, rekey_init) = cipher
        .begin_rekey(&alice_rekey_id())
        .expect("Alice begin_rekey");
    write_frame(&mut ctrl, FrameType::RekeyInit, &rekey_init.encode())
        .await
        .expect("Alice write REKEY_INIT");

    let resp_frame = read_frame(&mut ctrl).await.expect("Alice read REKEY_RESP");
    assert_eq!(resp_frame.frame_type, FrameType::RekeyResp);
    let rekey_resp = RekeyRespMessage::decode(&resp_frame.payload).expect("decode REKEY_RESP");
    cipher
        .finish_rekey(rekey_state, &bob_pk, &rekey_resp)
        .expect("Alice finish_rekey");
    assert_eq!(cipher.epoch(), 1);
    eprintln!("[e2e] Alice rotated keys to epoch={}", cipher.epoch());

    // 4. Send post-rekey encrypted CHAT_MSG in epoch 1
    let ct_post = cipher
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), post_rekey_chat.as_bytes())
        .expect("Alice encrypt post-rekey CHAT_MSG");
    write_frame(&mut ctrl, FrameType::ChatMsg, &ct_post)
        .await
        .expect("Alice write post-rekey CHAT_MSG");

    let ack = read_frame(&mut ctrl).await.expect("Alice read Pong ack");
    assert_eq!(ack.frame_type, FrameType::Pong);
    let _ = ctrl.send.finish();

    bob_task.await.expect("Bob task joined cleanly");
    alice_ep.close().await;
}

fn alice_rekey_id() -> IdentityKeypair {
    IdentityKeypair::from_seeds([0x01; 32], [0x02; 32])
}

fn bob_rekey_id() -> IdentityKeypair {
    IdentityKeypair::from_seeds([0x03; 32], [0x04; 32])
}
