//! End-to-end 2-peer integration test exercising `TalkEngine` (Android/FFI facade):
//! `init_identity` -> `whoami_json` -> `pair_add` -> `start_listen` -> `dial_contact` ->
//! `IncomingCall` -> `accept_incoming` -> `Connected` -> Thai UTF-8 `send_chat` ->
//! 20 encrypted voice frames (`send_voice_frame` / `pop_voice_frame`) ->
//! `trigger_rekey` (`epoch: 1`) -> `hangup`.

use p2pecho::{EngineEvent, TalkEngine};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, Instant};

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

fn temp_engine_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_eng_{}_{}", prefix, hex::encode(rnd)));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn poll_until_event<F>(engine: &TalkEngine, timeout: Duration, mut pred: F) -> EngineEvent
where
    F: FnMut(&EngineEvent) -> bool,
{
    let deadline = Instant::now() + timeout;
    let mut seen: Vec<String> = Vec::new();
    loop {
        let raw = engine.poll_events_json();
        let events: Vec<EngineEvent> = serde_json::from_str(&raw).expect("valid EngineEvent JSON");
        for ev in events {
            if pred(&ev) {
                return ev;
            }
            seen.push(format!("{:?}", ev));
        }
        assert!(
            Instant::now() < deadline,
            "timed out after {:?} waiting for expected EngineEvent; seen events: {:?}",
            timeout,
            seen
        );
        std::thread::sleep(Duration::from_millis(15));
    }
}

