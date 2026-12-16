//! End-to-end integration tests for J1:
//! - Direct PQ-Hybrid UTF-8 Thai + Emoji messaging without triggering `IncomingCall`
//! - Offline pending outbox queuing (`status = "pending"`) and `flush_outbox` catch-up (`status = "sent"`)
//! - Constant-RAM streaming file transfer (`<= 64 KiB` chunks) with Thai UTF-8 filenames,
//!   end-to-end `SHA-256` verification, and path traversal guard (`sanitize_filename`).

use p2pecho::{
    append_record, clear_peer_history, load_history, prune_expired_messages, sanitize_filename,
    ChatRecord, DirectTextPayload, EngineEvent, TalkEngine,
};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

fn temp_test_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_j1_{}_{}", prefix, hex::encode(rnd)));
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
        .pair_add(bob_id["echo1"].as_str().unwrap(), Some("บ็อบ"))
        .expect("Alice pair Bob");
    bob.pair_add(alice_id["echo1"].as_str().unwrap(), Some("อลิซ"))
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

#[test]
fn test_clear_peer_history_removes_jsonl_and_safe_received_files_only() {
    let base = temp_test_dir("clear_history");
    let state_dir = base.join("state");
    let recv_dir = state_dir.join("received_files");
    let outside_dir = base.join("outside_secret");
    fs::create_dir_all(&recv_dir).expect("create received_files");
    fs::create_dir_all(&outside_dir).expect("create outside_dir");

    let peer_a = "11".repeat(32);
    let peer_b = "22".repeat(32);

    let safe_file_a = recv_dir.join("peer_a_photo.jpg");
    fs::write(&safe_file_a, b"safe-a-data").expect("write safe_file_a");

    let outside_file = outside_dir.join("do_not_delete.txt");
    fs::write(&outside_file, b"must-survive").expect("write outside_file");

    let safe_file_b = recv_dir.join("peer_b_doc.pdf");
    fs::write(&safe_file_b, b"safe-b-data").expect("write safe_file_b");

    // Record 1 for Peer A: valid received file inside received_files/
    append_record(
        &state_dir,
        &ChatRecord {
            id: "a-1".to_string(),
            peer_fingerprint: peer_a.clone(),
            direction: "in".to_string(),
            kind: "file".to_string(),
            text: None,
            file_name: Some("peer_a_photo.jpg".to_string()),
            file_path: Some(safe_file_a.to_string_lossy().into_owned()),
            file_size: Some(11),
            sha256: None,
            ts: 1_700_000_100,
            status: "received".to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        },
    )
    .expect("append a-1");

    // Record 2 for Peer A: malicious / external path outside received_files/
    append_record(
        &state_dir,
        &ChatRecord {
            id: "a-2".to_string(),
            peer_fingerprint: peer_a.clone(),
            direction: "out".to_string(),
            kind: "file".to_string(),
            text: None,
            file_name: Some("do_not_delete.txt".to_string()),
            file_path: Some(outside_file.to_string_lossy().into_owned()),
            file_size: Some(12),
            sha256: None,
            ts: 1_700_000_101,
            status: "sent".to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        },
    )
    .expect("append a-2");

    // Record 1 for Peer B
    append_record(
        &state_dir,
        &ChatRecord {
            id: "b-1".to_string(),
            peer_fingerprint: peer_b.clone(),
            direction: "in".to_string(),
            kind: "file".to_string(),
            text: None,
            file_name: Some("peer_b_doc.pdf".to_string()),
            file_path: Some(safe_file_b.to_string_lossy().into_owned()),
            file_size: Some(11),
            sha256: None,
            ts: 1_700_000_102,
            status: "received".to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        },
    )
    .expect("append b-1");

    let removed = clear_peer_history(&state_dir, &peer_a).expect("clear peer_a");
    assert_eq!(removed, 2);
    assert!(
        load_history(&state_dir, &peer_a, 0)
            .expect("load peer_a")
            .is_empty(),
        "peer A chat history must be empty"
    );
    assert!(
        !safe_file_a.exists(),
        "received file inside received_files/ must be deleted"
    );
    assert!(
        outside_file.exists(),
        "file outside received_files/ must NEVER be deleted"
    );

    // Peer B history and received file must remain untouched
    let peer_b_hist = load_history(&state_dir, &peer_b, 0).expect("load peer_b");
    assert_eq!(peer_b_hist.len(), 1);
    assert!(safe_file_b.exists());

    // Clearing again when already absent returns 0
    assert_eq!(clear_peer_history(&state_dir, &peer_a).unwrap(), 0);

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_prune_expired_messages_keeps_fresh_and_removes_expired() {
    let base = temp_test_dir("prune_expired");
    let state_dir = base.join("state");
    let recv_dir = state_dir.join("received_files");
    fs::create_dir_all(&recv_dir).expect("create received_files");

    let peer_fp = "33".repeat(32);
    let old_file = recv_dir.join("old_voice.m4a");
    let fresh_file = recv_dir.join("fresh_photo.png");
    fs::write(&old_file, b"old-audio").expect("write old_file");
    fs::write(&fresh_file, b"fresh-img").expect("write fresh_file");

    let now_secs = 1_700_010_000u64;

    // Expired record (2 hours old)
    append_record(
        &state_dir,
        &ChatRecord {
            id: "old-1".to_string(),
            peer_fingerprint: peer_fp.clone(),
            direction: "in".to_string(),
            kind: "file".to_string(),
            text: None,
            file_name: Some("old_voice.m4a".to_string()),
            file_path: Some(old_file.to_string_lossy().into_owned()),
            file_size: Some(9),
            sha256: None,
            ts: now_secs - 7200,
            status: "received".to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        },
    )
    .expect("append old-1");

    // Fresh record (10 minutes old)
    append_record(
        &state_dir,
        &ChatRecord {
            id: "fresh-1".to_string(),
            peer_fingerprint: peer_fp.clone(),
            direction: "in".to_string(),
            kind: "file".to_string(),
            text: Some("ข้อความใหม่".to_string()),
            file_name: Some("fresh_photo.png".to_string()),
            file_path: Some(fresh_file.to_string_lossy().into_owned()),
            file_size: Some(9),
            sha256: None,
            ts: now_secs - 600,
            status: "received".to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        },
    )
    .expect("append fresh-1");

    // max_age_secs == 0 must be a no-op
    assert_eq!(
        prune_expired_messages(&state_dir, &peer_fp, 0, now_secs).expect("ttl 0"),
        0
    );
    assert_eq!(load_history(&state_dir, &peer_fp, 0).unwrap().len(), 2);

    // max_age_secs == 3600 (1 hour) prunes old-1 and keeps fresh-1
    let pruned =
        prune_expired_messages(&state_dir, &peer_fp, 3600, now_secs).expect("prune 3600");
    assert_eq!(pruned, 1);
    assert!(!old_file.exists(), "expired received file must be deleted");
    assert!(fresh_file.exists(), "fresh received file must remain");

    let remaining = load_history(&state_dir, &peer_fp, 0).expect("load remaining");
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].id, "fresh-1");

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn test_direct_text_reply_quote_online_offline_outbox_and_v030_compat() {
    // 1. Backward compatibility with v0.3.0 wire payload (no replyToId / replyToPreview)
    let legacy_wire = r#"{"id":"legacy-030","text":"สวัสดี v0.3.0","ts":1700000500}"#;
    let parsed_legacy: DirectTextPayload =
        serde_json::from_str(legacy_wire).expect("parse v0.3.0 DirectTextPayload");
    assert_eq!(parsed_legacy.id, "legacy-030");
    assert_eq!(parsed_legacy.reply_to_id, None);
    assert_eq!(parsed_legacy.reply_to_preview, None);
    let reserialized = serde_json::to_string(&parsed_legacy).expect("serialize legacy payload");
    assert!(!reserialized.contains("replyToId"));
    assert!(!reserialized.contains("replyToPreview"));

    // 2. End-to-end online + offline outbox reply/quote with >120 Thai UTF-8 chars clamping
    let base = temp_test_dir("reply_quote");
    let (alice, alice_fp, bob, bob_fp) = setup_paired_peers(&base);

    let long_thai_quote = "ก".repeat(150);
    let expected_clamped_quote = "ก".repeat(120);

    // Offline reply queued in Alice's outbox while Bob is offline
    let queued_rec: ChatRecord = serde_json::from_str(
        &alice
            .send_direct_text_with_reply(
                "บ็อบ",
                "ตอบกลับตอนออฟไลน์ 💬",
                Some("orig-msg-001"),
                Some(&long_thai_quote),
            )
            .expect("queue offline reply"),
    )
    .expect("parse queued reply ChatRecord");
    assert_eq!(queued_rec.status, "pending");
    assert_eq!(queued_rec.reply_to_id.as_deref(), Some("orig-msg-001"));
    assert_eq!(
        queued_rec.reply_to_preview.as_deref(),
        Some(expected_clamped_quote.as_str())
    );

    // Bob comes online and Alice flushes outbox
    bob.start_listen().expect("Bob start_listen");
    let flushed = alice.flush_outbox("บ็อบ").expect("flush offline reply");
    assert_eq!(flushed, 1);

    let ev1 = poll_until_event(&bob, Duration::from_secs(15), |e| {
        matches!(e, EngineEvent::DirectMessage { .. })
    });
    match ev1 {
        EngineEvent::DirectMessage {
            id,
            peer_fingerprint,
            text,
            reply_to_id,
            reply_to_preview,
            ..
        } => {
            assert_eq!(id, queued_rec.id);
            assert_eq!(peer_fingerprint, alice_fp);
            assert_eq!(text, "ตอบกลับตอนออฟไลน์ 💬");
            assert_eq!(reply_to_id.as_deref(), Some("orig-msg-001"));
            assert_eq!(
                reply_to_preview.as_deref(),
                Some(expected_clamped_quote.as_str())
            );
        }
        other => panic!("expected DirectMessage with reply metadata, got {:?}", other),
    }

    // Online direct reply from Bob back to Alice
    alice.start_listen().expect("Alice start_listen");
    let online_reply: ChatRecord = serde_json::from_str(
        &bob.send_direct_text_with_reply(
            "อลิซ",
            "รับทราบครับ ✅",
            Some(&queued_rec.id),
            Some("ตอบกลับตอนออฟไลน์ 💬"),
        )
        .expect("Bob send online reply"),
    )
    .expect("parse online reply");
    assert_eq!(online_reply.status, "sent");
    assert_eq!(
        online_reply.reply_to_id.as_deref(),
        Some(queued_rec.id.as_str())
    );

    let ev2 = poll_until_event(&alice, Duration::from_secs(15), |e| {
        matches!(e, EngineEvent::DirectMessage { .. })
    });
    match ev2 {
        EngineEvent::DirectMessage {
            peer_fingerprint,
            text,
            reply_to_id,
            reply_to_preview,
            ..
        } => {
            assert_eq!(peer_fingerprint, bob_fp);
            assert_eq!(text, "รับทราบครับ ✅");
            assert_eq!(reply_to_id.as_deref(), Some(queued_rec.id.as_str()));
            assert_eq!(reply_to_preview.as_deref(), Some("ตอบกลับตอนออฟไลน์ 💬"));
        }
        other => panic!("expected DirectMessage reply on Alice, got {:?}", other),
    }

    bob.stop_listen();
    alice.stop_listen();
    drop(alice);
    drop(bob);
    let _ = fs::remove_dir_all(&base);
}
