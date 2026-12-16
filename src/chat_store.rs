//! Per-peer append-only JSONL chat & file transfer history (`<state_dir>/chats/<peer_fingerprint>.jsonl`)
//! with offline outbox tracking, path-traversal-safe filename sanitization, and optional
//! per-line `AES-256-GCM` (`ENC1.`) encryption at rest bound to the peer fingerprint via AAD.

use crate::storage::{ensure_state_dir, StorageError};
use aes_gcm::{
    aead::{Aead, Payload},
    Aes256Gcm, Key, KeyInit as _, Nonce,
};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

/// Prefix identifying an encrypted chat record line in `<state_dir>/chats/<peer_fp>.jsonl`.
pub const CHAT_LINE_ENC_PREFIX: &str = "ENC1.";

/// Persistent direct message or file transfer record stored per peer in JSONL format.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatRecord {
    pub id: String,
    #[serde(alias = "peer_fingerprint")]
    pub peer_fingerprint: String,
    /// `"in"` or `"out"`.
    pub direction: String,
    /// `"text"` or `"file"`.
    pub kind: String,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default, alias = "file_name")]
    pub file_name: Option<String>,
    #[serde(default, alias = "file_path")]
    pub file_path: Option<String>,
    #[serde(default, alias = "file_size")]
    pub file_size: Option<u64>,
    #[serde(default)]
    pub sha256: Option<String>,
    pub ts: u64,
    /// `"sent"`, `"pending"`, `"received"`, or `"failed"`.
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none", alias = "reply_to_id")]
    pub reply_to_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none", alias = "reply_to_preview")]
    pub reply_to_preview: Option<String>,
}

/// Sanitizes an untrusted filename received from a peer to prevent path traversal (`../`, `\`,
/// drive letters, null bytes, or control characters) while preserving valid UTF-8 characters
/// (such as Thai script, emojis, spaces, underscores, hyphens, and file extensions).
pub fn sanitize_filename(raw_name: &str) -> String {
    // Strip control chars (including '\0', '\r', '\n')
    let no_ctrl: String = raw_name.chars().filter(|c| !c.is_control()).collect();

    // Extract the final path component across both POSIX `/` and Windows `\` separators
    let last_segment = no_ctrl
        .split(['/', '\\'])
        .rev()
        .find(|seg| {
            let trimmed = seg.trim();
            !trimmed.is_empty() && trimmed != "." && trimmed != ".."
        })
        .unwrap_or("");

    // Strip any embedded `..` traversal patterns and Windows-forbidden characters
    let mut cleaned = last_segment.replace("..", "_");
    cleaned = cleaned
        .chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '_',
            other => other,
        })
        .collect();

    let trimmed = cleaned.trim_matches(|c: char| c == ' ' || c == '.');
    if trimmed.is_empty() {
        return "file.bin".to_string();
    }

    // Enforce a safe UTF-8 byte length ceiling (200 bytes) without splitting multi-byte codepoints
    let mut out = trimmed.to_string();
    if out.len() > 200 {
        let mut end = 200;
        while !out.is_char_boundary(end) {
            end -= 1;
        }
        out.truncate(end);
    }

    if out.is_empty() || out == "." || out == ".." {
        "file.bin".to_string()
    } else {
        out
    }
}

fn sanitize_peer_fp(peer_fp: &str) -> Result<String, StorageError> {
    let clean: String = peer_fp
        .trim()
        .chars()
        .filter(|c| c.is_ascii_hexdigit())
        .map(|c| c.to_ascii_lowercase())
        .collect();
    if clean.is_empty() {
        return Err(StorageError::InvalidHex("peer_fingerprint"));
    }
    Ok(clean)
}

fn chats_dir(state_dir: &Path) -> Result<PathBuf, StorageError> {
    ensure_state_dir(state_dir)?;
    let dir = state_dir.join("chats");
    ensure_state_dir(&dir)?;
    Ok(dir)
}

fn peer_chat_path(state_dir: &Path, peer_fp: &str) -> Result<PathBuf, StorageError> {
    let dir = chats_dir(state_dir)?;
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    Ok(dir.join(format!("{}.jsonl", safe_fp)))
}

