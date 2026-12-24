//! Unit and persistence tests for `ECHO1.` pairing, terminal QR, encrypted `identity.enc`,
//! and atomic `contacts.json` store.

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use p2pecho::{
    render_terminal_qr, ContactRecord, ContactStore, PairingBundle, PairingError, StorageError,
    StoredIdentity,
};
use std::fs;
use std::path::PathBuf;

fn temp_test_dir(prefix: &str) -> PathBuf {
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_{}_{}", prefix, hex::encode(rnd)));
    fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn test_echo1_pairing_bundle_roundtrip_thai_and_direct_addr() {
    let bundle = PairingBundle::new(
        [0x11u8; 32],
        [0x22u8; 32],
        [0x33u8; 32],
        Some("192.168.1.10:54321".to_string()),
        "สมชาย ใจดี 🎙️",
    );

    let encoded = bundle.encode().expect("encode ECHO1.");
    assert!(encoded.starts_with("ECHO1."));

    let decoded = PairingBundle::decode(&encoded).expect("decode ECHO1.");
    assert_eq!(decoded, bundle);
    assert_eq!(decoded.v, 1);
    assert_eq!(decoded.name, "สมชาย ใจดี 🎙️");
    assert_eq!(decoded.direct_addr.as_deref(), Some("192.168.1.10:54321"));

    // Also verify None direct_addr round-trip
    let relay_only = PairingBundle::new([0xAA; 32], [0xBB; 32], [0xCC; 32], None, "น้องนุ่น");
    let enc2 = relay_only.encode().expect("encode relay-only");
    let dec2 = PairingBundle::decode(&enc2).expect("decode relay-only");
    assert_eq!(dec2, relay_only);
    assert!(dec2.direct_addr.is_none());
}

#[test]
fn test_echo1_reject_corrupted_prefix_version_base64_and_length() {
    // 1. Wrong prefix
    assert_eq!(
        PairingBundle::decode("B2.AAAA"),
        Err(PairingError::InvalidPrefix)
    );
    assert_eq!(
        PairingBundle::decode("TALK2.AAAA"),
        Err(PairingError::InvalidPrefix)
    );

    // 2. Empty payload
    assert_eq!(
        PairingBundle::decode("ECHO1."),
        Err(PairingError::EmptyPayload)
    );

    // 3. Invalid base64
    assert_eq!(
        PairingBundle::decode("ECHO1.@@@invalid_base64@@@"),
        Err(PairingError::InvalidBase64)
    );

    // 4. Unsupported version (v = 9)
    let mut bad_ver = vec![9u8];
    bad_ver.extend_from_slice(&[0x11; 32]);
    bad_ver.extend_from_slice(&[0x22; 32]);
    bad_ver.extend_from_slice(&[0x33; 32]);
    bad_ver.push(0x00);
    bad_ver.extend_from_slice(&3u16.to_be_bytes());
    bad_ver.extend_from_slice(b"Bob");
    let bad_ver_str = format!("ECHO1.{}", URL_SAFE_NO_PAD.encode(&bad_ver));
    assert_eq!(
        PairingBundle::decode(&bad_ver_str),
        Err(PairingError::UnsupportedVersion(9))
    );

    // 5. Truncated length
    let short_str = format!("ECHO1.{}", URL_SAFE_NO_PAD.encode(&[1u8; 40]));
    assert_eq!(
        PairingBundle::decode(&short_str),
        Err(PairingError::InvalidFieldLength("bundle header"))
    );

    // 6. Invalid UTF-8 in display name
    let mut bad_utf8 = vec![1u8];
    bad_utf8.extend_from_slice(&[0x11; 32]);
    bad_utf8.extend_from_slice(&[0x22; 32]);
    bad_utf8.extend_from_slice(&[0x33; 32]);
    bad_utf8.push(0x00);
    bad_utf8.extend_from_slice(&2u16.to_be_bytes());
    bad_utf8.extend_from_slice(&[0xFF, 0xFE]);
    let bad_utf8_str = format!("ECHO1.{}", URL_SAFE_NO_PAD.encode(&bad_utf8));
    assert_eq!(
        PairingBundle::decode(&bad_utf8_str),
        Err(PairingError::InvalidUtf8("name"))
    );
}

#[test]
fn test_render_compact_terminal_qr() {
    let bundle = PairingBundle::new(
        [0x55; 32],
        [0x66; 32],
        [0x77; 32],
        Some("192.168.1.25:40000".to_string()),
        "Alice",
    );
    let echo1 = bundle.encode().expect("encode");
    let qr = render_terminal_qr(&echo1).expect("render terminal QR");
    let lines: Vec<&str> = qr.lines().collect();
    assert!(lines.len() >= 10);
    let first_width = lines[0].chars().count();
    assert!(first_width < 70, "QR width {} should stay compact for terminal", first_width);
    for line in &lines {
        assert_eq!(line.chars().count(), first_width);
        assert!(line
            .chars()
            .all(|c| matches!(c, '█' | '▀' | '▄' | ' ')));
    }
}

#[test]
fn test_encrypted_identity_save_load_and_wrong_passphrase() {
    let dir = temp_test_dir("identity");
    let identity = StoredIdentity::generate("อลิซ เชียงราย").expect("generate identity");
    let pass = "รหัสผ่านลับสุดยอด-2026!";

    let saved_path = identity
        .save_to_state_dir(&dir, Some(pass))
        .expect("save encrypted identity");

    // Verify ciphertext on disk does not leak raw seeds or plaintext name
    let disk_bytes = fs::read(&saved_path).expect("read identity.enc");
    assert!(
        !disk_bytes
            .windows(32)
            .any(|w| w == &*identity.ed25519_seed || w == &*identity.ml_dsa_seed)
    );

    // Missing passphrase must fail with PassphraseRequired
    assert!(matches!(
        StoredIdentity::load_from_state_dir(&dir, None),
        Err(StorageError::PassphraseRequired)
    ));

    // Wrong passphrase must fail immediately with InvalidPassphrase
    assert!(matches!(
        StoredIdentity::load_from_state_dir(&dir, Some("wrong-passphrase")),
        Err(StorageError::InvalidPassphrase)
    ));

    // Correct passphrase decrypts exact seeds and display_name
    let loaded = StoredIdentity::load_from_state_dir(&dir, Some(pass)).expect("load identity");
    assert_eq!(*loaded.ed25519_seed, *identity.ed25519_seed);
    assert_eq!(*loaded.ml_dsa_seed, *identity.ml_dsa_seed);
    assert_eq!(*loaded.iroh_secret_key, *identity.iroh_secret_key);
    assert_eq!(*loaded.pairing_psk, *identity.pairing_psk);
    assert_eq!(loaded.display_name, "อลิซ เชียงราย");
    assert_eq!(loaded.fingerprint(), identity.fingerprint());

    // Also test --no-passphrase mode in a separate directory
    let dir_nopw = temp_test_dir("identity_nopw");
    identity
        .save_to_state_dir(&dir_nopw, None)
        .expect("save no-passphrase");
    let loaded_nopw =
        StoredIdentity::load_from_state_dir(&dir_nopw, None).expect("load no-passphrase");
    assert_eq!(loaded_nopw.fingerprint(), identity.fingerprint());

    let _ = fs::remove_dir_all(&dir);
    let _ = fs::remove_dir_all(&dir_nopw);
}

#[test]
fn test_contact_store_add_get_list_remove() {
    let dir = temp_test_dir("contacts");
    let store = ContactStore::from_state_dir(&dir);
    assert!(store.list().expect("empty list").is_empty());

    let b1 = PairingBundle::new(
        [0x10; 32],
        [0x20; 32],
        [0x30; 32],
        Some("10.0.0.5:12345".to_string()),
        "สมหญิง",
    );
    let rec1 = ContactRecord::from_pairing_bundle(&b1, Some("Ying"));
    store.add_or_update(rec1.clone()).expect("add Ying");

    let b2 = PairingBundle::new([0x40; 32], [0x50; 32], [0x60; 32], None, "ธนา");
    let rec2 = ContactRecord::from_pairing_bundle(&b2, None);
    store.add_or_update(rec2.clone()).expect("add ธนา");

    let all = store.list().expect("list 2");
    assert_eq!(all.len(), 2);

    let fetched_ying = store
        .get_by_name("Ying")
        .expect("get Ying")
        .expect("Ying exists");
    assert_eq!(fetched_ying.peer_fingerprint, hex::encode([0x20; 32]));
    assert_eq!(fetched_ying.psk_bytes().expect("psk"), [0x10; 32]);

    let fetched_thana = store
        .get_by_name("ธนา")
        .expect("get ธนา")
        .expect("ธนา exists");
    assert_eq!(fetched_thana.endpoint_id_bytes().expect("ep"), [0x60; 32]);

    // Update existing contact by fingerprint
    let mut updated_ying = fetched_ying.clone();
    updated_ying.direct_addr = Some("192.168.1.99:22222".to_string());
    store
        .add_or_update(updated_ying)
        .expect("update Ying");
    assert_eq!(store.list().expect("still 2").len(), 2);
    assert_eq!(
        store
            .get_by_name("Ying")
            .unwrap()
            .unwrap()
            .direct_addr
            .as_deref(),
        Some("192.168.1.99:22222")
    );

    // Remove contacts
    assert!(store.remove("Ying").expect("remove Ying"));
    assert!(!store.remove("Ying").expect("remove Ying again"));
    assert_eq!(store.list().expect("1 left").len(), 1);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_cli_init_whoami_pair_add_and_contacts() {
    use std::process::Command;

    let alice_dir = temp_test_dir("cli_alice");
    let bob_dir = temp_test_dir("cli_bob");
    let bin = env!("CARGO_BIN_EXE_p2pecho");

    // 1. Initialize Bob & Alice with --no-passphrase
    let out_bob_init = Command::new(bin)
        .args([
            "init",
            "--name",
            "บ็อบ CLI",
            "--state-dir",
            bob_dir.to_str().unwrap(),
            "--no-passphrase",
        ])
        .output()
        .expect("run bob init");
    assert!(
        out_bob_init.status.success(),
        "bob init failed: {}",
        String::from_utf8_lossy(&out_bob_init.stderr)
    );

    let out_alice_init = Command::new(bin)
        .args([
            "init",
            "--name",
            "อลิซ CLI",
            "--state-dir",
            alice_dir.to_str().unwrap(),
            "--no-passphrase",
        ])
        .output()
        .expect("run alice init");
    assert!(out_alice_init.status.success());

    // 2. Bob runs whoami to print ECHO1. bundle + terminal QR
    let out_whoami = Command::new(bin)
        .args(["whoami", "--state-dir", bob_dir.to_str().unwrap()])
        .output()
        .expect("run bob whoami");
    assert!(out_whoami.status.success());
    let whoami_stdout = String::from_utf8(out_whoami.stdout).expect("utf8 whoami");
    let echo1_line = whoami_stdout
        .lines()
        .find(|l| l.starts_with("ECHO1."))
        .expect("ECHO1. line in whoami output");
    assert!(whoami_stdout.contains("Scan QR to pair:"));

    // 3. Alice runs pair-add with --alias and lists contacts
    let out_pair = Command::new(bin)
        .args([
            "pair-add",
            echo1_line,
            "--alias",
            "BobFriend",
            "--state-dir",
            alice_dir.to_str().unwrap(),
        ])
        .output()
        .expect("run pair-add");
    assert!(
        out_pair.status.success(),
        "pair-add failed: {}",
        String::from_utf8_lossy(&out_pair.stderr)
    );

    let out_contacts = Command::new(bin)
        .args(["contacts", "--state-dir", alice_dir.to_str().unwrap()])
        .output()
        .expect("run contacts");
    assert!(out_contacts.status.success());
    let contacts_stdout = String::from_utf8(out_contacts.stdout).expect("utf8 contacts");
    assert!(contacts_stdout.contains("BobFriend"));

    let _ = fs::remove_dir_all(&alice_dir);
    let _ = fs::remove_dir_all(&bob_dir);
}


#[test]
fn test_compute_pair_sas_is_order_independent_and_key_sensitive() {
    use p2pecho::{compute_pair_sas, PendingPairRequest, PendingPairStore, MAX_PENDING_PAIR_REQUESTS};

    let fp_a = [0x11u8; 32];
    let psk_a = [0x22u8; 32];
    let fp_b = [0x33u8; 32];
    let psk_b = [0x44u8; 32];

    let sas_ab = compute_pair_sas(&fp_a, &psk_a, &fp_b, &psk_b);
    let sas_ba = compute_pair_sas(&fp_b, &psk_b, &fp_a, &psk_a);
    assert_eq!(sas_ab, sas_ba, "SAS must be order-independent");
    assert_eq!(sas_ab.len(), 7);
    assert_eq!(&sas_ab[3..4], "-");
    assert!(sas_ab[0..3].chars().all(|c| c.is_ascii_digit()));
    assert!(sas_ab[4..7].chars().all(|c| c.is_ascii_digit()));

    let mut psk_b_flip = psk_b;
    psk_b_flip[0] ^= 0x01;
    let sas_diff_psk = compute_pair_sas(&fp_a, &psk_a, &fp_b, &psk_b_flip);
    let mut fp_b_flip = fp_b;
    fp_b_flip[0] ^= 0x01;
    let sas_diff_fp = compute_pair_sas(&fp_a, &psk_a, &fp_b_flip, &psk_b);
    assert!(
        sas_ab != sas_diff_psk || sas_ab != sas_diff_fp,
        "SAS must be sensitive to fp/psk changes"
    );

    // PendingPairStore encryption, dedupe, cap (10), and TTL auto-prune
    let mut rnd = [0u8; 8];
    getrandom::fill(&mut rnd).expect("rng");
    let dir = std::env::temp_dir().join(format!("p2pecho_pair_store_{}", hex::encode(rnd)));
    std::fs::create_dir_all(&dir).expect("mkdir");
    let key = [0x77u8; 32];
    let store = PendingPairStore::from_state_dir_with_key(&dir, key);

    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();

    // Expired entry should be auto-pruned
    let expired = PendingPairRequest {
        peer_fingerprint: hex::encode([0xFFu8; 32]),
        peer_name: "Old".to_string(),
        echo1: "ECHO1.old".to_string(),
        note: "expired".to_string(),
        sas: "000-000".to_string(),
        created_at: now.saturating_sub(100),
        expires_at: now.saturating_sub(1),
    };
    assert!(store.upsert(expired).expect("upsert expired"));
    assert!(store.list().expect("list prunes expired").is_empty());

    for i in 0..MAX_PENDING_PAIR_REQUESTS {
        let req = PendingPairRequest {
            peer_fingerprint: hex::encode([i as u8; 32]),
            peer_name: format!("Peer{}", i),
            echo1: format!("ECHO1.{}", i),
            note: "สวัสดี".to_string(),
            sas: sas_ab.clone(),
            created_at: now + i as u64,
            expires_at: now + 3600,
        };
        assert!(store.upsert(req).expect("upsert within cap"));
    }

    // Check encrypted magic prefix on disk
    let raw_disk = std::fs::read(store.path()).expect("read encrypted store");
    assert!(raw_disk.starts_with(b"P2PECHO_PR1\x01"));

    // Dedupe update on existing fp succeeds
    let dup = PendingPairRequest {
        peer_fingerprint: hex::encode([0u8; 32]),
        peer_name: "Peer0-Updated".to_string(),
        echo1: "ECHO1.0u".to_string(),
        note: "updated".to_string(),
        sas: sas_ab.clone(),
        created_at: now + 100,
        expires_at: now + 3600,
    };
    assert!(store.upsert(dup).expect("dedupe upsert"));
    assert_eq!(store.list().expect("list").len(), MAX_PENDING_PAIR_REQUESTS);

    // 11th distinct entry returns Ok(false)
    let overflow = PendingPairRequest {
        peer_fingerprint: hex::encode([0xAAu8; 32]),
        peer_name: "Overflow".to_string(),
        echo1: "ECHO1.overflow".to_string(),
        note: String::new(),
        sas: sas_ab,
        created_at: now + 200,
        expires_at: now + 3600,
    };
    assert!(!store.upsert(overflow).expect("cap rejects 11th"));
    assert_eq!(store.list().expect("list").len(), MAX_PENDING_PAIR_REQUESTS);

    let _ = std::fs::remove_dir_all(&dir);
}
