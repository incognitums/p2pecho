//! Security, tamper-resistance, AAD-binding, and v0.3.0->v0.3.1 migration tests for
//! encrypted at-rest `contacts.json` (`P2PECHO_CT1\x01`) and `chats/<peer_fp>.jsonl` (`ENC1.`).

use p2pecho::{
    append_record, append_record_with_key, clear_peer_history_with_key, delete_message_with_key,
    list_pending_outbox_with_key, load_history_with_key, prune_expired_messages_with_key,
    update_status_with_key, ChatRecord, ContactRecord, ContactStore, PairingBundle, StorageError,
    StoredIdentity, TalkEngine,
};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;

fn temp_enc_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_enc_{}_{}", prefix, hex::encode(rnd)));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn make_contact(name: &str, alias: Option<&str>, direct_addr: Option<&str>) -> ContactRecord {
    let mut psk = [0u8; 32];
    let mut fp = [0u8; 32];
    let mut ep_seed = [0u8; 32];
    getrandom::fill(&mut psk).expect("rng");
    getrandom::fill(&mut fp).expect("rng");
    getrandom::fill(&mut ep_seed).expect("rng");
    let sk = iroh::SecretKey::from_bytes(&ep_seed);
    let ep_id = *sk.public().as_bytes();
    let bundle = PairingBundle::new(
        psk,
        fp,
        ep_id,
        direct_addr.map(str::to_string),
        name.to_string(),
    );
    ContactRecord::from_pairing_bundle(&bundle, alias)
}

fn make_msg(id: &str, peer_fp: &str, dir: &str, text: &str, ts: u64, status: &str) -> ChatRecord {
    ChatRecord {
        id: id.to_string(),
        peer_fingerprint: peer_fp.to_string(),
        direction: dir.to_string(),
        kind: "text".to_string(),
        text: Some(text.to_string()),
        file_name: None,
        file_path: None,
        file_size: None,
        sha256: None,
        ts,
        status: status.to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    }
}