fn chat_line_aad(safe_peer_fp: &str) -> Vec<u8> {
    format!("p2pecho-chat-line-v1:{}", safe_peer_fp).into_bytes()
}

fn encrypt_chat_record_line(
    record: &ChatRecord,
    safe_peer_fp: &str,
    storage_key: &[u8; 32],
) -> Result<String, StorageError> {
    let plaintext = Zeroizing::new(serde_json::to_vec(record)?);
    let mut nonce_bytes = [0u8; 12];
    getrandom::fill(&mut nonce_bytes).map_err(|_| StorageError::RngFailure)?;

    let key = Key::<Aes256Gcm>::try_from(storage_key.as_slice()).map_err(|_| {
        StorageError::StorageEncryptionError("invalid AES-256-GCM key size".to_string())
    })?;
    let cipher = Aes256Gcm::new(&key);
    let nonce = Nonce::try_from(nonce_bytes.as_slice()).map_err(|_| {
        StorageError::StorageEncryptionError("invalid AES-256-GCM nonce size".to_string())
    })?;
    let aad = chat_line_aad(safe_peer_fp);

    let ciphertext = cipher
        .encrypt(
            &nonce,
            Payload {
                msg: &plaintext,
                aad: &aad,
            },
        )
        .map_err(|_| {
            StorageError::StorageEncryptionError(
                "AES-256-GCM encryption failed for chat record".to_string(),
            )
        })?;

    let mut combined = Vec::with_capacity(12 + ciphertext.len());
    combined.extend_from_slice(&nonce_bytes);
    combined.extend_from_slice(&ciphertext);

    Ok(format!(
        "{}{}",
        CHAT_LINE_ENC_PREFIX,
        URL_SAFE_NO_PAD.encode(&combined)
    ))
}