#[test]
fn test_talk_engine_android_two_peer_call_chat_voice_rekey_and_hangup() {
    let alice_dir = temp_engine_dir("alice");
    let bob_dir = temp_engine_dir("bob");

    let alice = TalkEngine::new(alice_dir.clone()).expect("create Alice engine");
    let bob = TalkEngine::new(bob_dir.clone()).expect("create Bob engine");

    // 1. Initialize identities & inspect whoami_json
    let alice_init: Value = serde_json::from_str(
        &alice
            .init_identity("อลิซ", None)
            .expect("Alice init_identity"),
    )
    .expect("parse Alice init JSON");
    let bob_init: Value = serde_json::from_str(
        &bob.init_identity("บ็อบ", None)
            .expect("Bob init_identity"),
    )
    .expect("parse Bob init JSON");

    assert_eq!(alice_init["displayName"], "อลิซ");
    assert_eq!(bob_init["displayName"], "บ็อบ");

    let alice_whoami: Value =
        serde_json::from_str(&alice.whoami_json().expect("Alice whoami")).expect("whoami JSON");
    let bob_whoami: Value =
        serde_json::from_str(&bob.whoami_json().expect("Bob whoami")).expect("whoami JSON");

    let alice_echo1 = alice_whoami["echo1"]
        .as_str()
        .expect("Alice echo1 string");
    let bob_echo1 = bob_whoami["echo1"]
        .as_str()
        .expect("Bob echo1 string");
    assert!(alice_echo1.starts_with("ECHO1."));
    assert!(bob_echo1.starts_with("ECHO1."));

    // 2. Mutual pairing via pair_add
    alice
        .pair_add(bob_echo1, None)
        .expect("Alice pair_add Bob");
    bob.pair_add(alice_echo1, None)
        .expect("Bob pair_add Alice");

    // 3. Bob starts listening -> Alice dials "บ็อบ"
    bob.start_listen().expect("Bob start_listen");

    let dial_handle = std::thread::spawn(move || {
        alice.dial_contact("บ็อบ").expect("Alice dial Bob");
        alice
    });

    // 4. Bob receives IncomingCall event -> Bob accepts incoming call
    let incoming_ev = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });
    match incoming_ev {
        EngineEvent::IncomingCall {
            caller_name,
            fingerprint,
        } => {
            assert_eq!(caller_name, "อลิซ");
            assert_eq!(
                fingerprint,
                alice_whoami["fingerprint"].as_str().unwrap()
            );
        }
        other => panic!("expected IncomingCall, got {:?}", other),
    }

    bob.accept_incoming().expect("Bob accept_incoming");
    let alice = dial_handle.join().expect("join Alice dial thread");

    // 5. Both engines observe Connected
    let bob_conn = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    let alice_conn = poll_until_event(&alice, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    match bob_conn {
        EngineEvent::Connected { epoch, codec, .. } => {
            assert_eq!(epoch, 0);
            assert_eq!(codec, "opus-16k-20ms");
        }
        other => panic!("expected Connected on Bob, got {:?}", other),
    }
    match alice_conn {
        EngineEvent::Connected { epoch, codec, .. } => {
            assert_eq!(epoch, 0);
            assert_eq!(codec, "opus-16k-20ms");
        }
        other => panic!("expected Connected on Alice, got {:?}", other),
    }

    // 6. Alice sends Thai UTF-8 chat -> Bob receives exact text
    alice
        .send_chat("สวัสดีจาก Android 🔐")
        .expect("Alice send Thai chat");
    let chat_ev = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Chat { .. })
    });
    match chat_ev {
        EngineEvent::Chat { text, .. } => {
            assert_eq!(text, "สวัสดีจาก Android 🔐");
        }
        other => panic!("expected Chat event, got {:?}", other),
    }

    // 7. Alice sends 20 encrypted Opus voice frames -> Bob pops all 20 decoded 640B frames in order
    for seq in 0usize..20 {
        let pcm_bytes = sine_pcm16_le_frame(seq);
        alice
            .send_voice_frame(&pcm_bytes)
            .expect("Alice send_voice_frame");
        std::thread::sleep(Duration::from_millis(2));
    }

    let mut popped = Vec::with_capacity(20);
    let voice_deadline = Instant::now() + Duration::from_secs(10);
    while popped.len() < 20 && Instant::now() < voice_deadline {
        if let Some(frame) = bob.pop_voice_frame() {
            popped.push(frame);
        } else {
            std::thread::sleep(Duration::from_millis(5));
        }
    }
    assert_eq!(popped.len(), 20, "Bob must pop all 20 voice frames");
    for (idx, frame) in popped.iter().enumerate() {
        assert_eq!(frame.len(), 640);
        if idx >= 3 {
            assert!(
                pcm16_le_rms(frame) > 1000.0,
                "decoded Opus frame {} RMS too low: {}",
                idx,
                pcm16_le_rms(frame)
            );
        }
    }

    // 8. Alice triggers mid-call REKEY -> both observe Rekeyed { epoch: 1 }
    let new_epoch = alice.trigger_rekey().expect("Alice trigger_rekey");
    assert_eq!(new_epoch, 1);

    let alice_rekey = poll_until_event(&alice, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Rekeyed { .. })
    });
    let bob_rekey = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Rekeyed { .. })
    });
    assert_eq!(alice_rekey, EngineEvent::Rekeyed { epoch: 1 });
    assert_eq!(bob_rekey, EngineEvent::Rekeyed { epoch: 1 });

    // 9. Alice hangs up -> Bob observes Hangup
    alice.hangup().expect("Alice hangup");
    let bob_hangup = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Hangup { .. })
    });
    assert!(matches!(bob_hangup, EngineEvent::Hangup { .. }));

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&alice_dir);
    let _ = fs::remove_dir_all(&bob_dir);
}

#[test]
fn test_caller_cancel_while_ringing_dismisses_callee_incoming() {
    let base = temp_engine_dir("caller_cancel");
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");

    let alice = TalkEngine::new(alice_dir.clone()).expect("alice engine");
    let bob = TalkEngine::new(bob_dir.clone()).expect("bob engine");

    let alice_id: serde_json::Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("alice init")).unwrap();
    let bob_id: serde_json::Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("bob init")).unwrap();

    alice
        .pair_add(bob_id["echo1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("alice pair bob");
    bob.pair_add(alice_id["echo1"].as_str().unwrap(), Some("อลิซ"))
        .expect("bob pair alice");

    bob.start_listen().expect("bob start listen");

    let alice = std::sync::Arc::new(alice);
    let alice_dial = std::sync::Arc::clone(&alice);
    let dial_thread = std::thread::spawn(move || alice_dial.dial_contact("บ็อบ"));

    // Wait until Bob is ringing.
    let incoming = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });
    assert!(matches!(incoming, EngineEvent::IncomingCall { .. }));

    // Caller cancels before Bob accepts.
    alice.hangup().expect("alice cancel dial");
    let dial_res = dial_thread.join().expect("dial thread joined");
    assert!(dial_res.is_err(), "cancelled dial should return Err");

    // Bob must receive Hangup automatically and pending incoming call must be cleared.
    let bob_hangup = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Hangup { .. })
    });
    assert!(matches!(bob_hangup, EngineEvent::Hangup { .. }));
    assert!(
        bob.accept_incoming().is_err(),
        "pending incoming call must be cleared after caller cancel"
    );

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&alice_dir);
    let _ = fs::remove_dir_all(&bob_dir);
}

