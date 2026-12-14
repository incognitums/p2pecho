//! End-to-end 2-peer integration test exercising `TalkEngine` (Android/FFI facade):
//! `init_identity` -> `whoami_json` -> `pair_add` -> `start_listen` -> `dial_contact` ->
//! `IncomingCall` -> `accept_incoming` -> `Connected` -> Thai UTF-8 `send_chat` ->
//! 20 encrypted voice frames (`send_voice_frame` / `pop_voice_frame`) ->
//! `trigger_rekey` (`epoch: 1`) -> `hangup`.

use p2ptalk::{EngineEvent, TalkEngine};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, Instant};

fn temp_engine_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2ptalk_eng_{}_{}", prefix, hex::encode(rnd)));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn poll_until_event<F>(engine: &TalkEngine, timeout: Duration, mut pred: F) -> EngineEvent
where
    F: FnMut(&EngineEvent) -> bool,
{
    let deadline = Instant::now() + timeout;
    loop {
        let raw = engine.poll_events_json();
        let events: Vec<EngineEvent> = serde_json::from_str(&raw).expect("valid EngineEvent JSON");
        for ev in events {
            if pred(&ev) {
                return ev;
            }
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for expected EngineEvent"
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

    let alice_talk1 = alice_whoami["talk1"]
        .as_str()
        .expect("Alice talk1 string");
    let bob_talk1 = bob_whoami["talk1"]
        .as_str()
        .expect("Bob talk1 string");
    assert!(alice_talk1.starts_with("TALK1."));
    assert!(bob_talk1.starts_with("TALK1."));

    // 2. Mutual pairing via pair_add
    alice
        .pair_add(bob_talk1, None)
        .expect("Alice pair_add Bob");
    bob.pair_add(alice_talk1, None)
        .expect("Bob pair_add Alice");

    // 3. Bob starts listening -> Alice dials "บ็อบ"
    bob.start_listen().expect("Bob start_listen");

    let dial_handle = std::thread::spawn(move || {
        alice.dial_contact("บ็อบ").expect("Alice dial Bob");
        alice
    });

    // 4. Bob receives IncomingCall event -> Bob accepts incoming call
    let incoming_ev = poll_until_event(&bob, Duration::from_secs(15), |ev| {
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
    let bob_conn = poll_until_event(&bob, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    let alice_conn = poll_until_event(&alice, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::Connected { .. })
    });
    assert!(matches!(
        bob_conn,
        EngineEvent::Connected { epoch: 0, .. }
    ));
    assert!(matches!(
        alice_conn,
        EngineEvent::Connected { epoch: 0, .. }
    ));

    // 6. Alice sends Thai UTF-8 chat -> Bob receives exact text
    alice
        .send_chat("สวัสดีจาก Android 🔐")
        .expect("Alice send Thai chat");
    let chat_ev = poll_until_event(&bob, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::Chat { .. })
    });
    match chat_ev {
        EngineEvent::Chat { text, .. } => {
            assert_eq!(text, "สวัสดีจาก Android 🔐");
        }
        other => panic!("expected Chat event, got {:?}", other),
    }

    // 7. Alice sends 20 encrypted voice frames -> Bob pops all 20 frames in order
    for seq in 0u8..20 {
        let mut pcm_bytes = vec![0u8; 640];
        pcm_bytes[0] = seq;
        pcm_bytes[639] = 255 - seq;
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
        assert_eq!(frame[0], idx as u8);
        assert_eq!(frame[639], 255 - (idx as u8));
    }

    // 8. Alice triggers mid-call REKEY -> both observe Rekeyed { epoch: 1 }
    let new_epoch = alice.trigger_rekey().expect("Alice trigger_rekey");
    assert_eq!(new_epoch, 1);

    let alice_rekey = poll_until_event(&alice, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::Rekeyed { .. })
    });
    let bob_rekey = poll_until_event(&bob, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::Rekeyed { .. })
    });
    assert_eq!(alice_rekey, EngineEvent::Rekeyed { epoch: 1 });
    assert_eq!(bob_rekey, EngineEvent::Rekeyed { epoch: 1 });

    // 9. Alice hangs up -> Bob observes Hangup
    alice.hangup().expect("Alice hangup");
    let bob_hangup = poll_until_event(&bob, Duration::from_secs(10), |ev| {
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
        .pair_add(bob_id["talk1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("alice pair bob");
    bob.pair_add(alice_id["talk1"].as_str().unwrap(), Some("อลิซ"))
        .expect("bob pair alice");

    bob.start_listen().expect("bob start listen");

    let alice = std::sync::Arc::new(alice);
    let alice_dial = std::sync::Arc::clone(&alice);
    let dial_thread = std::thread::spawn(move || alice_dial.dial_contact("บ็อบ"));

    // Wait until Bob is ringing.
    let incoming = poll_until_event(&bob, Duration::from_secs(10), |ev| {
        matches!(ev, EngineEvent::IncomingCall { .. })
    });
    assert!(matches!(incoming, EngineEvent::IncomingCall { .. }));

    // Caller cancels before Bob accepts.
    alice.hangup().expect("alice cancel dial");
    let dial_res = dial_thread.join().expect("dial thread joined");
    assert!(dial_res.is_err(), "cancelled dial should return Err");

    // Bob must receive Hangup automatically and pending incoming call must be cleared.
    let bob_hangup = poll_until_event(&bob, Duration::from_secs(10), |ev| {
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
