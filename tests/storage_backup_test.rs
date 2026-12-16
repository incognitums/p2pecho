//! Integration & security tests for `.p2pecho-backup` encrypted export and atomic import.

use p2pecho::{
    append_record, export_encrypted_backup, import_encrypted_backup, load_history,
    load_history_with_key, ChatRecord, ContactRecord, ContactStore, PairingBundle, StorageError,
    StoredIdentity, TalkEngine,
};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;

fn temp_backup_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_bak_{}_{}", prefix, hex::encode(rnd)));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn make_sample_contact(name: &str, alias: Option<&str>, direct_addr: Option<&str>) -> ContactRecord {
    let mut psk = [0u8; 32];
    let mut fp = [0u8; 32];
    let mut ep_id = [0u8; 32];
    getrandom::fill(&mut psk).expect("rng");
    getrandom::fill(&mut fp).expect("rng");
    getrandom::fill(&mut ep_id).expect("rng");
    // Ensure valid Ed25519 public key bytes for iroh::EndpointId
    let sk = iroh::SecretKey::from_bytes(&ep_id);
    let valid_ep_id = *sk.public().as_bytes();
    let bundle = PairingBundle::new(
        psk,
        fp,
        valid_ep_id,
        direct_addr.map(str::to_string),
        name.to_string(),
    );
    ContactRecord::from_pairing_bundle(&bundle, alias)
}

#[test]
fn test_backup_roundtrip_with_chats_and_without_chats() {
    let src_dir = temp_backup_dir("roundtrip_src");
    let dst_with_chats = temp_backup_dir("roundtrip_dst_chats");
    let dst_no_chats = temp_backup_dir("roundtrip_dst_nochats");

    let id = StoredIdentity::generate("ผู้ใช้งานทดสอบ").expect("generate identity");
    id.save_to_state_dir(&src_dir, None).expect("save identity");

    let c1 = make_sample_contact("Alice", Some("เพื่อนเอ"), Some("192.168.1.10:41234"));
    let c2 = make_sample_contact("Bob", None, None);
    let store = ContactStore::from_state_dir(&src_dir);
    store.add_or_update(c1.clone()).expect("save c1");
    store.add_or_update(c2.clone()).expect("save c2");

    let msg1 = ChatRecord {
        id: "msg-001".to_string(),
        peer_fingerprint: c1.peer_fingerprint.clone(),
        direction: "out".to_string(),
        kind: "text".to_string(),
        text: Some("สวัสดี Alice".to_string()),
        file_name: None,
        file_path: None,
        file_size: None,
        sha256: None,
        ts: 1_700_000_001,
        status: "sent".to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    };
    let msg2 = ChatRecord {
        id: "msg-002".to_string(),
        peer_fingerprint: c2.peer_fingerprint.clone(),
        direction: "in".to_string(),
        kind: "text".to_string(),
        text: Some("Hello from Bob".to_string()),
        file_name: None,
        file_path: None,
        file_size: None,
        sha256: None,
        ts: 1_700_000_002,
        status: "received".to_string(),
        reply_to_id: None,
        reply_to_preview: None,
    };
    append_record(&src_dir, &msg1).expect("append msg1");
    append_record(&src_dir, &msg2).expect("append msg2");

    // 1. Export WITH chats
    let (bak_with_chats, export_summary) =
        export_encrypted_backup(&src_dir, &id, "correct-horse-battery", true)
            .expect("export with chats");
    assert_eq!(export_summary.display_name, "ผู้ใช้งานทดสอบ");
    assert_eq!(export_summary.fingerprint, hex::encode(id.fingerprint()));
    assert_eq!(export_summary.contact_count, 2);
    assert_eq!(export_summary.chat_peer_count, 2);
    assert_eq!(&bak_with_chats[..12], b"P2PECHO_BAK\x01");

    let (restored_id, import_summary) =
        import_encrypted_backup(&dst_with_chats, &bak_with_chats, "correct-horse-battery")
            .expect("import with chats");
    assert_eq!(restored_id.fingerprint(), id.fingerprint());
    assert_eq!(restored_id.endpoint_id(), id.endpoint_id());
    assert_eq!(*restored_id.pairing_psk, *id.pairing_psk);
    assert_eq!(restored_id.display_name, id.display_name);
    assert_eq!(import_summary.contact_count, 2);
    assert_eq!(import_summary.chat_peer_count, 2);

    // Reload identity from disk without passphrase (auto-unlock mode)
    let reloaded_id =
        StoredIdentity::load_from_state_dir(&dst_with_chats, None).expect("reload identity");
    assert_eq!(reloaded_id.fingerprint(), id.fingerprint());
    let storage_key = reloaded_id.derive_storage_key();

    // Verify contacts.json and chats/<fp>.jsonl on disk are encrypted at rest with zero plaintext leak
    let raw_contacts = fs::read(dst_with_chats.join("contacts.json")).expect("read raw contacts");
    assert!(raw_contacts.starts_with(b"P2PECHO_CT1\x01"));
    let raw_contacts_lossy = String::from_utf8_lossy(&raw_contacts);
    assert!(!raw_contacts_lossy.contains("Alice"));
    assert!(!raw_contacts_lossy.contains(&c1.psk));
    assert!(!raw_contacts_lossy.contains(&c2.psk));

    let raw_chat1 = fs::read_to_string(
        dst_with_chats
            .join("chats")
            .join(format!("{}.jsonl", c1.peer_fingerprint)),
    )
    .expect("read raw chat1");
    assert!(raw_chat1.trim().starts_with("ENC1."));
    assert!(!raw_chat1.contains("สวัสดี Alice"));

    let raw_chat2 = fs::read_to_string(
        dst_with_chats
            .join("chats")
            .join(format!("{}.jsonl", c2.peer_fingerprint)),
    )
    .expect("read raw chat2");
    assert!(raw_chat2.trim().starts_with("ENC1."));
    assert!(!raw_chat2.contains("Hello from Bob"));

    let restored_contacts = ContactStore::from_state_dir_with_key(&dst_with_chats, *storage_key)
        .list()
        .expect("list restored contacts");
    assert_eq!(restored_contacts, vec![c1.clone(), c2.clone()]);

    let hist1 =
        load_history_with_key(&dst_with_chats, &c1.peer_fingerprint, 0, Some(&*storage_key))
            .expect("load hist1");
    let hist2 =
        load_history_with_key(&dst_with_chats, &c2.peer_fingerprint, 0, Some(&*storage_key))
            .expect("load hist2");
    assert_eq!(hist1, vec![msg1]);
    assert_eq!(hist2, vec![msg2]);

    // 2. Export WITHOUT chats
    let (bak_no_chats, no_chat_summary) =
        export_encrypted_backup(&src_dir, &id, "correct-horse-battery", false)
            .expect("export without chats");
    assert_eq!(no_chat_summary.chat_peer_count, 0);

    let (_, import_no_chat_summary) =
        import_encrypted_backup(&dst_no_chats, &bak_no_chats, "correct-horse-battery")
            .expect("import without chats");
    assert_eq!(import_no_chat_summary.chat_peer_count, 0);
    assert!(load_history(&dst_no_chats, &c1.peer_fingerprint, 0)
        .expect("empty hist1")
        .is_empty());

    let _ = fs::remove_dir_all(&src_dir);
    let _ = fs::remove_dir_all(&dst_with_chats);
    let _ = fs::remove_dir_all(&dst_no_chats);
}