#[test]
fn test_contacts_encrypted_at_rest_roundtrip_and_no_plaintext_leak() {
    let dir = temp_enc_dir("contacts_rt");
    let id = StoredIdentity::generate("สมชาย").expect("gen id");
    let key = id.derive_storage_key();

    // Key derivation must be independent of display_name
    let mut id_renamed = id.clone();
    id_renamed.display_name = "ชื่อใหม่ที่ไม่กระทบคีย์".to_string();
    assert_eq!(*id.derive_storage_key(), *id_renamed.derive_storage_key());

    let c1 = make_contact(
        "SecretFriendAlpha",
        Some("เพื่อนลับ"),
        Some("10.20.30.40:5555"),
    );
    let c2 = make_contact("SecretFriendBeta", None, None);

    let store = ContactStore::from_state_dir_with_key(&dir, *key);
    store.add_or_update(c1.clone()).expect("add c1");
    store.add_or_update(c2.clone()).expect("add c2");

    let contacts_path = dir.join("contacts.json");
    let raw = fs::read(&contacts_path).expect("read contacts.json");
    assert!(raw.starts_with(b"P2PECHO_CT1\x01"));
    let lossy = String::from_utf8_lossy(&raw);
    assert!(!lossy.contains("SecretFriendAlpha"));
    assert!(!lossy.contains("เพื่อนลับ"));
    assert!(!lossy.contains(&c1.psk));
    assert!(!lossy.contains(&c2.psk));

    // Roundtrip read with valid key
    let loaded = ContactStore::from_state_dir_with_key(&dir, *key)
        .list()
        .expect("list encrypted contacts");
    assert_eq!(loaded, vec![c1, c2]);

    // Missing key must fail with StorageEncryptionError
    let err_missing = ContactStore::from_state_dir(&dir)
        .list()
        .expect_err("missing key must fail");
    assert!(matches!(err_missing, StorageError::StorageEncryptionError(_)));

    // Wrong key must fail with StorageEncryptionError
    let wrong_id = StoredIdentity::generate("WrongUser").expect("wrong id");
    let wrong_key = wrong_id.derive_storage_key();
    let err_wrong = ContactStore::from_state_dir_with_key(&dir, *wrong_key)
        .list()
        .expect_err("wrong key must fail");
    assert!(matches!(err_wrong, StorageError::StorageEncryptionError(_)));

    // Tampered ciphertext must fail with StorageEncryptionError
    let mut tampered = raw.clone();
    let last = tampered.len() - 1;
    tampered[last] ^= 0x5A;
    fs::write(&contacts_path, &tampered).expect("write tampered");
    let err_tamper = ContactStore::from_state_dir_with_key(&dir, *key)
        .list()
        .expect_err("tampered ciphertext must fail");
    assert!(matches!(err_tamper, StorageError::StorageEncryptionError(_)));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_contacts_auto_migrate_legacy_plaintext_to_encrypted() {
    let dir = temp_enc_dir("contacts_migrate");
    let id = StoredIdentity::generate("Migrator").expect("gen id");
    let key = id.derive_storage_key();

    let c1 = make_contact("LegacyPeer", Some("เพื่อนเก่า"), Some("127.0.0.1:9001"));
    // Write using plaintext ContactStore (v0.3.0 format)
    let legacy_store = ContactStore::from_state_dir(&dir);
    legacy_store.add_or_update(c1.clone()).expect("save legacy");

    let contacts_path = dir.join("contacts.json");
    let raw_before = fs::read(&contacts_path).expect("read before");
    assert!(!raw_before.starts_with(b"P2PECHO_CT1\x01"));
    assert!(String::from_utf8_lossy(&raw_before).contains("เพื่อนเก่า"));

    // Opening with key and calling list() auto-migrates on disk
    let enc_store = ContactStore::from_state_dir_with_key(&dir, *key);
    let records = enc_store.list().expect("list and migrate");
    assert_eq!(records, vec![c1]);

    let raw_after = fs::read(&contacts_path).expect("read after");
    assert!(raw_after.starts_with(b"P2PECHO_CT1\x01"));
    assert!(!String::from_utf8_lossy(&raw_after).contains("เพื่อนเก่า"));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_chat_jsonl_encrypted_append_load_update_prune_clear() {
    let dir = temp_enc_dir("chat_ops");
    let id = StoredIdentity::generate("ChatTester").expect("gen id");
    let key = id.derive_storage_key();
    let peer = make_contact("PeerChat", None, None);
    let fp = &peer.peer_fingerprint;

    let m1 = make_msg("m1", fp, "out", "ข้อความลับภาษาไทย #1", 1000, "pending");
    let m2 = make_msg("m2", fp, "in", "ข้อความลับภาษาไทย #2", 2000, "received");
    let m3 = make_msg("m3", fp, "out", "ข้อความลับภาษาไทย #3", 3000, "pending");

    append_record_with_key(&dir, &m1, Some(&*key)).expect("append m1");
    append_record_with_key(&dir, &m2, Some(&*key)).expect("append m2");
    append_record_with_key(&dir, &m3, Some(&*key)).expect("append m3");

    let chat_file = dir.join("chats").join(format!("{}.jsonl", fp));
    let raw_disk = fs::read_to_string(&chat_file).expect("read raw chat file");
    let lines: Vec<&str> = raw_disk.lines().collect();
    assert_eq!(lines.len(), 3);
    for line in &lines {
        assert!(line.starts_with("ENC1."));
    }
    assert!(!raw_disk.contains("ข้อความลับภาษาไทย"));

    // Pending outbox before status update
    let pending = list_pending_outbox_with_key(&dir, fp, Some(&*key)).expect("pending");
    assert_eq!(pending.len(), 2);
    assert_eq!(pending[0].id, "m1");
    assert_eq!(pending[1].id, "m3");

    // Update status of m1 -> sent
    let updated = update_status_with_key(&dir, fp, "m1", "sent", Some(&*key)).expect("update");
    assert!(updated);
    let raw_after_update = fs::read_to_string(&chat_file).expect("read after update");
    for line in raw_after_update.lines() {
        assert!(line.starts_with("ENC1."));
    }
    let pending_after =
        list_pending_outbox_with_key(&dir, fp, Some(&*key)).expect("pending after");
    assert_eq!(pending_after.len(), 1);
    assert_eq!(pending_after[0].id, "m3");

    // Prune messages older than 1500s at now=3000 (m1 at ts=1000 is 2000s old -> pruned)
    let pruned = prune_expired_messages_with_key(&dir, fp, 1500, 3000, Some(&*key)).expect("prune");
    assert_eq!(pruned, 1);
    let remaining = load_history_with_key(&dir, fp, 0, Some(&*key)).expect("remaining");
    assert_eq!(remaining.len(), 2);
    assert_eq!(remaining[0].id, "m2");
    assert_eq!(remaining[1].id, "m3");
    let raw_after_prune = fs::read_to_string(&chat_file).expect("read after prune");
    for line in raw_after_prune.lines() {
        assert!(line.starts_with("ENC1."));
    }

    // Clear history
    let cleared = clear_peer_history_with_key(&dir, fp, Some(&*key)).expect("clear");
    assert_eq!(cleared, 2);
    assert!(!chat_file.exists());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_chat_jsonl_auto_migrate_legacy_and_mixed_lines() {
    let dir = temp_enc_dir("chat_mixed");
    let id = StoredIdentity::generate("MixedUser").expect("gen id");
    let key = id.derive_storage_key();
    let peer = make_contact("MixedPeer", None, None);
    let fp = &peer.peer_fingerprint;

    let legacy_m1 = make_msg("legacy-1", fp, "in", "Old plaintext message 1", 100, "received");
    let legacy_m2 = make_msg("legacy-2", fp, "out", "Old plaintext message 2", 200, "sent");
    let enc_m3 = make_msg("enc-3", fp, "in", "New encrypted message 3", 300, "received");

    // Write 2 legacy plaintext lines then append 1 encrypted line
    append_record(&dir, &legacy_m1).expect("append legacy 1");
    append_record(&dir, &legacy_m2).expect("append legacy 2");
    append_record_with_key(&dir, &enc_m3, Some(&*key)).expect("append enc 3");

    let chat_file = dir.join("chats").join(format!("{}.jsonl", fp));
    let raw_mixed = fs::read_to_string(&chat_file).expect("read mixed");
    let mixed_lines: Vec<&str> = raw_mixed.lines().collect();
    assert_eq!(mixed_lines.len(), 3);
    assert!(mixed_lines[0].starts_with('{'));
    assert!(mixed_lines[1].starts_with('{'));
    assert!(mixed_lines[2].starts_with("ENC1."));

    // load_history_with_key returns all 3 in order and rewrites whole file as ENC1.
    let loaded = load_history_with_key(&dir, fp, 0, Some(&*key)).expect("load mixed");
    assert_eq!(loaded, vec![legacy_m1, legacy_m2, enc_m3]);

    let raw_migrated = fs::read_to_string(&chat_file).expect("read migrated");
    let migrated_lines: Vec<&str> = raw_migrated.lines().collect();
    assert_eq!(migrated_lines.len(), 3);
    for line in migrated_lines {
        assert!(line.starts_with("ENC1."));
    }
    assert!(!raw_migrated.contains("Old plaintext message"));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_chat_jsonl_rejects_wrong_key_tamper_and_cross_peer_swap() {
    let dir = temp_enc_dir("chat_aad");
    let id = StoredIdentity::generate("AadOwner").expect("gen id");
    let key = id.derive_storage_key();
    let wrong_id = StoredIdentity::generate("Attacker").expect("wrong id");
    let wrong_key = wrong_id.derive_storage_key();

    let peer_a = make_contact("PeerA", None, None);
    let peer_b = make_contact("PeerB", None, None);

    let msg_a = make_msg("msg-a", &peer_a.peer_fingerprint, "in", "For Peer A only", 500, "received");
    append_record_with_key(&dir, &msg_a, Some(&*key)).expect("append msg_a");

    // 1. Missing key rejected
    let err_no_key = load_history_with_key(&dir, &peer_a.peer_fingerprint, 0, None)
        .expect_err("missing key must fail");
    assert!(matches!(err_no_key, StorageError::StorageEncryptionError(_)));

    // 2. Wrong key rejected
    let err_wrong_key =
        load_history_with_key(&dir, &peer_a.peer_fingerprint, 0, Some(&*wrong_key))
            .expect_err("wrong key must fail");
    assert!(matches!(
        err_wrong_key,
        StorageError::StorageEncryptionError(_)
    ));

    // 3. Cross-peer swap (copying ENC1. line from Peer A's file into Peer B's file) rejected via AAD
    let file_a = dir
        .join("chats")
        .join(format!("{}.jsonl", peer_a.peer_fingerprint));
    let file_b = dir
        .join("chats")
        .join(format!("{}.jsonl", peer_b.peer_fingerprint));
    let line_a = fs::read_to_string(&file_a).expect("read file_a");
    fs::write(&file_b, &line_a).expect("copy line_a into file_b");

    let err_swap = load_history_with_key(&dir, &peer_b.peer_fingerprint, 0, Some(&*key))
        .expect_err("cross-peer line swap must fail AAD check");
    assert!(matches!(err_swap, StorageError::StorageEncryptionError(_)));

    // 4. Tampered ciphertext byte rejected
    let mut tampered_bytes = line_a.trim().as_bytes().to_vec();
    let idx = tampered_bytes.len() - 3;
    tampered_bytes[idx] = if tampered_bytes[idx] == b'A' {
        b'B'
    } else {
        b'A'
    };
    tampered_bytes.push(b'\n');
    fs::write(&file_a, &tampered_bytes).expect("write tampered file_a");

    let err_tamper = load_history_with_key(&dir, &peer_a.peer_fingerprint, 0, Some(&*key))
        .expect_err("tampered line must fail");
    assert!(matches!(err_tamper, StorageError::StorageEncryptionError(_)));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_engine_unlock_auto_migrates_legacy_state_and_persists_encrypted() {
    let dir = temp_enc_dir("engine_unlock_migrate");
    let backup_path = dir.join("migrated.p2pecho-backup");

    // Simulate a v0.3.0 state directory: encrypted identity.enc + plaintext contacts.json + plaintext chats/*.jsonl
    let id = StoredIdentity::generate("LegacyDeviceOwner").expect("gen id");
    id.save_to_state_dir(&dir, None).expect("save identity");

    let peer = make_contact("V030Contact", Some("เพื่อน v0.3.0"), Some("192.168.1.50:4000"));
    ContactStore::from_state_dir(&dir)
        .add_or_update(peer.clone())
        .expect("write plaintext contact");

    let legacy_msg = make_msg(
        "v030-msg-1",
        &peer.peer_fingerprint,
        "in",
        "ประวัติแชทเดิมจาก v0.3.0",
        1_700_100_000,
        "received",
    );
    append_record(&dir, &legacy_msg).expect("write plaintext chat");

    // Unlock via TalkEngine -> must auto-migrate both contacts.json and chats/*.jsonl
    let engine = TalkEngine::new(dir.clone()).expect("new engine");
    engine.unlock_identity(None).expect("unlock identity");

    let raw_contacts = fs::read(dir.join("contacts.json")).expect("read contacts.json");
    assert!(raw_contacts.starts_with(b"P2PECHO_CT1\x01"));
    assert!(!String::from_utf8_lossy(&raw_contacts).contains("V030Contact"));

    let raw_chat = fs::read_to_string(
        dir.join("chats")
            .join(format!("{}.jsonl", peer.peer_fingerprint)),
    )
    .expect("read chat file");
    assert!(raw_chat.trim().starts_with("ENC1."));
    assert!(!raw_chat.contains("ประวัติแชทเดิมจาก v0.3.0"));

    // Verify engine APIs read decrypted contacts & chat history seamlessly
    let contacts_json: Value =
        serde_json::from_str(&engine.list_contacts_json().expect("list contacts")).expect("json");
    assert_eq!(contacts_json[0]["name"], "เพื่อน v0.3.0");

    let hist_json: Value = serde_json::from_str(
        &engine
            .get_chat_history_json(&peer.peer_fingerprint, 10)
            .expect("get history"),
    )
    .expect("json");
    assert_eq!(hist_json[0]["text"], "ประวัติแชทเดิมจาก v0.3.0");

    // Verify backup export & restore works end-to-end on migrated encrypted storage
    engine
        .export_backup_to_file(&backup_path, "migration-backup-pass", true)
        .expect("export backup");

    let restore_dir = temp_enc_dir("engine_unlock_restore");
    let restored_engine = TalkEngine::new(restore_dir.clone()).expect("restored engine");
    restored_engine
        .import_backup_from_file(&backup_path, "migration-backup-pass")
        .expect("import backup");

    let restored_hist: Value = serde_json::from_str(
        &restored_engine
            .get_chat_history_json(&peer.peer_fingerprint, 10)
            .expect("restored history"),
    )
    .expect("json");
    assert_eq!(restored_hist[0]["text"], "ประวัติแชทเดิมจาก v0.3.0");

    drop(engine);
    drop(restored_engine);
    let _ = fs::remove_dir_all(&dir);
    let _ = fs::remove_dir_all(&restore_dir);
}

#[test]
fn test_engine_init_identity_reencrypts_existing_state_safely() {
    let dir = temp_enc_dir("engine_reinit");
    let engine = TalkEngine::new(dir.clone()).expect("new engine");
    engine
        .init_identity("FirstIdentity", None)
        .expect("init first identity");

    let peer = make_contact("PersistentPeer", Some("เพื่อนคงอยู่"), None);
    let msg = make_msg(
        "persist-1",
        &peer.peer_fingerprint,
        "out",
        "ข้อความต้องไม่หายเมื่อเปลี่ยน ID",
        1_700_200_000,
        "pending",
    );

    // Populate encrypted contacts and encrypted chat under FirstIdentity
    let first_id = StoredIdentity::load_from_state_dir(&dir, None).expect("load first id");
    let first_key = first_id.derive_storage_key();
    ContactStore::from_state_dir_with_key(&dir, *first_key)
        .add_or_update(peer.clone())
        .expect("save contact");
    append_record_with_key(&dir, &msg, Some(&*first_key)).expect("append encrypted msg");

    let raw_contacts_before = fs::read(dir.join("contacts.json")).expect("read contacts before");
    let raw_chat_before = fs::read_to_string(
        dir.join("chats")
            .join(format!("{}.jsonl", peer.peer_fingerprint)),
    )
    .expect("read chat before");

    // Re-initialize identity while unlocked -> must re-encrypt contacts & chats under SecondIdentity's key
    engine
        .init_identity("SecondIdentity", None)
        .expect("init second identity");

    let second_id = StoredIdentity::load_from_state_dir(&dir, None).expect("load second id");
    let second_key = second_id.derive_storage_key();
    assert_ne!(*first_key, *second_key);

    // Old key must no longer decrypt the re-encrypted files
    assert!(
        ContactStore::from_state_dir_with_key(&dir, *first_key)
            .list()
            .is_err()
    );
    assert!(
        load_history_with_key(&dir, &peer.peer_fingerprint, 0, Some(&*first_key)).is_err()
    );

    // Engine and new key must decrypt cleanly
    let contacts_json: Value =
        serde_json::from_str(&engine.list_contacts_json().expect("list contacts")).expect("json");
    assert_eq!(contacts_json[0]["name"], "เพื่อนคงอยู่");

    let hist_json: Value = serde_json::from_str(
        &engine
            .get_chat_history_json(&peer.peer_fingerprint, 10)
            .expect("get chat history"),
    )
    .expect("json");
    assert_eq!(hist_json[0]["text"], "ข้อความต้องไม่หายเมื่อเปลี่ยน ID");

    let raw_contacts_after = fs::read(dir.join("contacts.json")).expect("read contacts after");
    let raw_chat_after = fs::read_to_string(
        dir.join("chats")
            .join(format!("{}.jsonl", peer.peer_fingerprint)),
    )
    .expect("read chat after");
    assert_ne!(raw_contacts_before, raw_contacts_after);
    assert_ne!(raw_chat_before, raw_chat_after);

    drop(engine);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_delete_single_message_with_key_and_safe_received_file_cleanup() {
    let dir = temp_enc_dir("single_delete_enc");
    let recv_dir = dir.join("received_files");
    let outside_dir = dir.join("outside_keep");
    fs::create_dir_all(&recv_dir).expect("create received_files");
    fs::create_dir_all(&outside_dir).expect("create outside_keep");

    let id = StoredIdentity::generate("DeleteTester").expect("gen id");
    let key = id.derive_storage_key();
    let peer = make_contact("DeletePeer", None, None);
    let fp = &peer.peer_fingerprint;

    let safe_file = recv_dir.join("secret_photo.jpg");
    fs::write(&safe_file, b"encrypted-chat-image").expect("write safe_file");

    let outside_file = outside_dir.join("user_document.pdf");
    fs::write(&outside_file, b"do-not-touch").expect("write outside_file");

    let m1 = make_msg("del-1", fp, "out", "ข้อความแรกที่ยังอยู่", 1000, "sent");
    let m2 = ChatRecord {
        id: "del-2".to_string(),
        peer_fingerprint: fp.clone(),
        direction: "in".to_string(),
        kind: "file".to_string(),
        text: None,
        file_name: Some("secret_photo.jpg".to_string()),
        file_path: Some(safe_file.to_string_lossy().into_owned()),
        file_size: Some(20),
        sha256: None,
        ts: 2000,
        status: "received".to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    };
    let m3 = ChatRecord {
        id: "del-3".to_string(),
        peer_fingerprint: fp.clone(),
        direction: "out".to_string(),
        kind: "file".to_string(),
        text: None,
        file_name: Some("user_document.pdf".to_string()),
        file_path: Some(outside_file.to_string_lossy().into_owned()),
        file_size: Some(12),
        sha256: None,
        ts: 3000,
        status: "sent".to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    };

    append_record_with_key(&dir, &m1, Some(&*key)).expect("append m1");
    append_record_with_key(&dir, &m2, Some(&*key)).expect("append m2");
    append_record_with_key(&dir, &m3, Some(&*key)).expect("append m3");

    // Non-existent message returns Ok(false)
    assert!(!delete_message_with_key(&dir, fp, "missing-id", Some(&*key)).expect("missing id"));

    // Delete m2 -> deletes safe_file in received_files/, keeps m1 & m3 encrypted as ENC1.
    assert!(delete_message_with_key(&dir, fp, "del-2", Some(&*key)).expect("delete m2"));
    assert!(!safe_file.exists(), "received file in received_files/ must be deleted");

    let chat_file = dir.join("chats").join(format!("{}.jsonl", fp));
    let raw_after = fs::read_to_string(&chat_file).expect("read chat file");
    let lines: Vec<&str> = raw_after.lines().collect();
    assert_eq!(lines.len(), 2);
    for line in lines {
        assert!(line.starts_with("ENC1."));
    }
    assert!(!raw_after.contains("ข้อความแรกที่ยังอยู่"));

    // Delete m3 -> external path outside received_files/ must NOT be deleted
    assert!(delete_message_with_key(&dir, fp, "del-3", Some(&*key)).expect("delete m3"));
    assert!(outside_file.exists(), "external file outside received_files/ must survive");

    // Delete last remaining message m1 -> removes <peer_fp>.jsonl cleanly
    assert!(delete_message_with_key(&dir, fp, "del-1", Some(&*key)).expect("delete m1"));
    assert!(!chat_file.exists(), "empty chat file must be removed");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_contact_rename_alias_encrypted_at_rest() {
    let dir = temp_enc_dir("contact_rename");
    let engine = TalkEngine::new(dir.clone()).expect("new engine");
    engine
        .init_identity("OwnerThai", None)
        .expect("init identity");

    let peer_id = StoredIdentity::generate("OriginalPeerName").expect("gen peer id");
    let echo1 = peer_id.pairing_bundle(None).encode().expect("encode echo1");
    let peer_fp = hex::encode(peer_id.fingerprint());

    engine.pair_add(&echo1, None).expect("pair peer without alias");

    // 1. Set Thai nickname via TalkEngine::rename_contact
    let renamed_json: Value = serde_json::from_str(
        &engine
            .rename_contact(&peer_fp, Some("  พี่สมชาย (ทีมงาน)  "))
            .expect("rename contact"),
    )
    .expect("parse renamed json");
    assert_eq!(renamed_json["name"], "OriginalPeerName");
    assert_eq!(renamed_json["alias"], "พี่สมชาย (ทีมงาน)");
    assert_eq!(renamed_json["peerFingerprint"], peer_fp);

    // Verify contacts.json on disk remains encrypted (P2PECHO_CT1\x01) with zero plaintext leak
    let raw_contacts = fs::read(dir.join("contacts.json")).expect("read contacts.json");
    assert!(raw_contacts.starts_with(b"P2PECHO_CT1\x01"));
    let lossy = String::from_utf8_lossy(&raw_contacts);
    assert!(!lossy.contains("พี่สมชาย"));
    assert!(!lossy.contains("OriginalPeerName"));

    // 2. Clear nickname (empty/None) -> alias becomes null, original name preserved
    let cleared_json: Value = serde_json::from_str(
        &engine
            .rename_contact(&peer_fp, Some("   "))
            .expect("clear alias"),
    )
    .expect("parse cleared json");
    assert_eq!(cleared_json["name"], "OriginalPeerName");
    assert!(cleared_json["alias"].is_null());

    // 3. Unknown contact returns error
    assert!(engine.rename_contact("deadbeef", Some("Test")).is_err());

    drop(engine);
    let _ = fs::remove_dir_all(&dir);
}
