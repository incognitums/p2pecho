//! End-to-end integration tests for J1:
//! - Direct PQ-Hybrid UTF-8 Thai + Emoji messaging without triggering `IncomingCall`
//! - Offline pending outbox queuing (`status = "pending"`) and `flush_outbox` catch-up (`status = "sent"`)
//! - Constant-RAM streaming file transfer (`<= 64 KiB` chunks) with Thai UTF-8 filenames,
//!   end-to-end `SHA-256` verification, and path traversal guard (`sanitize_filename`).

use p2ptalk::{sanitize_filename, ChatRecord, EngineEvent, TalkEngine};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

fn temp_test_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2ptalk_j1_{}_{}", prefix, hex::encode(rnd)));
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
            assert!(
                !matches!(ev, EngineEvent::IncomingCall { .. }),
                "silent direct chat/file must NEVER emit IncomingCall, got {:?}",
                ev
            );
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

fn setup_paired_peers(base: &Path) -> (TalkEngine, String, TalkEngine, String) {
    let alice_dir = base.join("alice");
    let bob_dir = base.join("bob");
    let alice = TalkEngine::new(alice_dir).expect("create Alice engine");
    let bob = TalkEngine::new(bob_dir).expect("create Bob engine");

    let alice_id: Value =
        serde_json::from_str(&alice.init_identity("อลิซ", None).expect("Alice init")).unwrap();
    let bob_id: Value =
        serde_json::from_str(&bob.init_identity("บ็อบ", None).expect("Bob init")).unwrap();

    let alice_fp = alice_id["fingerprint"].as_str().unwrap().to_string();
    let bob_fp = bob_id["fingerprint"].as_str().unwrap().to_string();

    alice
        .pair_add(bob_id["talk1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("Alice pair Bob");
    bob.pair_add(alice_id["talk1"].as_str().unwrap(), Some("อลิซ"))
        .expect("Bob pair Alice");

    (alice, alice_fp, bob, bob_fp)
}

#[test]
fn test_direct_text_thai_emoji_without_ringing() {
    let base = temp_test_dir("direct_text");
    let (alice, alice_fp, bob, bob_fp) = setup_paired_peers(&base);

    bob.start_listen().expect("Bob start_listen");

    let msg_text = "สวัสดีครับ 😊🔥 ไม่ต้องโทรก็ส่งได้";
    let sent_json = alice
        .send_direct_text("บ็อบ", msg_text)
        .expect("Alice send_direct_text");
    let sent_rec: ChatRecord = serde_json::from_str(&sent_json).expect("parse ChatRecord");
    assert_eq!(sent_rec.direction, "out");
    assert_eq!(sent_rec.kind, "text");
    assert_eq!(sent_rec.text.as_deref(), Some(msg_text));
    assert_eq!(sent_rec.status, "sent");

    let ev = poll_until_event(&bob, Duration::from_secs(15), |e| {
        matches!(e, EngineEvent::DirectMessage { .. })
    });

    match ev {
        EngineEvent::DirectMessage {
            id,
            peer_fingerprint,
            peer_name,
            text,
            ..
        } => {
            assert_eq!(id, sent_rec.id);
            assert_eq!(peer_fingerprint, alice_fp);
            assert_eq!(peer_name, "อลิซ");
            assert_eq!(text, msg_text);
        }
        other => panic!("expected DirectMessage, got {:?}", other),
    }

    // Verify JSONL chat history on both Alice and Bob match identically
    let alice_hist: Vec<ChatRecord> = serde_json::from_str(
        &alice
            .get_chat_history_json(&bob_fp, 50)
            .expect("Alice get_chat_history_json"),
    )
    .expect("parse Alice history");
    let bob_hist: Vec<ChatRecord> = serde_json::from_str(
        &bob.get_chat_history_json(&alice_fp, 50)
            .expect("Bob get_chat_history_json"),
    )
    .expect("parse Bob history");

    assert_eq!(alice_hist.len(), 1);
    assert_eq!(bob_hist.len(), 1);
    assert_eq!(alice_hist[0].id, bob_hist[0].id);
    assert_eq!(alice_hist[0].text.as_deref(), Some(msg_text));
    assert_eq!(bob_hist[0].text.as_deref(), Some(msg_text));
    assert_eq!(alice_hist[0].status, "sent");
    assert_eq!(bob_hist[0].status, "received");

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_direct_text_offline_outbox_and_flush() {
    let base = temp_test_dir("outbox_flush");
    let (alice, alice_fp, bob, bob_fp) = setup_paired_peers(&base);

    // Bob has NOT called start_listen() yet -> offline / unreachable
    let msg1 = "ข้อความออฟไลน์ 1 📩";
    let msg2 = "ข้อความออฟไลน์ 2 🚀";

    let rec1: ChatRecord = serde_json::from_str(
        &alice
            .send_direct_text("บ็อบ", msg1)
            .expect("queue offline msg1"),
    )
    .unwrap();
    let rec2: ChatRecord = serde_json::from_str(
        &alice
            .send_direct_text("บ็อบ", msg2)
            .expect("queue offline msg2"),
    )
    .unwrap();

    assert_eq!(rec1.status, "pending");
    assert_eq!(rec2.status, "pending");

    // Bob comes online and starts listening
    bob.start_listen().expect("Bob start_listen");

    // Alice flushes pending outbox to Bob
    let flushed = alice.flush_outbox("บ็อบ").expect("Alice flush_outbox");
    assert_eq!(flushed, 2, "both pending messages must be flushed");

    // Bob receives both DirectMessage events without ringing
    let mut received_texts = Vec::new();
    for _ in 0..2 {
        let ev = poll_until_event(&bob, Duration::from_secs(15), |e| {
            matches!(e, EngineEvent::DirectMessage { .. })
        });
        if let EngineEvent::DirectMessage { text, .. } = ev {
            received_texts.push(text);
        }
    }
    assert_eq!(received_texts, vec![msg1.to_string(), msg2.to_string()]);

    // Verify Alice's JSONL records updated from "pending" -> "sent"
    let alice_hist: Vec<ChatRecord> = serde_json::from_str(
        &alice
            .get_chat_history_json(&bob_fp, 50)
            .expect("Alice history"),
    )
    .unwrap();
    assert_eq!(alice_hist.len(), 2);
    assert!(alice_hist.iter().all(|r| r.status == "sent"));

    let bob_hist: Vec<ChatRecord> = serde_json::from_str(
        &bob.get_chat_history_json(&alice_fp, 50)
            .expect("Bob history"),
    )
    .unwrap();
    assert_eq!(bob_hist.len(), 2);
    assert!(bob_hist.iter().all(|r| r.status == "received"));

    // Subsequent flush_outbox should be a no-op returning 0
    assert_eq!(alice.flush_outbox("บ็อบ").unwrap(), 0);

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_direct_streaming_file_thai_name_and_traversal_guard() {
    // 1. Unit assertions on sanitize_filename path traversal guard
    let sanitized_posix = sanitize_filename("../../evil/secret.txt");
    assert_eq!(sanitized_posix, "secret.txt");
    assert!(!sanitized_posix.contains(".."));
    assert!(!sanitized_posix.contains('/'));
    assert!(!sanitized_posix.contains('\\'));

    let sanitized_win = sanitize_filename(r"C:\Windows\System32\..\..\evil\ลับสุดยอด.pdf");
    assert_eq!(sanitized_win, "ลับสุดยอด.pdf");
    assert!(!sanitized_win.contains(".."));
    assert!(!sanitized_win.contains('\\'));

    assert_eq!(sanitize_filename("../../.."), "file.bin");
    assert_eq!(sanitize_filename("\0\r\n"), "file.bin");

    // 2. End-to-end ~200 KiB multi-chunk streaming transfer with Thai UTF-8 filename
    let base = temp_test_dir("streaming_file");
    let (alice, alice_fp, bob, bob_fp) = setup_paired_peers(&base);

    let src_dir = base.join("src_files");
    fs::create_dir_all(&src_dir).expect("create src_files");
    let thai_filename = "เอกสารทดสอบ_ไทย.bin";
    let src_file = src_dir.join(thai_filename);

    // 205 KiB (> 3 x 64 KiB chunks) deterministic pseudo-random payload
    let payload_len = 205 * 1024 + 137;
    let mut file_bytes = vec![0u8; payload_len];
    for (i, b) in file_bytes.iter_mut().enumerate() {
        *b = ((i * 31 + 17) & 0xFF) as u8;
    }
    fs::write(&src_file, &file_bytes).expect("write ~200 KiB test file");

    let expected_sha256 = hex::encode(Sha256::digest(&file_bytes));

    bob.start_listen().expect("Bob start_listen");

    let sent_json = alice
        .send_direct_file("บ็อบ", src_file.to_str().unwrap())
        .expect("Alice send_direct_file");
    let sent_rec: ChatRecord = serde_json::from_str(&sent_json).expect("parse sent file record");
    assert_eq!(sent_rec.kind, "file");
    assert_eq!(sent_rec.file_name.as_deref(), Some(thai_filename));
    assert_eq!(sent_rec.file_size, Some(payload_len as u64));
    assert_eq!(sent_rec.sha256.as_deref(), Some(expected_sha256.as_str()));
    assert_eq!(sent_rec.status, "sent");

    let ev = poll_until_event(&bob, Duration::from_secs(15), |e| {
        matches!(e, EngineEvent::DirectFileReceived { .. })
    });

    let bob_recv_dir = fs::canonicalize(base.join("bob").join("received_files"))
        .expect("canonicalize Bob received_files");

    match ev {
        EngineEvent::DirectFileReceived {
            id,
            peer_fingerprint,
            peer_name,
            file_name,
            file_path,
            file_size,
            sha256,
            ..
        } => {
            assert_eq!(id, sent_rec.id);
            assert_eq!(peer_fingerprint, alice_fp);
            assert_eq!(peer_name, "อลิซ");
            assert_eq!(file_name, thai_filename);
            assert_eq!(file_size, payload_len as u64);
            assert_eq!(sha256, expected_sha256);

            let saved_path = PathBuf::from(&file_path);
            assert!(saved_path.exists(), "received file must exist on disk");
            assert!(
                saved_path.starts_with(&bob_recv_dir),
                "received file {:?} must reside inside {:?}",
                saved_path,
                bob_recv_dir
            );

            let disk_bytes = fs::read(&saved_path).expect("read received file");
            assert_eq!(disk_bytes.len(), payload_len);
            let disk_sha256 = hex::encode(Sha256::digest(&disk_bytes));
            assert_eq!(disk_sha256, expected_sha256);
        }
        other => panic!("expected DirectFileReceived, got {:?}", other),
    }

    // Verify JSONL chat history on both sides recorded the file transfer
    let alice_hist: Vec<ChatRecord> = serde_json::from_str(
        &alice
            .get_chat_history_json(&bob_fp, 20)
            .expect("Alice history"),
    )
    .unwrap();
    let bob_hist: Vec<ChatRecord> = serde_json::from_str(
        &bob.get_chat_history_json(&alice_fp, 20)
            .expect("Bob history"),
    )
    .unwrap();
    assert_eq!(alice_hist.len(), 1);
    assert_eq!(bob_hist.len(), 1);
    assert_eq!(alice_hist[0].sha256.as_deref(), Some(expected_sha256.as_str()));
    assert_eq!(bob_hist[0].sha256.as_deref(), Some(expected_sha256.as_str()));

    bob.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}