#[test]
fn test_backup_wrong_passphrase_leaves_existing_state_untouched() {
    let src_dir = temp_backup_dir("wrong_pw_src");
    let target_dir = temp_backup_dir("wrong_pw_target");

    let src_id = StoredIdentity::generate("BackupSource").expect("src id");
    let (bak_bytes, _) =
        export_encrypted_backup(&src_dir, &src_id, "right-secret-pass", false).expect("export");

    let existing_id = StoredIdentity::generate("ExistingDeviceUser").expect("existing id");
    existing_id
        .save_to_state_dir(&target_dir, None)
        .expect("save existing id");
    let existing_contact = make_sample_contact("ExistingFriend", None, None);
    ContactStore::from_state_dir(&target_dir)
        .add_or_update(existing_contact.clone())
        .expect("save existing contact");

    let id_before = fs::read(target_dir.join("identity.enc")).expect("read id before");
    let contacts_before = fs::read(target_dir.join("contacts.json")).expect("read contacts before");

    let err = import_encrypted_backup(&target_dir, &bak_bytes, "wrong-secret-pass")
        .expect_err("wrong passphrase must fail");
    assert!(matches!(err, StorageError::InvalidPassphrase));

    let id_after = fs::read(target_dir.join("identity.enc")).expect("read id after");
    let contacts_after = fs::read(target_dir.join("contacts.json")).expect("read contacts after");
    assert_eq!(id_before, id_after);
    assert_eq!(contacts_before, contacts_after);

    let _ = fs::remove_dir_all(&src_dir);
    let _ = fs::remove_dir_all(&target_dir);
}

#[test]
fn test_backup_tampered_aad_header_and_ciphertext_rejected() {
    let src_dir = temp_backup_dir("tamper_src");
    let dst_dir = temp_backup_dir("tamper_dst");

    let id = StoredIdentity::generate("TamperTest").expect("gen id");
    let (bak_bytes, _) =
        export_encrypted_backup(&src_dir, &id, "tamper-passphrase-1", false).expect("export");

    // Flip 1 bit in AAD header (inside salt byte at index 25)
    let mut bad_header = bak_bytes.clone();
    bad_header[25] ^= 0x01;
    let err_hdr = import_encrypted_backup(&dst_dir, &bad_header, "tamper-passphrase-1")
        .expect_err("tampered header must fail");
    assert!(matches!(err_hdr, StorageError::InvalidPassphrase));

    // Flip 1 bit in ciphertext (after 49-byte header)
    let mut bad_ct = bak_bytes.clone();
    let last_idx = bad_ct.len() - 1;
    bad_ct[last_idx] ^= 0x80;
    let err_ct = import_encrypted_backup(&dst_dir, &bad_ct, "tamper-passphrase-1")
        .expect_err("tampered ciphertext must fail");
    assert!(matches!(err_ct, StorageError::InvalidPassphrase));

    let _ = fs::remove_dir_all(&src_dir);
    let _ = fs::remove_dir_all(&dst_dir);
}