#[test]
fn test_call_waiting_reject_and_switch_preserves_stability() {
    let base = temp_engine_dir("call_waiting");
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");
    let charlie_dir = base.join("charlie");

    let alice = TalkEngine::new(alice_dir.clone()).expect("create Alice engine");
    let bob = TalkEngine::new(bob_dir.clone()).expect("create Bob engine");
    let charlie = TalkEngine::new(charlie_dir.clone()).expect("create Charlie engine");

    let alice_id: Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("alice init")).unwrap();
    let bob_id: Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("bob init")).unwrap();
    let charlie_id: Value =
        serde_json::from_str(&charlie.init_identity("ชาร์ลี", None).expect("charlie init"))
            .unwrap();

    let alice_echo1 = alice_id["echo1"].as_str().unwrap();
    let bob_echo1 = bob_id["echo1"].as_str().unwrap();
    let charlie_echo1 = charlie_id["echo1"].as_str().unwrap();
    let charlie_fp = charlie_id["fingerprint"].as_str().unwrap();

    // Mutual pairing: Alice <-> Bob and Charlie <-> Bob
    alice.pair_add(bob_echo1, None).expect("alice pair bob");
    bob.pair_add(alice_echo1, None).expect("bob pair alice");
    charlie.pair_add(bob_echo1, None).expect("charlie pair bob");
    bob.pair_add(charlie_echo1, None)
        .expect("bob pair charlie");

    bob.start_listen().expect("bob start listen");

    // 1. Establish active call: Alice <-> Bob
    let alice_dial = std::thread::spawn(move || {
        alice.dial_contact("บ็อบ").expect("alice dial bob");
        alice
    });
    let bob_incoming = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });
    assert!(matches!(bob_incoming, EngineEvent::IncomingCall { .. }));

    bob.accept_incoming().expect("bob accept alice");
    let alice = alice_dial.join().expect("join alice dial");

    let _ = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    let _ = poll_until_event(&alice, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });

    // 2. Charlie calls Bob while Alice <-> Bob are active -> Bob receives CallWaiting
    let charlie = std::sync::Arc::new(charlie);
    let charlie_dial1 = std::sync::Arc::clone(&charlie);
    let dial_thread1 = std::thread::spawn(move || charlie_dial1.dial_contact("บ็อบ"));

    let cw_ev = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        assert!(
            !matches!(ev, EngineEvent::IncomingCall { .. } | EngineEvent::Hangup { .. }),
            "must emit CallWaiting instead of IncomingCall/Hangup while busy, got {:?}",
            ev
        );
        matches!(ev, EngineEvent::CallWaiting { .. })
    });
    match cw_ev {
        EngineEvent::CallWaiting {
            caller_name,
            fingerprint,
        } => {
            assert_eq!(caller_name, "ชาร์ลี");
            assert_eq!(fingerprint, charlie_fp);
        }
        other => panic!("expected CallWaiting, got {:?}", other),
    }

    // 3. Verify Alice <-> Bob chat and voice still work seamlessly during CallWaiting
    alice
        .send_chat("ยังคุยกับอลิซได้ปกติ")
        .expect("alice send chat during call waiting");
    let chat_ev = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Chat { .. })
    });
    match chat_ev {
        EngineEvent::Chat { text, .. } => assert_eq!(text, "ยังคุยกับอลิซได้ปกติ"),
        other => panic!("expected Chat from Alice, got {:?}", other),
    }

    for seq in 0usize..10 {
        let frame = sine_pcm16_le_frame(seq);
        bob.send_voice_frame(&frame)
            .expect("bob send voice to alice during call waiting");
        std::thread::sleep(Duration::from_millis(5));
    }
    let mut alice_popped = Vec::new();
    let voice_deadline = Instant::now() + Duration::from_secs(10);
    while alice_popped.len() < 5 && Instant::now() < voice_deadline {
        if let Some(f) = alice.pop_voice_frame() {
            alice_popped.push(f);
        } else {
            std::thread::sleep(Duration::from_millis(5));
        }
    }
    assert!(
        alice_popped.len() >= 5,
        "Alice must still receive voice frames (got {})",
        alice_popped.len()
    );

    // 4. Charlie cancels waiting call -> Bob receives CallWaitingEnded and Alice <-> Bob stays up
    charlie.hangup().expect("charlie cancel waiting call");
    let dial1_res = dial_thread1.join().expect("join charlie dial1");
    assert!(dial1_res.is_err(), "cancelled waiting call should return Err");

    let cw_ended = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        assert!(
            !matches!(ev, EngineEvent::Hangup { .. }),
            "cancelling call-waiting must NOT emit Hangup on primary call"
        );
        matches!(ev, EngineEvent::CallWaitingEnded { .. })
    });
    assert!(matches!(cw_ended, EngineEvent::CallWaitingEnded { .. }));

    bob.send_chat("สายหลักไม่หลุด")
        .expect("bob send chat to alice after call waiting ended");
    let alice_chat = poll_until_event(&alice, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Chat { .. })
    });
    match alice_chat {
        EngineEvent::Chat { text, .. } => assert_eq!(text, "สายหลักไม่หลุด"),
        other => panic!("expected Chat on Alice, got {:?}", other),
    }

    // 5. Charlie calls Bob again -> Bob accepts to hang up Alice and switch to Charlie
    let charlie_dial2 = std::sync::Arc::clone(&charlie);
    let dial_thread2 = std::thread::spawn(move || charlie_dial2.dial_contact("บ็อบ"));

    let cw_ev2 = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::CallWaiting { .. })
    });
    assert!(matches!(cw_ev2, EngineEvent::CallWaiting { .. }));

    bob.accept_incoming()
        .expect("bob accept call waiting to switch to charlie");
    dial_thread2
        .join()
        .expect("join charlie dial2")
        .expect("charlie second dial succeeds");

    // Alice observes Hangup; Bob & Charlie observe Connected
    let alice_hangup = poll_until_event(&alice, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Hangup { .. })
    });
    assert!(matches!(alice_hangup, EngineEvent::Hangup { .. }));

    let bob_conn2 = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    let charlie_conn = poll_until_event(&charlie, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    assert!(matches!(bob_conn2, EngineEvent::Connected { .. }));
    assert!(matches!(charlie_conn, EngineEvent::Connected { .. }));

    // 6. Verify Charlie <-> Bob can talk and chat after switching
    charlie
        .send_chat("สลับสายสำเร็จแล้ว")
        .expect("charlie send chat to bob");
    let bob_chat2 = poll_until_event(&bob, Duration::from_secs(25), |ev| {
        matches!(ev, EngineEvent::Chat { .. })
    });
    match bob_chat2 {
        EngineEvent::Chat { text, .. } => assert_eq!(text, "สลับสายสำเร็จแล้ว"),
        other => panic!("expected Chat from Charlie, got {:?}", other),
    }

    for seq in 0usize..5 {
        let test_frame = sine_pcm16_le_frame(seq);
        charlie
            .send_voice_frame(&test_frame)
            .expect("charlie send voice frame to bob");
        std::thread::sleep(Duration::from_millis(2));
    }
    let voice2_deadline = Instant::now() + Duration::from_secs(10);
    let mut bob_popped2 = Vec::with_capacity(5);
    while bob_popped2.len() < 5 && Instant::now() < voice2_deadline {
        if let Some(f) = bob.pop_voice_frame() {
            bob_popped2.push(f);
        } else {
            std::thread::sleep(Duration::from_millis(5));
        }
    }
    assert_eq!(
        bob_popped2.len(),
        5,
        "Bob must receive voice frames from Charlie"
    );
    for (idx, frame) in bob_popped2.iter().enumerate() {
        assert_eq!(frame.len(), 640);
        if idx >= 3 {
            assert!(
                pcm16_le_rms(frame) > 1000.0,
                "decoded Charlie Opus frame {} RMS too low: {}",
                idx,
                pcm16_le_rms(frame)
            );
        }
    }

    bob.hangup().expect("bob hangup charlie");
    bob.stop_listen();
    drop(alice);
    drop(bob);
    drop(charlie);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_custom_relay_url_validation_and_persistence() {
    let dir = temp_engine_dir("custom_relay");
    let config_path = dir.join("relay_config.json");

    let engine = TalkEngine::new(dir.clone()).expect("create engine");
    assert_eq!(engine.get_custom_relay_url(), None);

    let init_status: Value =
        serde_json::from_str(&engine.network_status_json()).expect("parse network_status_json");
    assert!(init_status["customRelayUrl"].is_null());

    // Invalid URLs must fail and must NOT create or overwrite relay_config.json
    for bad in ["not-a-url", "ftp://bad.example", "https://", "javascript:alert(1)"] {
        let err = engine
            .set_custom_relay_url(Some(bad))
            .expect_err(&format!("expected invalid URL '{}' to fail", bad));
        assert!(!err.is_empty());
        assert!(
            !config_path.exists(),
            "relay_config.json must not exist after invalid URL '{}'",
            bad
        );
        assert_eq!(engine.get_custom_relay_url(), None);
    }

    // Valid custom HTTPS relay URL persists across TalkEngine::new
    let saved = engine
        .set_custom_relay_url(Some("https://relay.example.com"))
        .expect("set valid custom relay URL");
    assert!(saved.is_some());
    assert!(
        saved.as_deref().unwrap().starts_with("https://relay.example.com"),
        "unexpected normalized URL: {:?}",
        saved
    );
    assert!(config_path.exists(), "relay_config.json must be persisted");
    assert_eq!(engine.get_custom_relay_url(), saved);

    let net_after_set: Value =
        serde_json::from_str(&engine.network_status_json()).expect("parse network_status_json");
    assert_eq!(net_after_set["customRelayUrl"], Value::String(saved.clone().unwrap()));

    drop(engine);

    let reopened = TalkEngine::new(dir.clone()).expect("reopen engine from same state_dir");
    assert_eq!(reopened.get_custom_relay_url(), saved);
    let net_reopened: Value =
        serde_json::from_str(&reopened.network_status_json()).expect("parse reopened status");
    assert_eq!(net_reopened["customRelayUrl"], Value::String(saved.unwrap()));

    // Empty string or None resets back to default n0 (None)
    let reset_empty = reopened
        .set_custom_relay_url(Some("   "))
        .expect("reset custom relay with blank string");
    assert_eq!(reset_empty, None);
    assert_eq!(reopened.get_custom_relay_url(), None);

    reopened
        .set_custom_relay_url(Some("https://relay2.example.com"))
        .expect("set second relay");
    assert!(reopened.get_custom_relay_url().is_some());

    let reset_none = reopened
        .set_custom_relay_url(None)
        .expect("reset custom relay with None");
    assert_eq!(reset_none, None);
    assert_eq!(reopened.get_custom_relay_url(), None);

    drop(reopened);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_diagnostic_event_json_serialization() {
    let ev = EngineEvent::Diagnostic {
        tag: "ACCEPT".to_string(),
        message: "authentication failed".to_string(),
    };
    let val: Value = serde_json::to_value(&ev).expect("serialize Diagnostic");
    assert_eq!(val["type"], "Diagnostic");
    assert_eq!(val["tag"], "ACCEPT");
    assert_eq!(val["message"], "authentication failed");
}

#[test]
fn test_malformed_udp_initial_packets_do_not_emit_error_or_block_peer() {
    let base = temp_engine_dir("udp_noise");
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");

    let alice = TalkEngine::new(alice_dir.clone()).expect("alice engine");
    let bob = TalkEngine::new(bob_dir.clone()).expect("bob engine");

    let alice_id: Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("alice init")).unwrap();
    let bob_id: Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("bob init")).unwrap();

    alice
        .pair_add(bob_id["echo1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("alice pair bob");
    bob.pair_add(alice_id["echo1"].as_str().unwrap(), Some("อลิซ"))
        .expect("bob pair alice");

    bob.start_listen().expect("bob start listen");

    let net_status: Value =
        serde_json::from_str(&bob.network_status_json()).expect("bob network_status_json");
    let bound_addrs = net_status["boundAddrs"]
        .as_array()
        .expect("boundAddrs array");
    let target_v4 = bound_addrs
        .iter()
        .filter_map(|v| v.as_str())
        .filter_map(|s| s.parse::<std::net::SocketAddr>().ok())
        .find(|a| a.is_ipv4())
        .expect("Bob must bind an IPv4 UDP socket");
    let send_addr = if target_v4.ip().is_unspecified() {
        std::net::SocketAddr::from((std::net::Ipv4Addr::LOCALHOST, target_v4.port()))
    } else {
        target_v4
    };

    let udp = std::net::UdpSocket::bind("127.0.0.1:0").expect("bind attacker udp socket");
    for i in 0u8..10 {
        let mut pkt = vec![0u8; 1200];
        pkt[0] = 0xc0; // Long Header, Initial, 1-byte PN length
        pkt[1..5].copy_from_slice(&[0x00, 0x00, 0x00, 0x01]); // QUIC v1
        pkt[5] = 8; // DCID len
        for b in &mut pkt[6..14] {
            *b = 0xaa ^ i;
        }
        pkt[14] = 8; // SCID len
        for b in &mut pkt[15..23] {
            *b = 0x55 ^ i;
        }
        pkt[23] = 0; // Token len = 0
        // 2-byte QUIC varint length for remaining payload (1200 - 26 = 1174 = 0x4496)
        let remaining = (1200 - 26) as u16;
        let len_encoded = 0x4000u16 | remaining;
        pkt[24..26].copy_from_slice(&len_encoded.to_be_bytes());
        for (idx, b) in pkt[26..].iter_mut().enumerate() {
            *b = ((idx as u8).wrapping_mul(31)).wrapping_add(i);
        }
        udp.send_to(&pkt, send_addr)
            .expect("send malformed QUIC Initial packet");
    }

    std::thread::sleep(Duration::from_millis(500));
    let raw_events = bob.poll_events_json();
    let events: Vec<EngineEvent> =
        serde_json::from_str(&raw_events).expect("parse Bob EngineEvents");
    let error_count = events
        .iter()
        .filter(|e| matches!(e, EngineEvent::Error { .. }))
        .count();
    let diag_count = events
        .iter()
        .filter(|e| matches!(e, EngineEvent::Diagnostic { .. }))
        .count();
    assert_eq!(error_count, 0, "malformed QUIC Initial packets must not emit EngineEvent::Error");
    assert!(
        diag_count <= 1,
        "diagnostic events must be rate-limited (got {})",
        diag_count
    );

    alice
        .send_direct_text("บ็อบ", "ping after udp noise")
        .expect("Alice send_direct_text must succeed after malformed UDP packets");

    let dm = poll_until_event(&bob, Duration::from_secs(20), |ev| {
        matches!(ev, EngineEvent::DirectMessage { .. })
    });
    match dm {
        EngineEvent::DirectMessage { text, .. } => {
            assert_eq!(text, "ping after udp noise");
        }
        other => panic!("expected DirectMessage, got {:?}", other),
    }

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_dial_ringing_event_without_caller_tune() {
    let base = temp_engine_dir("dial_ringing_no_tune");
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");

    let alice = std::sync::Arc::new(TalkEngine::new(alice_dir.clone()).expect("alice engine"));
    let bob = TalkEngine::new(bob_dir.clone()).expect("bob engine");

    let alice_id: Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("alice init")).unwrap();
    let bob_id: Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("bob init")).unwrap();

    alice
        .pair_add(bob_id["echo1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("alice pair bob");
    bob.pair_add(alice_id["echo1"].as_str().unwrap(), Some("อลิซ"))
        .expect("bob pair alice");

    bob.start_listen().expect("bob start listen");

    let alice_dial = std::sync::Arc::clone(&alice);
    let dial_thread = std::thread::spawn(move || alice_dial.dial_contact("บ็อบ"));

    let _ = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });

    let ring_ev = poll_until_event(&alice, Duration::from_secs(15), |ev| {
        matches!(ev, EngineEvent::DialRinging { .. })
    });
    match ring_ev {
        EngineEvent::DialRinging {
            remote_early_media, ..
        } => {
            assert!(!remote_early_media, "expected remote_early_media == false");
        }
        other => panic!("expected DialRinging, got {:?}", other),
    }

    bob.accept_incoming().expect("bob accept");
    dial_thread.join().expect("join dial").expect("dial ok");

    let _ = poll_until_event(&alice, Duration::from_secs(15), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });

    alice.hangup().expect("alice hangup");
    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_remote_caller_tune_e2e_then_live_voice() {
    let base = temp_engine_dir("remote_caller_tune");
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");
    let tune_path = base.join("caller_tune.pcm");

    // 20 frames * 640 bytes = 12,800 bytes of 440 Hz PCM16 LE
    let mut tune_bytes = Vec::with_capacity(20 * 640);
    for idx in 0..20usize {
        tune_bytes.extend_from_slice(&sine_pcm16_le_frame(idx));
    }
    fs::write(&tune_path, &tune_bytes).expect("write temp caller tune PCM");

    let alice = std::sync::Arc::new(TalkEngine::new(alice_dir.clone()).expect("alice engine"));
    let bob = TalkEngine::new(bob_dir.clone()).expect("bob engine");

    let alice_id: Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("alice init")).unwrap();
    let bob_id: Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("bob init")).unwrap();

    alice
        .pair_add(bob_id["echo1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("alice pair bob");
    bob.pair_add(alice_id["echo1"].as_str().unwrap(), Some("อลิซ"))
        .expect("bob pair alice");

    bob.start_listen().expect("bob start listen");

    let alice_dial = std::sync::Arc::clone(&alice);
    let dial_thread = std::thread::spawn(move || alice_dial.dial_contact("บ็อบ"));

    let _ = poll_until_event(&bob, Duration::from_secs(30), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });

    let started = bob
        .start_incoming_caller_tune_file(tune_path.to_str().unwrap())
        .expect("start_incoming_caller_tune_file ok");
    assert!(started, "caller tune must start for ORDER-AH caller");

    let mut saw_early_media = false;
    let ring_deadline = Instant::now() + Duration::from_secs(15);
    while Instant::now() < ring_deadline && !saw_early_media {
        let raw = alice.poll_events_json();
        let events: Vec<EngineEvent> = serde_json::from_str(&raw).expect("valid JSON");
        for ev in events {
            if matches!(
                ev,
                EngineEvent::DialRinging {
                    remote_early_media: true,
                    ..
                }
            ) {
                saw_early_media = true;
                break;
            }
        }
        if !saw_early_media {
            std::thread::sleep(Duration::from_millis(15));
        }
    }
    assert!(
        saw_early_media,
        "Alice must receive DialRinging {{ remote_early_media: true }}"
    );

    let mut non_silent_frame = None;
    let frame_deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < frame_deadline && non_silent_frame.is_none() {
        if let Some(frame) = alice.pop_early_media_frame() {
            assert_eq!(frame.len(), 640);
            if pcm16_le_rms(&frame) > 100.0 {
                non_silent_frame = Some(frame);
                break;
            }
        } else {
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    assert!(
        non_silent_frame.is_some(),
        "Alice must receive at least one non-silent 640B early-media frame"
    );

    // Bob accepts -> transition cleanly into live voice with monotonic nonce/seq
    bob.accept_incoming().expect("bob accept after caller tune");
    dial_thread
        .join()
        .expect("join dial")
        .expect("dial succeeds");

    let _ = poll_until_event(&alice, Duration::from_secs(15), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    let _ = poll_until_event(&bob, Duration::from_secs(15), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });

    for seq in 0usize..10 {
        let f = sine_pcm16_le_frame(seq);
        bob.send_voice_frame(&f)
            .expect("bob send live voice after early media");
        std::thread::sleep(Duration::from_millis(5));
    }

    let mut alice_live = 0usize;
    let live_deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < live_deadline && alice_live < 5 {
        if let Some(f) = alice.pop_voice_frame() {
            assert_eq!(f.len(), 640);
            alice_live += 1;
        } else {
            std::thread::sleep(Duration::from_millis(10));
        }
    }
    assert!(
        alice_live >= 5,
        "Alice must receive live voice frames after early media (got {})",
        alice_live
    );

    alice.hangup().expect("alice hangup");
    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_caller_tune_file_validation() {
    let base = temp_engine_dir("caller_tune_validation");
    let engine = TalkEngine::new(base.clone()).expect("create engine");

    assert!(engine.start_incoming_caller_tune_file("").is_err());
    assert!(engine.start_incoming_caller_tune_file("   ").is_err());
    assert!(engine
        .start_incoming_caller_tune_file(base.join("missing.pcm").to_str().unwrap())
        .is_err());

    let short_path = base.join("short.pcm");
    fs::write(&short_path, vec![0u8; 639]).expect("write short pcm");
    assert!(engine
        .start_incoming_caller_tune_file(short_path.to_str().unwrap())
        .is_err());

    drop(engine);
    let _ = fs::remove_dir_all(&base);
}
