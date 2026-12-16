//! Per-peer append-only JSONL chat & file transfer history (`<state_dir>/chats/<peer_fingerprint>.jsonl`)
//! with offline outbox tracking and path-traversal-safe filename sanitization.

use crate::storage::{ensure_state_dir, StorageError};
use serde::{Deserialize, Serialize};
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};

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

/// Appends one `ChatRecord` as a single UTF-8 JSON line to `<state_dir>/chats/<peer_fingerprint>.jsonl`.
pub fn append_record(state_dir: &Path, record: &ChatRecord) -> Result<(), StorageError> {
    let path = peer_chat_path(state_dir, &record.peer_fingerprint)?;
    let mut line = serde_json::to_string(record)?;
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

/// Loads up to the most recent `limit` chat records for `peer_fp` in chronological order.
/// If `limit == 0`, returns all stored records.
pub fn load_history(
    state_dir: &Path,
    peer_fp: &str,
    limit: usize,
) -> Result<Vec<ChatRecord>, StorageError> {
    let path = peer_chat_path(state_dir, peer_fp)?;
    if !path.exists() {
        return Ok(Vec::new());
    }

    let file = fs::File::open(&path)?;
    let reader = BufReader::new(file);
    let mut records = Vec::new();
    for line_res in reader.lines() {
        let line = line_res?;
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let rec: ChatRecord = serde_json::from_str(trimmed)?;
        records.push(rec);
    }

    if limit > 0 && records.len() > limit {
        let start = records.len() - limit;
        records.drain(0..start);
    }
    Ok(records)
}

/// Atomically updates the `status` field of `msg_id` inside `<state_dir>/chats/<peer_fp>.jsonl`
/// using temp-file write + `sync_all` + `rename`. Returns `true` if a matching message was updated.
pub fn update_status(
    state_dir: &Path,
    peer_fp: &str,
    msg_id: &str,
    new_status: &str,
) -> Result<bool, StorageError> {
    let path = peer_chat_path(state_dir, peer_fp)?;
    if !path.exists() {
        return Ok(false);
    }

    let mut records = load_history(state_dir, peer_fp, 0)?;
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

    let mut buf = String::new();
    for rec in &records {
        let line = serde_json::to_string(rec)?;
        buf.push_str(&line);
        buf.push('\n');
    }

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
        file.write_all(buf.as_bytes())?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp_path, &path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
        }
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res?;
    Ok(true)
}

/// Lists all outbound messages queued with `status == "pending"` for `peer_fp` in chronological order.
pub fn list_pending_outbox(
    state_dir: &Path,
    peer_fp: &str,
) -> Result<Vec<ChatRecord>, StorageError> {
    let all = load_history(state_dir, peer_fp, 0)?;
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
/// files located strictly inside `<state_dir>/received_files/`. Returns the number of removed records.
pub fn clear_peer_history(state_dir: &Path, peer_fp: &str) -> Result<usize, StorageError> {
    let _ = sanitize_peer_fp(peer_fp)?;
    let path = peer_chat_path(state_dir, peer_fp)?;
    if !path.exists() {
        return Ok(0);
    }

    let records = load_history(state_dir, peer_fp, 0)?;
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

/// Prunes records older than `max_age_secs` relative to `now_secs` from `<state_dir>/chats/<peer_fp>.jsonl`,
/// safely deletes any expired received media files inside `<state_dir>/received_files/`, and atomically
/// rewrites remaining records. Returns the number of pruned records.
pub fn prune_expired_messages(
    state_dir: &Path,
    peer_fp: &str,
    max_age_secs: u64,
    now_secs: u64,
) -> Result<usize, StorageError> {
    let _ = sanitize_peer_fp(peer_fp)?;
    if max_age_secs == 0 {
        return Ok(0);
    }

    let path = peer_chat_path(state_dir, peer_fp)?;
    if !path.exists() {
        return Ok(0);
    }

    let records = load_history(state_dir, peer_fp, 0)?;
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

    let mut buf = String::new();
    for rec in &kept {
        let line = serde_json::to_string(rec)?;
        buf.push_str(&line);
        buf.push('\n');
    }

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
        file.write_all(buf.as_bytes())?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp_path, &path)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
        }
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res?;
    Ok(pruned_count)
}