fn decrypt_chat_record_line(
    enc_line: &str,
    safe_peer_fp: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<ChatRecord, StorageError> {
    let Some(key_bytes) = storage_key else {
        return Err(StorageError::StorageEncryptionError(
            "missing storage key to decrypt encrypted chat record".to_string(),
        ));
    };

    let b64_payload = enc_line
        .strip_prefix(CHAT_LINE_ENC_PREFIX)
        .ok_or_else(|| {
            StorageError::StorageEncryptionError("missing ENC1. prefix".to_string())
        })?;

    let raw = URL_SAFE_NO_PAD.decode(b64_payload).map_err(|_| {
        StorageError::StorageEncryptionError("invalid base64url payload in chat line".to_string())
    })?;
    if raw.len() < 12 + 16 {
        return Err(StorageError::StorageEncryptionError(
            "encrypted chat line payload too short".to_string(),
        ));
    }

    let nonce_bytes = &raw[..12];
    let ciphertext = &raw[12..];
    let aad = chat_line_aad(safe_peer_fp);

    let key = Key::<Aes256Gcm>::try_from(key_bytes.as_slice()).map_err(|_| {
        StorageError::StorageEncryptionError("invalid AES-256-GCM key size".to_string())
    })?;
    let cipher = Aes256Gcm::new(&key);
    let nonce = Nonce::try_from(nonce_bytes).map_err(|_| {
        StorageError::StorageEncryptionError("invalid AES-256-GCM nonce size".to_string())
    })?;

    let pt_vec = cipher
        .decrypt(
            &nonce,
            Payload {
                msg: ciphertext,
                aad: &aad,
            },
        )
        .map_err(|_| {
            StorageError::StorageEncryptionError(
                "failed to decrypt or authenticate chat record".to_string(),
            )
        })?;
    let pt = Zeroizing::new(pt_vec);
    let rec: ChatRecord = serde_json::from_slice(&pt)?;
    Ok(rec)
}

fn atomic_write_chat_bytes(path: &Path, bytes: &[u8]) -> Result<(), StorageError> {
    let mut nonce = [0u8; 4];
    let _ = getrandom::fill(&mut nonce);
    let suffix = hex::encode(nonce);
    let file_name = path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("chat.jsonl");
    let tmp_path = path.with_file_name(format!(".{}.tmp.{}", file_name, suffix));

    let write_res = (|| -> Result<(), StorageError> {
        let mut opts = OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut file = opts.open(&tmp_path)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp_path, path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
        }
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res
}

fn write_chat_records_plaintext(
    state_dir: &Path,
    peer_fp: &str,
    records: &[ChatRecord],
) -> Result<(), StorageError> {
    let path = peer_chat_path(state_dir, peer_fp)?;
    let mut buf = Zeroizing::new(String::new());
    for rec in records {
        let line = Zeroizing::new(serde_json::to_string(rec)?);
        buf.push_str(&line);
        buf.push('\n');
    }
    atomic_write_chat_bytes(&path, buf.as_bytes())
}

/// Atomically writes `records` to `<state_dir>/chats/<peer_fp>.jsonl` with every line encrypted
/// using `AES-256-GCM` (`ENC1.`) and bound to `peer_fp` via AAD.
pub fn write_chat_records_encrypted(
    state_dir: &Path,
    peer_fp: &str,
    records: &[ChatRecord],
    storage_key: &[u8; 32],
) -> Result<(), StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    let path = peer_chat_path(state_dir, &safe_fp)?;
    let mut buf = String::new();
    for rec in records {
        let enc_line = encrypt_chat_record_line(rec, &safe_fp, storage_key)?;
        buf.push_str(&enc_line);
        buf.push('\n');
    }
    atomic_write_chat_bytes(&path, buf.as_bytes())
}

fn read_chat_file_records(
    path: &Path,
    safe_peer_fp: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<(Vec<ChatRecord>, bool), StorageError> {
    let file = fs::File::open(path)?;
    let reader = BufReader::new(file);
    let mut records = Vec::new();
    let mut saw_plaintext = false;

    for line_res in reader.lines() {
        let line = Zeroizing::new(line_res?);
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.starts_with(CHAT_LINE_ENC_PREFIX) {
            let rec = decrypt_chat_record_line(trimmed, safe_peer_fp, storage_key)?;
            records.push(rec);
        } else {
            let rec: ChatRecord = serde_json::from_str(trimmed)?;
            saw_plaintext = true;
            records.push(rec);
        }
    }

    Ok((records, saw_plaintext))
}

/// Appends one `ChatRecord` as a single UTF-8 JSON line to `<state_dir>/chats/<peer_fingerprint>.jsonl`
/// in plaintext mode.
pub fn append_record(state_dir: &Path, record: &ChatRecord) -> Result<(), StorageError> {
    append_record_with_key(state_dir, record, None)
}

/// Appends one `ChatRecord` to `<state_dir>/chats/<peer_fingerprint>.jsonl`, encrypting the line
/// as `ENC1.<base64url(nonce || ciphertext)>` when `storage_key` is `Some`.
pub fn append_record_with_key(
    state_dir: &Path,
    record: &ChatRecord,
    storage_key: Option<&[u8; 32]>,
) -> Result<(), StorageError> {
    let safe_fp = sanitize_peer_fp(&record.peer_fingerprint)?;
    let path = peer_chat_path(state_dir, &safe_fp)?;
    let mut line = match storage_key {
        Some(key) => Zeroizing::new(encrypt_chat_record_line(record, &safe_fp, key)?),
        None => Zeroizing::new(serde_json::to_string(record)?),
    };
    line.push('\n');

    let mut opts = OpenOptions::new();
    opts.create(true).append(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts.open(&path)?;
    file.write_all(line.as_bytes())?;
    file.flush()?;
    file.sync_all()?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

/// Loads up to the most recent `limit` chat records for `peer_fp` in chronological order
/// (plaintext mode). If `limit == 0`, returns all stored records.
pub fn load_history(
    state_dir: &Path,
    peer_fp: &str,
    limit: usize,
) -> Result<Vec<ChatRecord>, StorageError> {
    load_history_with_key(state_dir, peer_fp, limit, None)
}

/// Loads up to the most recent `limit` chat records for `peer_fp` in chronological order,
/// decrypting `ENC1.` lines with `storage_key` and auto-migrating any legacy plaintext lines
/// atomically to `ENC1.` when `storage_key` is `Some`.
pub fn load_history_with_key(
    state_dir: &Path,
    peer_fp: &str,
    limit: usize,
    storage_key: Option<&[u8; 32]>,
) -> Result<Vec<ChatRecord>, StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    let path = peer_chat_path(state_dir, &safe_fp)?;
    if !path.exists() {
        return Ok(Vec::new());
    }

    let (mut records, saw_plaintext) = read_chat_file_records(&path, &safe_fp, storage_key)?;
    if saw_plaintext {
        if let Some(key) = storage_key {
            write_chat_records_encrypted(state_dir, &safe_fp, &records, key)?;
        }
    }

    if limit > 0 && records.len() > limit {
        let start = records.len() - limit;
        records.drain(0..start);
    }
    Ok(records)
}

/// Atomically updates the `status` field of `msg_id` inside `<state_dir>/chats/<peer_fp>.jsonl`
/// (plaintext mode). Returns `true` if a matching message was updated.
pub fn update_status(
    state_dir: &Path,
    peer_fp: &str,
    msg_id: &str,
    new_status: &str,
) -> Result<bool, StorageError> {
    update_status_with_key(state_dir, peer_fp, msg_id, new_status, None)
}

/// Atomically updates the `status` field of `msg_id` inside `<state_dir>/chats/<peer_fp>.jsonl`
/// using temp-file write + `sync_all` + `rename`, preserving `ENC1.` encryption when `storage_key`
/// is `Some`. Returns `true` if a matching message was updated.
pub fn update_status_with_key(
    state_dir: &Path,
    peer_fp: &str,
    msg_id: &str,
    new_status: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<bool, StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    let path = peer_chat_path(state_dir, &safe_fp)?;
    if !path.exists() {
        return Ok(false);
    }

    let mut records = load_history_with_key(state_dir, &safe_fp, 0, storage_key)?;
    let mut updated = false;
    for rec in &mut records {
        if rec.id == msg_id {
            rec.status = new_status.to_string();
            updated = true;
        }
    }
    if !updated {
        return Ok(false);
    }

    match storage_key {
        Some(key) => write_chat_records_encrypted(state_dir, &safe_fp, &records, key)?,
        None => write_chat_records_plaintext(state_dir, &safe_fp, &records)?,
    }
    Ok(true)
}

/// Lists all outbound messages queued with `status == "pending"` for `peer_fp` in chronological order
/// (plaintext mode).
pub fn list_pending_outbox(
    state_dir: &Path,
    peer_fp: &str,
) -> Result<Vec<ChatRecord>, StorageError> {
    list_pending_outbox_with_key(state_dir, peer_fp, None)
}

/// Lists all outbound messages queued with `status == "pending"` for `peer_fp` in chronological order,
/// decrypting records with `storage_key` when provided.
pub fn list_pending_outbox_with_key(
    state_dir: &Path,
    peer_fp: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<Vec<ChatRecord>, StorageError> {
    let all = load_history_with_key(state_dir, peer_fp, 0, storage_key)?;
    Ok(all
        .into_iter()
        .filter(|r| r.direction == "out" && r.status == "pending")
        .collect())
}

fn remove_safe_received_file(state_dir: &Path, file_path: &str) {
    let trimmed = file_path.trim();
    if trimmed.is_empty() {
        return;
    }
    let received_dir = state_dir.join("received_files");
    let Ok(canon_recv_dir) = fs::canonicalize(&received_dir) else {
        return;
    };
    let Ok(canon_target) = fs::canonicalize(Path::new(trimmed)) else {
        return;
    };
    if canon_target.starts_with(&canon_recv_dir)
        && canon_target != canon_recv_dir
        && canon_target.is_file()
    {
        let _ = fs::remove_file(&canon_target);
    }
}

/// Deletes `<state_dir>/chats/<peer_fp>.jsonl` and safely removes any associated received media
/// files located strictly inside `<state_dir>/received_files/` (plaintext mode).
pub fn clear_peer_history(state_dir: &Path, peer_fp: &str) -> Result<usize, StorageError> {
    clear_peer_history_with_key(state_dir, peer_fp, None)
}

/// Deletes `<state_dir>/chats/<peer_fp>.jsonl` and safely removes any associated received media
/// files located strictly inside `<state_dir>/received_files/`, decrypting records with `storage_key`.
pub fn clear_peer_history_with_key(
    state_dir: &Path,
    peer_fp: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<usize, StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    let path = peer_chat_path(state_dir, &safe_fp)?;
    if !path.exists() {
        return Ok(0);
    }

    let records = load_history_with_key(state_dir, &safe_fp, 0, storage_key)?;
    let removed_count = records.len();
    for rec in &records {
        if let Some(ref fp) = rec.file_path {
            remove_safe_received_file(state_dir, fp);
        }
    }

    if path.exists() {
        fs::remove_file(&path)?;
    }
    Ok(removed_count)
}

/// Deletes a single chat message matching `msg_id` from `<state_dir>/chats/<peer_fp>.jsonl`
/// (plaintext mode) and safely removes any associated received file inside `<state_dir>/received_files/`.
pub fn delete_message(
    state_dir: &Path,
    peer_fp: &str,
    msg_id: &str,
) -> Result<bool, StorageError> {
    delete_message_with_key(state_dir, peer_fp, msg_id, None)
}

/// Deletes a single chat message matching `msg_id` from `<state_dir>/chats/<peer_fp>.jsonl`,
/// safely removes any associated received file inside `<state_dir>/received_files/`, and atomically
/// rewrites remaining records (encrypted as `ENC1.` when `storage_key` is `Some`).
pub fn delete_message_with_key(
    state_dir: &Path,
    peer_fp: &str,
    msg_id: &str,
    storage_key: Option<&[u8; 32]>,
) -> Result<bool, StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    let target_id = msg_id.trim();
    if target_id.is_empty() {
        return Ok(false);
    }

    let path = peer_chat_path(state_dir, &safe_fp)?;
    if !path.exists() {
        return Ok(false);
    }

    let records = load_history_with_key(state_dir, &safe_fp, 0, storage_key)?;
    if records.is_empty() {
        return Ok(false);
    }

    let mut kept = Vec::with_capacity(records.len());
    let mut removed = Vec::new();
    for rec in records {
        if rec.id == target_id {
            removed.push(rec);
        } else {
            kept.push(rec);
        }
    }

    if removed.is_empty() {
        return Ok(false);
    }

    for rec in &removed {
        if let Some(ref fp) = rec.file_path {
            remove_safe_received_file(state_dir, fp);
        }
    }

    if kept.is_empty() {
        if path.exists() {
            fs::remove_file(&path)?;
        }
        return Ok(true);
    }

    match storage_key {
        Some(key) => write_chat_records_encrypted(state_dir, &safe_fp, &kept, key)?,
        None => write_chat_records_plaintext(state_dir, &safe_fp, &kept)?,
    }
    Ok(true)
}

/// Prunes records older than `max_age_secs` relative to `now_secs` from `<state_dir>/chats/<peer_fp>.jsonl`
/// (plaintext mode).
pub fn prune_expired_messages(
    state_dir: &Path,
    peer_fp: &str,
    max_age_secs: u64,
    now_secs: u64,
) -> Result<usize, StorageError> {
    prune_expired_messages_with_key(state_dir, peer_fp, max_age_secs, now_secs, None)
}

/// Prunes records older than `max_age_secs` relative to `now_secs` from `<state_dir>/chats/<peer_fp>.jsonl`,
/// safely deletes any expired received media files inside `<state_dir>/received_files/`, and atomically
/// rewrites remaining records (encrypted as `ENC1.` when `storage_key` is `Some`).
pub fn prune_expired_messages_with_key(
    state_dir: &Path,
    peer_fp: &str,
    max_age_secs: u64,
    now_secs: u64,
    storage_key: Option<&[u8; 32]>,
) -> Result<usize, StorageError> {
    let safe_fp = sanitize_peer_fp(peer_fp)?;
    if max_age_secs == 0 {
        return Ok(0);
    }

    let path = peer_chat_path(state_dir, &safe_fp)?;
    if !path.exists() {
        return Ok(0);
    }

    let records = load_history_with_key(state_dir, &safe_fp, 0, storage_key)?;
    if records.is_empty() {
        return Ok(0);
    }

    let mut kept = Vec::with_capacity(records.len());
    let mut expired = Vec::new();
    for rec in records {
        if now_secs.saturating_sub(rec.ts) > max_age_secs {
            expired.push(rec);
        } else {
            kept.push(rec);
        }
    }

    if expired.is_empty() {
        return Ok(0);
    }

    let pruned_count = expired.len();
    for rec in &expired {
        if let Some(ref fp) = rec.file_path {
            remove_safe_received_file(state_dir, fp);
        }
    }

    if kept.is_empty() {
        if path.exists() {
            fs::remove_file(&path)?;
        }
        return Ok(pruned_count);
    }

    match storage_key {
        Some(key) => write_chat_records_encrypted(state_dir, &safe_fp, &kept, key)?,
        None => write_chat_records_plaintext(state_dir, &safe_fp, &kept)?,
    }
    Ok(pruned_count)
}

/// Scans `<state_dir>/chats/*.jsonl` (64-hex peer fingerprint stems) and atomically migrates any
/// file containing legacy plaintext JSON lines to `ENC1.` encrypted lines using `storage_key`.
/// Returns the number of chat files migrated.
pub fn migrate_all_chats_to_encrypted(
    state_dir: &Path,
    storage_key: &[u8; 32],
) -> Result<usize, StorageError> {
    let dir = state_dir.join("chats");
    if !dir.exists() {
        return Ok(0);
    }

    let mut migrated_count = 0usize;
    for entry in fs::read_dir(&dir)? {
        let entry = entry?;
        if !entry.file_type()?.is_file() {
            continue;
        }
        let file_name_os = entry.file_name();
        let Some(file_name) = file_name_os.to_str() else {
            continue;
        };
        let Some(stem) = file_name.strip_suffix(".jsonl") else {
            continue;
        };
        if stem.len() != 64 || !stem.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let safe_fp = stem.to_ascii_lowercase();
        let (records, saw_plaintext) =
            read_chat_file_records(&entry.path(), &safe_fp, Some(storage_key))?;
        if saw_plaintext {
            write_chat_records_encrypted(state_dir, &safe_fp, &records, storage_key)?;
            migrated_count += 1;
        }
    }
    Ok(migrated_count)
}

/// Reads all `<state_dir>/chats/*.jsonl` (64-hex stems) using `old_key` (or plaintext if `None`)
/// and atomically re-encrypts each file with `new_key`. Returns the number of chat files re-encrypted.
pub fn reencrypt_all_chats(
    state_dir: &Path,
    old_key: Option<&[u8; 32]>,
    new_key: &[u8; 32],
) -> Result<usize, StorageError> {
    let dir = state_dir.join("chats");
    if !dir.exists() {
        return Ok(0);
    }

    let mut reencrypted_count = 0usize;
    for entry in fs::read_dir(&dir)? {
        let entry = entry?;
        if !entry.file_type()?.is_file() {
            continue;
        }
        let file_name_os = entry.file_name();
        let Some(file_name) = file_name_os.to_str() else {
            continue;
        };
        let Some(stem) = file_name.strip_suffix(".jsonl") else {
            continue;
        };
        if stem.len() != 64 || !stem.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let safe_fp = stem.to_ascii_lowercase();
        let (records, _) = read_chat_file_records(&entry.path(), &safe_fp, old_key)?;
        write_chat_records_encrypted(state_dir, &safe_fp, &records, new_key)?;
        reencrypted_count += 1;
    }
    Ok(reencrypted_count)
}