#[test]
fn test_backup_short_passphrase_rejected_and_bad_magic_rejected() {
    let src_dir = temp_backup_dir("short_pw_src");
    let dst_dir = temp_backup_dir("short_pw_dst");
    let id = StoredIdentity::generate("ShortPwTest").expect("gen id");

    assert!(export_encrypted_backup(&src_dir, &id, "", false).is_err());
    assert!(export_encrypted_backup(&src_dir, &id, "1234567", false).is_err());

    let (valid_bak, _) =
        export_encrypted_backup(&src_dir, &id, "12345678", false).expect("8-char pw ok");

    // Truncated payload
    assert!(import_encrypted_backup(&dst_dir, &valid_bak[..30], "12345678").is_err());

    // Wrong magic header
    let mut bad_magic = valid_bak.clone();
    bad_magic[0..12].copy_from_slice(b"WRONG_MAGIC!");
    assert!(import_encrypted_backup(&dst_dir, &bad_magic, "12345678").is_err());

    let _ = fs::remove_dir_all(&src_dir);
    let _ = fs::remove_dir_all(&dst_dir);
}

#[test]
fn test_backup_kdf_dos_bounds_rejected() {
    let src_dir = temp_backup_dir("dos_src");
    let dst_dir = temp_backup_dir("dos_dst");
    let id = StoredIdentity::generate("DosBoundsTest").expect("gen id");

    let (mut bak, _) =
        export_encrypted_backup(&src_dir, &id, "dos-guard-passphrase", false).expect("export");
    // Set log_n = 28 (would require 256 GiB RAM if not guarded)
    bak[12] = 28;

    let err = import_encrypted_backup(&dst_dir, &bak, "dos-guard-passphrase")
        .expect_err("log_n = 28 must be rejected immediately");
    assert!(matches!(err, StorageError::KdfError(_)));

    let _ = fs::remove_dir_all(&src_dir);
    let _ = fs::remove_dir_all(&dst_dir);
}

#[test]
fn test_talk_engine_backup_export_and_import_e2e() {
    let alice_dir = temp_backup_dir("engine_alice");
    let bob_dir = temp_backup_dir("engine_bob");
    let restored_dir = temp_backup_dir("engine_restored");
    let backup_file = alice_dir.join("exports").join("alice.p2pecho-backup");

    let alice = TalkEngine::new(alice_dir.clone()).expect("alice engine");
    let bob = TalkEngine::new(bob_dir.clone()).expect("bob engine");

    let alice_whoami: Value =
        serde_json::from_str(&alice.init_identity("Alice-E2E", None).expect("init alice"))
            .expect("json");
    let bob_whoami: Value =
        serde_json::from_str(&bob.init_identity("Bob-E2E", None).expect("init bob")).expect("json");
    let bob_echo1 = bob_whoami["echo1"].as_str().expect("bob echo1");

    alice
        .pair_add(bob_echo1, Some("บ็อบ"))
        .expect("alice pair bob");
    let alice_contacts_before: Value =
        serde_json::from_str(&alice.list_contacts_json().expect("list contacts")).expect("json");

    let export_json: Value = serde_json::from_str(
        &alice
            .export_backup_to_file(&backup_file, "super-secret-passphrase", true)
            .expect("export_backup_to_file"),
    )
    .expect("export summary json");
    assert_eq!(export_json["displayName"], "Alice-E2E");
    assert_eq!(export_json["contactCount"], 1);

    let restored_engine = TalkEngine::new(restored_dir.clone()).expect("restored engine");
    let import_json: Value = serde_json::from_str(
        &restored_engine
            .import_backup_from_file(&backup_file, "super-secret-passphrase")
            .expect("import_backup_from_file"),
    )
    .expect("import summary json");
    assert_eq!(import_json["displayName"], "Alice-E2E");
    assert_eq!(import_json["fingerprint"], alice_whoami["fingerprint"]);
    assert_eq!(import_json["contactCount"], 1);

    let restored_whoami: Value =
        serde_json::from_str(&restored_engine.whoami_json().expect("restored whoami"))
            .expect("json");
    assert_eq!(
        restored_whoami["fingerprint"],
        alice_whoami["fingerprint"]
    );
    assert_eq!(restored_whoami["endpointId"], alice_whoami["endpointId"]);
    assert_eq!(restored_whoami["displayName"], "Alice-E2E");

    let restored_contacts: Value = serde_json::from_str(
        &restored_engine
            .list_contacts_json()
            .expect("restored contacts"),
    )
    .expect("json");
    assert_eq!(restored_contacts, alice_contacts_before);

    drop(alice);
    drop(bob);
    drop(restored_engine);
    let _ = fs::remove_dir_all(&alice_dir);
    let _ = fs::remove_dir_all(&bob_dir);
    let _ = fs::remove_dir_all(&restored_dir);
}
