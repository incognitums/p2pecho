//! Platform-neutral synchronous/non-blocking `TalkEngine` facade for Android JNI and desktop FFI.

use crate::call::{
    CallConfig, CallEvent, CallSession, IncomingSessionKind, PreparedDirectSession,
    MAX_EARLY_MEDIA_PCM_BYTES,
};
use crate::chat_store::{self, sanitize_filename, ChatRecord};
use crate::pairing::PairingBundle;
use crate::storage::{
    ensure_state_dir, export_encrypted_backup_to_file, import_encrypted_backup, ContactRecord,
    ContactStore, PendingPairRequest, PendingPairStore, StoredIdentity, PAIR_REQUEST_TTL_SECS,
};
use crate::transport::TalkEndpoint;
use crate::wire::{
    DirectAckPayload, DirectTextPayload, FileEndPayload, FileStartPayload, FrameType,
    FILE_CHUNK_SIZE,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::fs::{self, OpenOptions};
use std::io::{BufWriter, Read, Write};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::oneshot;
use tokio::task::JoinHandle;
use zeroize::{Zeroize, Zeroizing};

/// High-level engine events drained by UI / Android Kotlin via `TalkEngine::poll_events_json`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type")]
pub enum EngineEvent {
    #[serde(rename_all = "camelCase")]
    IncomingCall {
        caller_name: String,
        fingerprint: String,
    },
    #[serde(rename_all = "camelCase")]
    CallWaiting {
        caller_name: String,
        fingerprint: String,
    },
    #[serde(rename_all = "camelCase")]
    CallWaitingEnded {
        reason: String,
    },
    #[serde(rename_all = "camelCase")]
    DialRinging {
        peer_name: String,
        remote_early_media: bool,
    },
    #[serde(rename_all = "camelCase")]
    Connected {
        peer_name: String,
        route: String,
        rtt_ms: Option<f64>,
        mode: String,
        epoch: u32,
        #[serde(default)]
        codec: String,
    },
    #[serde(rename_all = "camelCase")]
    Chat {
        text: String,
        ts: u64,
    },
    #[serde(rename_all = "camelCase")]
    DirectMessage {
        id: String,
        peer_fingerprint: String,
        peer_name: String,
        text: String,
        ts: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reply_to_id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reply_to_preview: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    DirectFileReceived {
        id: String,
        peer_fingerprint: String,
        peer_name: String,
        file_name: String,
        file_path: String,
        file_size: u64,
        sha256: String,
        ts: u64,
    },
    #[serde(rename_all = "camelCase")]
    Rekeyed {
        epoch: u32,
    },
    #[serde(rename_all = "camelCase")]
    Muted {
        muted: bool,
    },
    #[serde(rename_all = "camelCase")]
    Hangup {
        reason: String,
    },
    #[serde(rename_all = "camelCase")]
    Error {
        message: String,
    },
    #[serde(rename_all = "camelCase")]
    Diagnostic {
        tag: String,
        message: String,
    },
    #[serde(rename_all = "camelCase")]
    PairRequestReceived {
        peer_fingerprint: String,
        peer_name: String,
        note: String,
        sas: String,
        expires_at: u64,
    },
    #[serde(rename_all = "camelCase")]
    PairRequestAccepted {
        peer_fingerprint: String,
        peer_name: String,
    },
}

/// Maximum number of concurrent unauthenticated incoming QUIC/PQ handshakes.
pub const MAX_CONCURRENT_INCOMING_HANDSHAKES: usize = 32;
/// Maximum total number of queued [`EngineEvent`] items before oldest low-priority eviction.
pub const MAX_ENGINE_EVENTS: usize = 256;
/// Queue depth ceiling above which new [`EngineEvent::Diagnostic`] events are dropped.
pub const MAX_DIAGNOSTIC_QUEUE_DEPTH: usize = 64;
/// Minimum interval between emitted unauthenticated accept/handshake diagnostic messages.
pub const ACCEPT_NOISE_LOG_INTERVAL: std::time::Duration = std::time::Duration::from_secs(30);

struct AcceptNoiseRateLimiter {
    interval: std::time::Duration,
    state: Mutex<(Option<std::time::Instant>, u64)>,
}

impl AcceptNoiseRateLimiter {
    fn new() -> Self {
        Self::with_interval(ACCEPT_NOISE_LOG_INTERVAL)
    }

    fn with_interval(interval: std::time::Duration) -> Self {
        Self {
            interval,
            state: Mutex::new((None, 0)),
        }
    }

    fn record(&self, message: &str) -> Option<String> {
        let now = std::time::Instant::now();
        let mut guard = self.state.lock().ok()?;
        let (last_emit, suppressed) = &mut *guard;
        match *last_emit {
            None => {
                *last_emit = Some(now);
                Some(message.to_string())
            }
            Some(prev) if now.duration_since(prev) >= self.interval => {
                *last_emit = Some(now);
                let count = *suppressed;
                *suppressed = 0;
                if count > 0 {
                    Some(format!("{} (suppressed {} similar errors)", message, count))
                } else {
                    Some(message.to_string())
                }
            }
            Some(_) => {
                *suppressed += 1;
                None
            }
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct IdentitySummaryJson {
    display_name: String,
    fingerprint: String,
    endpoint_id: String,
    echo1: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ContactSummaryJson {
    name: String,
    alias: Option<String>,
    peer_fingerprint: String,
    endpoint_id: String,
    direct_addr: Option<String>,
    added_at: u64,
}

impl From<&ContactRecord> for ContactSummaryJson {
    fn from(c: &ContactRecord) -> Self {
        Self {
            name: c.name.clone(),
            alias: c.alias.clone(),
            peer_fingerprint: c.peer_fingerprint.clone(),
            endpoint_id: c.endpoint_id.clone(),
            direct_addr: c.direct_addr.clone(),
            added_at: c.added_at,
        }
    }
}

enum IncomingDecision {
    Accept(oneshot::Sender<Result<(), String>>),
    Reject(String),
}

struct PendingIncomingSlot {
    decision_tx: oneshot::Sender<IncomingDecision>,
    early_media_tx: Option<oneshot::Sender<Vec<u8>>>,
}

#[derive(Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct RelayConfigFile {
    custom_relay_url: Option<String>,
}

/// Runtime-only gate controlling whether unpaired peers may send one-way `PairRequest`s.
/// Always defaults to [`PairRequestMode::Off`] (fail-closed) when a `TalkEngine` is created.
#[derive(Clone, Debug)]
enum PairRequestMode {
    Off,
    Window { expires_at: u64 },
    Always,
}

impl PairRequestMode {
    fn is_open_mut(&mut self, now: u64) -> bool {
        match *self {
            Self::Off => false,
            Self::Always => true,
            Self::Window { expires_at } => {
                if now >= expires_at {
                    *self = Self::Off;
                    false
                } else {
                    true
                }
            }
        }
    }

    fn as_status(&mut self, now: u64) -> (&'static str, Option<u64>, u64) {
        match *self {
            Self::Off => ("off", None, 0),
            Self::Always => ("always", None, 0),
            Self::Window { expires_at } => {
                if now >= expires_at {
                    *self = Self::Off;
                    ("off", None, 0)
                } else {
                    ("window", Some(expires_at), expires_at - now)
                }
            }
        }
    }
}

fn is_pair_request_mode_open(mode: &Arc<Mutex<PairRequestMode>>) -> bool {
    let now = now_unix_secs();
    mode.lock()
        .map(|mut g| g.is_open_mut(now))
        .unwrap_or(false)
}

/// Thread-safe, synchronous facade wrapping `tokio::runtime::Runtime`, `StoredIdentity`,
/// `ContactStore`, `TalkEndpoint`, active `CallSession`, and a non-blocking `EngineEvent` queue.
pub struct TalkEngine {
    rt: Runtime,
    state_dir: PathBuf,
    contacts: ContactStore,
    pending_pairs: PendingPairStore,
    pair_request_mode: Arc<Mutex<PairRequestMode>>,
    storage_key: Arc<RwLock<Option<Zeroizing<[u8; 32]>>>>,
    identity: Mutex<Option<StoredIdentity>>,
    endpoint: Mutex<Option<TalkEndpoint>>,
    custom_relay_url: Mutex<Option<String>>,
    active_session: Arc<Mutex<Option<Arc<CallSession>>>>,
    pending_incoming: Arc<Mutex<Option<PendingIncomingSlot>>>,
    dial_cancel: Arc<Mutex<Option<oneshot::Sender<()>>>>,
    listen_task: Mutex<Option<JoinHandle<()>>>,
    event_pump_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    events: Arc<Mutex<VecDeque<EngineEvent>>>,
    early_media_frames: Arc<Mutex<VecDeque<Vec<u8>>>>,
    call_config: CallConfig,
}

impl TalkEngine {
    /// Creates a new `TalkEngine` rooted at `state_dir` with a dedicated multi-thread Tokio runtime.
    pub fn new(state_dir: PathBuf) -> Result<Self, String> {
        crate::storage::ensure_state_dir(&state_dir).map_err(|e| e.to_string())?;
        let rt = Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("p2pecho-engine")
            .build()
            .map_err(|e| format!("failed to build tokio runtime: {}", e))?;

        let contacts = ContactStore::from_state_dir(&state_dir);
        let pending_pairs = PendingPairStore::from_state_dir(&state_dir);
        let initial_relay = load_relay_config(&state_dir);
        Ok(Self {
            rt,
            state_dir,
            contacts,
            pending_pairs,
            pair_request_mode: Arc::new(Mutex::new(PairRequestMode::Off)),
            storage_key: Arc::new(RwLock::new(None)),
            identity: Mutex::new(None),
            endpoint: Mutex::new(None),
            custom_relay_url: Mutex::new(initial_relay),
            active_session: Arc::new(Mutex::new(None)),
            pending_incoming: Arc::new(Mutex::new(None)),
            dial_cancel: Arc::new(Mutex::new(None)),
            listen_task: Mutex::new(None),
            event_pump_task: Arc::new(Mutex::new(None)),
            events: Arc::new(Mutex::new(VecDeque::new())),
            early_media_frames: Arc::new(Mutex::new(VecDeque::new())),
            call_config: CallConfig::default(),
        })
    }

    fn current_storage_key(&self) -> Option<Zeroizing<[u8; 32]>> {
        self.storage_key.read().ok().and_then(|g| g.clone())
    }

    fn set_storage_key(&self, key: Option<Zeroizing<[u8; 32]>>) {
        let mut raw_copy = key.as_ref().map(|k| **k);
        if let Ok(mut guard) = self.storage_key.write() {
            *guard = key;
        }
        self.contacts.set_storage_key(raw_copy);
        self.pending_pairs.set_storage_key(raw_copy);
        if let Some(ref mut raw) = raw_copy {
            raw.zeroize();
        }
    }

    /// Generates a new PQ-Hybrid identity, encrypts `identity.enc` to `state_dir`, binds the local
    /// `TalkEndpoint`, and returns JSON `{ "displayName", "fingerprint", "endpointId", "echo1" }`.
    pub fn init_identity(
        &self,
        display_name: &str,
        passphrase: Option<&str>,
    ) -> Result<String, String> {
        let clean_name = display_name.trim();
        if clean_name.is_empty() {
            return Err("display_name must not be empty".to_string());
        }
        let prev_key = self.current_storage_key();
        let existing_contacts = if self.state_dir.join("contacts.json").exists() {
            self.contacts.list().ok()
        } else {
            None
        };

        let id = StoredIdentity::generate(clean_name).map_err(|e| e.to_string())?;
        let new_key = id.derive_storage_key();
        id.save_to_state_dir(&self.state_dir, passphrase)
            .map_err(|e| e.to_string())?;

        self.set_storage_key(Some(new_key.clone()));
        if let Some(records) = existing_contacts {
            self.contacts
                .replace_all(&records)
                .map_err(|e| e.to_string())?;
        }
        if self.state_dir.join("chats").exists() {
            chat_store::reencrypt_all_chats(&self.state_dir, prev_key.as_deref(), &*new_key)
                .map_err(|e| e.to_string())?;
        }

        self.reset_endpoint();
        {
            let mut guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
            *guard = Some(id.clone());
        }
        self.build_identity_summary_json(&id)
    }

    /// Unlocks `<state_dir>/identity.enc` with `passphrase` (`None` for `--no-passphrase` mode),
    /// migrates any legacy plaintext `contacts.json` and `chats/*.jsonl` to encrypted storage,
    /// binds the local `TalkEndpoint`, and returns `{ "displayName", "fingerprint", "endpointId", "echo1" }`.
    pub fn unlock_identity(&self, passphrase: Option<&str>) -> Result<String, String> {
        let id = StoredIdentity::load_from_state_dir(&self.state_dir, passphrase)
            .map_err(|e| e.to_string())?;
        let key = id.derive_storage_key();
        self.set_storage_key(Some(key.clone()));
        self.contacts
            .migrate_to_encrypted()
            .map_err(|e| e.to_string())?;
        chat_store::migrate_all_chats_to_encrypted(&self.state_dir, &*key)
            .map_err(|e| e.to_string())?;

        self.reset_endpoint();
        {
            let mut guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
            *guard = Some(id.clone());
        }
        self.build_identity_summary_json(&id)
    }

    /// Returns JSON `{ "displayName", "fingerprint", "endpointId", "echo1" }` for the currently
    /// unlocked identity.
    pub fn whoami_json(&self) -> Result<String, String> {
        let id = self.require_identity()?;
        self.build_identity_summary_json(&id)
    }

    /// Exports the current identity, contacts, and optional text/file chat metadata to an
    /// encrypted `.p2pecho-backup` archive at `out_path` and returns `BackupSummary` JSON.
    pub fn export_backup_to_file(
        &self,
        out_path: &Path,
        passphrase: &str,
        include_chats: bool,
    ) -> Result<String, String> {
        let id = self.require_identity()?;
        let summary = export_encrypted_backup_to_file(
            &self.state_dir,
            &id,
            out_path,
            passphrase,
            include_chats,
        )
        .map_err(|e| e.to_string())?;
        serde_json::to_string(&summary).map_err(|e| e.to_string())
    }

    /// Atomically decrypts, validates, and restores a `.p2pecho-backup` archive from `in_path`,
    /// updates the active in-memory identity, resets the endpoint, and returns `BackupSummary` JSON.
    pub fn import_backup_from_file(
        &self,
        in_path: &Path,
        passphrase: &str,
    ) -> Result<String, String> {
        const MAX_BACKUP_FILE_BYTES: u64 = 50 * 1024 * 1024;

        let has_active_call = self
            .active_session
            .lock()
            .map(|g| g.is_some())
            .unwrap_or(false)
            || self
                .pending_incoming
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false)
            || self
                .dial_cancel
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false);
        if has_active_call {
            return Err("cannot restore backup during an active call".to_string());
        }

        let meta =
            fs::metadata(in_path).map_err(|e| format!("cannot access backup file: {}", e))?;
        if !meta.is_file() {
            return Err("backup path is not a regular file".to_string());
        }
        if meta.len() > MAX_BACKUP_FILE_BYTES {
            return Err("backup file exceeds 50 MiB limit".to_string());
        }

        let backup_bytes =
            fs::read(in_path).map_err(|e| format!("failed to read backup file: {}", e))?;

        let (restored_identity, summary) =
            import_encrypted_backup(&self.state_dir, &backup_bytes, passphrase)
                .map_err(|e| e.to_string())?;
        let restored_key = restored_identity.derive_storage_key();

        self.set_storage_key(Some(restored_key));
        {
            let mut guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
            *guard = Some(restored_identity);
        }
        self.reset_endpoint();

        serde_json::to_string(&summary).map_err(|e| e.to_string())
    }

    /// Decodes a `ECHO1.<payload>` pairing bundle, stores/updates the contact in `contacts.json`,
    /// and returns the saved contact as JSON.
    pub fn pair_add(
        &self,
        echo1_code: &str,
        alias_override: Option<&str>,
    ) -> Result<String, String> {
        let bundle = PairingBundle::decode(echo1_code).map_err(|e| e.to_string())?;
        let record = ContactRecord::from_pairing_bundle(&bundle, alias_override);
        self.contacts
            .add_or_update(record.clone())
            .map_err(|e| e.to_string())?;
        let summary = ContactSummaryJson::from(&record);
        serde_json::to_string(&summary).map_err(|e| e.to_string())
    }

    /// Lists all paired contacts from `contacts.json` as a JSON array.
    pub fn list_contacts_json(&self) -> Result<String, String> {
        let records = self.contacts.list().map_err(|e| e.to_string())?;
        let summaries: Vec<ContactSummaryJson> =
            records.iter().map(ContactSummaryJson::from).collect();
        serde_json::to_string(&summaries).map_err(|e| e.to_string())
    }

    /// Updates the local nickname (`alias`) of an existing contact matched by fingerprint or name,
    /// persisting atomically in encrypted `contacts.json` and returning `ContactSummaryJson`.
    pub fn rename_contact(
        &self,
        peer_fp_or_name: &str,
        new_alias: Option<&str>,
    ) -> Result<String, String> {
        let updated = self
            .contacts
            .update_alias(peer_fp_or_name, new_alias.map(str::to_string))
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "contact not found".to_string())?;
        let summary = ContactSummaryJson::from(&updated);
        serde_json::to_string(&summary).map_err(|e| e.to_string())
    }

    /// Removes a paired contact matching `name_or_fp` (by name, alias, or hex fingerprint).
    pub fn remove_contact(&self, name_or_fp: &str) -> Result<bool, String> {
        let q = name_or_fp.trim();
        if q.is_empty() {
            return Ok(false);
        }
        if self.contacts.remove(q).map_err(|e| e.to_string())? {
            return Ok(true);
        }
        if let Some(found) = self
            .contacts
            .list()
            .map_err(|e| e.to_string())?
            .into_iter()
            .find(|c| c.peer_fingerprint.eq_ignore_ascii_case(q))
        {
            return self
                .contacts
                .remove(&found.name)
                .map_err(|e| e.to_string());
        }
        Ok(false)
    }

    /// Configures the runtime-only receive window for incoming one-way pair requests.
    /// Accepted modes: `"off"`, `"window"` (clamped to `60..=3600s`, default `600s` if `0`), `"always"`.
    pub fn set_pair_request_mode(&self, mode: &str, duration_secs: u64) -> Result<String, String> {
        let now = now_unix_secs();
        let new_mode = match mode.trim().to_ascii_lowercase().as_str() {
            "off" => PairRequestMode::Off,
            "always" => PairRequestMode::Always,
            "window" => {
                let dur = if duration_secs == 0 {
                    600
                } else {
                    duration_secs.clamp(60, 3600)
                };
                PairRequestMode::Window {
                    expires_at: now.saturating_add(dur),
                }
            }
            other => {
                return Err(format!(
                    "invalid pair request mode '{}' (expected off, window, or always)",
                    other
                ));
            }
        };
        {
            let mut guard = self
                .pair_request_mode
                .lock()
                .map_err(|_| "pair_request_mode lock poisoned")?;
            *guard = new_mode;
        }
        self.get_pair_request_status_json()
    }

    /// Returns JSON `{"mode":"off"|"window"|"always","expiresAt":<u64|null>,"remainingSecs":<u64>,"pendingCount":<usize>}`.
    pub fn get_pair_request_status_json(&self) -> Result<String, String> {
        let now = now_unix_secs();
        let (mode_str, expires_at, remaining_secs) = {
            let mut guard = self
                .pair_request_mode
                .lock()
                .map_err(|_| "pair_request_mode lock poisoned")?;
            guard.as_status(now)
        };
        let pending_count = self
            .pending_pairs
            .list()
            .map_err(|e| e.to_string())?
            .len();
        Ok(serde_json::json!({
            "mode": mode_str,
            "expiresAt": expires_at,
            "remainingSecs": remaining_secs,
            "pendingCount": pending_count,
        })
        .to_string())
    }

    /// Sends a one-way verified pair request to `peer_echo1`. Saves the peer into `contacts.json`
    /// only when the responder returns `"pending"` or `"already_paired"` with a matching 6-digit SAS.
    pub fn send_pair_request(
        &self,
        peer_echo1: &str,
        alias: Option<&str>,
        note: Option<&str>,
    ) -> Result<String, String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        let peer_bundle = PairingBundle::decode(peer_echo1).map_err(|e| e.to_string())?;
        if peer_bundle.peer_fingerprint == id.fingerprint() {
            return Err("cannot send pair request to yourself".to_string());
        }
        let remote_addr = peer_bundle.iroh_endpoint_addr().map_err(|e| e.to_string())?;
        let local_direct_addr = {
            let ep_addr = self.rt.block_on(ep.addr());
            extract_direct_addr(&ep_addr)
        };
        let note_str = note.unwrap_or("");

        let ack = self.rt.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(15), async {
                let conn = ep.connect(remote_addr).await.map_err(|e| e.to_string())?;
                CallSession::send_pair_request(conn, &id, local_direct_addr, &peer_bundle, note_str)
                    .await
                    .map_err(|e| e.to_string())
            })
            .await
            .map_err(|_| "pair request timed out after 15s".to_string())?
        })?;

        let peer_fp_hex = hex::encode(peer_bundle.peer_fingerprint);
        let peer_name = alias
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or_else(|| peer_bundle.name.clone());

        if ack.status == "pending" || ack.status == "already_paired" {
            let record = ContactRecord::from_pairing_bundle(&peer_bundle, alias);
            self.contacts
                .add_or_update(record)
                .map_err(|e| e.to_string())?;
        }

        Ok(serde_json::json!({
            "status": ack.status,
            "sas": ack.sas,
            "peerFingerprint": peer_fp_hex,
            "peerName": peer_name,
        })
        .to_string())
    }

    /// Lists all non-expired pending incoming pair requests as a JSON array.
    pub fn list_pair_requests_json(&self) -> Result<String, String> {
        let items = self.pending_pairs.list().map_err(|e| e.to_string())?;
        serde_json::to_string(&items).map_err(|e| e.to_string())
    }

    /// Accepts a pending pair request by fingerprint, persists the contact into `contacts.json`,
    /// removes it from the pending inbox, and sends a best-effort `PairAccepted` callback.
    pub fn accept_pair_request(
        &self,
        peer_fingerprint: &str,
        alias: Option<&str>,
    ) -> Result<String, String> {
        let id = self.require_identity()?;
        let req = self
            .pending_pairs
            .get_by_fingerprint(peer_fingerprint)
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "pending pair request not found or expired".to_string())?;
        let bundle = PairingBundle::decode(&req.echo1).map_err(|e| e.to_string())?;
        if !hex::encode(bundle.peer_fingerprint).eq_ignore_ascii_case(&req.peer_fingerprint) {
            return Err("pending pair request fingerprint mismatch".to_string());
        }

        let record = ContactRecord::from_pairing_bundle(&bundle, alias);
        let saved_name = record
            .alias
            .clone()
            .filter(|a| !a.trim().is_empty())
            .unwrap_or_else(|| record.name.clone());
        self.contacts
            .add_or_update(record)
            .map_err(|e| e.to_string())?;
        let _ = self
            .pending_pairs
            .remove(&req.peer_fingerprint)
            .map_err(|e| e.to_string())?;

        let notified = match self.ensure_endpoint(&id) {
            Ok(ep) => match bundle.iroh_endpoint_addr() {
                Ok(remote_addr) => self.rt.block_on(async {
                    tokio::time::timeout(std::time::Duration::from_secs(8), async {
                        let conn = ep.connect(remote_addr).await?;
                        CallSession::send_pair_accepted(conn, &id, &bundle).await
                    })
                    .await
                    .map(|r| r.is_ok())
                    .unwrap_or(false)
                }),
                Err(_) => false,
            },
            Err(_) => false,
        };

        Ok(serde_json::json!({
            "peerFingerprint": req.peer_fingerprint,
            "peerName": saved_name,
            "notified": notified,
        })
        .to_string())
    }

    /// Rejects and deletes a pending incoming pair request without adding the peer to `contacts.json`.
    pub fn reject_pair_request(&self, peer_fingerprint: &str) -> Result<bool, String> {
        self.pending_pairs
            .remove(peer_fingerprint)
            .map_err(|e| e.to_string())
    }

    /// Starts background listening for incoming `p2pecho/1` calls and silent direct
    /// messages / file transfers on the local `TalkEndpoint`.
    pub fn start_listen(&self) -> Result<(), String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        self.stop_listen();

        let state_dir = self.state_dir.clone();
        let contacts = self.contacts.clone();
        let pending_pairs = self.pending_pairs.clone();
        let pair_mode = Arc::clone(&self.pair_request_mode);
        let storage_key = Arc::clone(&self.storage_key);
        let events = Arc::clone(&self.events);
        let pending_incoming = Arc::clone(&self.pending_incoming);
        let active_session = Arc::clone(&self.active_session);
        let dial_cancel = Arc::clone(&self.dial_cancel);
        let event_pump_task = Arc::clone(&self.event_pump_task);
        let call_config = self.call_config.clone();

        let handshake_permits = Arc::new(tokio::sync::Semaphore::new(
            MAX_CONCURRENT_INCOMING_HANDSHAKES,
        ));
        let accept_limiter = Arc::new(AcceptNoiseRateLimiter::new());
        let handshake_limiter = Arc::new(AcceptNoiseRateLimiter::new());

        let handle = self.rt.spawn(async move {
            loop {
                let incoming = match ep.accept_incoming().await {
                    Ok(inc) => inc,
                    Err(e) => {
                        let msg = e.to_string();
                        if msg.contains("endpoint closed") {
                            break;
                        }
                        if let Some(diag) = accept_limiter.record(&msg) {
                            push_event(
                                &events,
                                EngineEvent::Diagnostic {
                                    tag: "ACCEPT".to_string(),
                                    message: diag,
                                },
                            );
                        }
                        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                        continue;
                    }
                };

                let permit = match handshake_permits.clone().try_acquire_owned() {
                    Ok(p) => p,
                    Err(_) => {
                        drop(incoming);
                        if let Some(diag) = accept_limiter
                            .record("dropped incoming handshake (concurrency cap reached)")
                        {
                            push_event(
                                &events,
                                EngineEvent::Diagnostic {
                                    tag: "ACCEPT".to_string(),
                                    message: diag,
                                },
                            );
                        }
                        continue;
                    }
                };

                let id_c = id.clone();
                let contacts_c = contacts.clone();
                let pending_pairs_c = pending_pairs.clone();
                let pair_mode_c = Arc::clone(&pair_mode);
                let storage_key_c = Arc::clone(&storage_key);
                let state_dir_c = state_dir.clone();
                let events_c = Arc::clone(&events);
                let pending_incoming_c = Arc::clone(&pending_incoming);
                let active_session_c = Arc::clone(&active_session);
                let dial_cancel_c = Arc::clone(&dial_cancel);
                let event_pump_task_c = Arc::clone(&event_pump_task);
                let call_config_c = call_config.clone();
                let accept_limiter_c = Arc::clone(&accept_limiter);
                let handshake_limiter_c = Arc::clone(&handshake_limiter);

                tokio::spawn(async move {
                    let conn = match incoming.finish().await {
                        Ok(c) => c,
                        Err(e) => {
                            let msg = e.to_string();
                            if !msg.contains("endpoint closed") {
                                if let Some(diag) = accept_limiter_c.record(&msg) {
                                    push_event(
                                        &events_c,
                                        EngineEvent::Diagnostic {
                                            tag: "ACCEPT".to_string(),
                                            message: diag,
                                        },
                                    );
                                }
                            }
                            return;
                        }
                    };

                    let allow_pair_requests = is_pair_request_mode_open(&pair_mode_c);
                    let incoming_kind = match CallSession::prepare_incoming_from_conn_with_options(
                        conn,
                        &id_c,
                        &contacts_c,
                        allow_pair_requests,
                    )
                    .await
                        {
                            Ok(k) => k,
                            Err(e) => {
                                let msg = e.to_string();
                                if !msg.contains("endpoint closed") {
                                    if let Some(diag) = handshake_limiter_c.record(&msg) {
                                        push_event(
                                            &events_c,
                                            EngineEvent::Diagnostic {
                                                tag: "HANDSHAKE".to_string(),
                                                message: diag,
                                            },
                                        );
                                    }
                                }
                                return;
                            }
                        };

                    // Release unauthenticated handshake permit before waiting on user decision
                    // or handling an authenticated direct message / file transfer.
                    drop(permit);

                    let mut prepared = match incoming_kind {
                        IncomingSessionKind::Direct(direct) => {
                            handle_incoming_direct_session(
                                state_dir_c,
                                storage_key_c,
                                events_c,
                                direct,
                            )
                            .await;
                            return;
                        }
                        IncomingSessionKind::PairRequest(req) => {
                            let peer_fp_hex = hex::encode(req.peer_fingerprint);
                            if contacts_c
                                .get_by_fingerprint(&req.peer_fingerprint)
                                .ok()
                                .flatten()
                                .is_some()
                            {
                                let _ = req.send_ack("already_paired").await;
                                return;
                            }
                            if !is_pair_request_mode_open(&pair_mode_c) {
                                return;
                            }
                            let now = now_unix_secs();
                            let expires_at = now.saturating_add(PAIR_REQUEST_TTL_SECS);
                            let peer_name = req.peer_name.clone();
                            let note = req.note.clone();
                            let sas = req.sas.clone();
                            let record = PendingPairRequest {
                                peer_fingerprint: peer_fp_hex.clone(),
                                peer_name: peer_name.clone(),
                                echo1: req.echo1.clone(),
                                note: note.clone(),
                                sas: sas.clone(),
                                created_at: now,
                                expires_at,
                            };
                            match pending_pairs_c.upsert(record) {
                                Ok(true) => {
                                    let _ = req.send_ack("pending").await;
                                    push_event(
                                        &events_c,
                                        EngineEvent::PairRequestReceived {
                                            peer_fingerprint: peer_fp_hex,
                                            peer_name,
                                            note,
                                            sas,
                                            expires_at,
                                        },
                                    );
                                }
                                Ok(false) => {
                                    let _ = req.send_ack("queue_full").await;
                                }
                                Err(e) => {
                                    push_event(
                                        &events_c,
                                        EngineEvent::Diagnostic {
                                            tag: "PAIR".to_string(),
                                            message: format!("failed to persist pair request: {}", e),
                                        },
                                    );
                                }
                            }
                            return;
                        }
                        IncomingSessionKind::PairAccepted {
                            peer_fingerprint,
                            peer_name,
                        } => {
                            push_event(
                                &events_c,
                                EngineEvent::PairRequestAccepted {
                                    peer_fingerprint: hex::encode(peer_fingerprint),
                                    peer_name,
                                },
                            );
                            return;
                        }
                        IncomingSessionKind::Call(call) => call,
                    };

                    let caller_name = prepared.caller_name().to_string();
                    let fingerprint = prepared.peer_fingerprint_hex();
                    let is_call_waiting = active_session_c
                        .lock()
                        .map(|g| g.is_some())
                        .unwrap_or(false)
                        || dial_cancel_c
                            .lock()
                            .map(|g| g.is_some())
                            .unwrap_or(false);
                    let (decision_tx, mut decision_rx) = oneshot::channel::<IncomingDecision>();
                    let (early_media_tx, early_media_rx) = oneshot::channel::<Vec<u8>>();
                    let mut early_media_rx_opt = Some(early_media_rx);

                    {
                        if let Ok(mut slot) = pending_incoming_c.lock() {
                            *slot = Some(PendingIncomingSlot {
                                decision_tx,
                                early_media_tx: if is_call_waiting {
                                    None
                                } else {
                                    Some(early_media_tx)
                                },
                            });
                        }
                    }

                    if is_call_waiting {
                        push_event(
                            &events_c,
                            EngineEvent::CallWaiting {
                                caller_name,
                                fingerprint,
                            },
                        );
                    } else {
                        push_event(
                            &events_c,
                            EngineEvent::IncomingCall {
                                caller_name,
                                fingerprint,
                            },
                        );
                    }

                    enum RingOutcome {
                        Decision(Result<IncomingDecision, oneshot::error::RecvError>),
                        CallerClosed,
                    }

                    let outcome = loop {
                        tokio::select! {
                            dec = &mut decision_rx => break RingOutcome::Decision(dec),
                            _ = prepared.wait_closed() => break RingOutcome::CallerClosed,
                            pcm_res = async {
                                match early_media_rx_opt.as_mut() {
                                    Some(rx) => rx.await,
                                    None => std::future::pending().await,
                                }
                            }, if early_media_rx_opt.is_some() => {
                                early_media_rx_opt = None;
                                if let Ok(pcm) = pcm_res {
                                    let _ = prepared.start_early_media_pcm(pcm).await;
                                }
                            }
                        }
                    };

                    prepared.stop_early_media().await;

                    match outcome {
                        RingOutcome::CallerClosed => {
                            if let Ok(mut slot) = pending_incoming_c.lock() {
                                *slot = None;
                            }
                            if is_call_waiting {
                                push_event(
                                    &events_c,
                                    EngineEvent::CallWaitingEnded {
                                        reason: "caller cancelled".to_string(),
                                    },
                                );
                            } else {
                                push_event(
                                    &events_c,
                                    EngineEvent::Hangup {
                                        reason: "caller cancelled".to_string(),
                                    },
                                );
                            }
                        }
                        RingOutcome::Decision(Ok(IncomingDecision::Accept(ack_tx))) => {
                            match prepared.accept(call_config_c).await {
                                Ok(session) => {
                                    let session = Arc::new(session);
                                    install_active_session(
                                        &active_session_c,
                                        &event_pump_task_c,
                                        &events_c,
                                        Arc::clone(&session),
                                    )
                                    .await;
                                    let _ = ack_tx.send(Ok(()));
                                }
                                Err(e) => {
                                    let err_str = e.to_string();
                                    push_event(
                                        &events_c,
                                        EngineEvent::Error {
                                            message: err_str.clone(),
                                        },
                                    );
                                    let _ = ack_tx.send(Err(err_str));
                                }
                            }
                        }
                        RingOutcome::Decision(Ok(IncomingDecision::Reject(reason))) => {
                            let _ = prepared.reject(&reason).await;
                        }
                        RingOutcome::Decision(Err(_)) => {
                            let _ = prepared.reject("listener stopped").await;
                        }
                    }
                });
            }
        });

        if let Ok(mut guard) = self.listen_task.lock() {
            *guard = Some(handle);
        }
        Ok(())
    }

    /// Stops the background incoming-call listener task and clears any pending incoming call.
    pub fn stop_listen(&self) {
        if let Ok(mut guard) = self.listen_task.lock() {
            if let Some(handle) = guard.take() {
                handle.abort();
            }
        }
        if let Ok(mut slot) = self.pending_incoming.lock() {
            *slot = None;
        }
    }

    /// Dials a paired contact by `contact_name` (name, alias, or hex fingerprint) and blocks
    /// until the PQ-Hybrid handshake and `RING -> ACCEPT` exchange complete.
    pub fn dial_contact(&self, contact_name: &str) -> Result<(), String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        let contact = self.lookup_contact(contact_name)?;
        let cfg = self.call_config.clone();

        if let Ok(mut q) = self.early_media_frames.lock() {
            q.clear();
        }

        let (cancel_tx, cancel_rx) = oneshot::channel::<()>();
        if let Ok(mut guard) = self.dial_cancel.lock() {
            if let Some(prev) = guard.take() {
                let _ = prev.send(());
            }
            *guard = Some(cancel_tx);
        }

        let events_for_ring = Arc::clone(&self.events);
        let peer_name_for_ring = contact
            .alias
            .clone()
            .filter(|a| !a.trim().is_empty())
            .unwrap_or_else(|| contact.name.clone());
        let early_frames = Arc::clone(&self.early_media_frames);

        let dial_result = self.rt.block_on(async {
            tokio::select! {
                res = CallSession::dial_with_early_media(
                    &ep,
                    &id,
                    &contact,
                    cfg,
                    move |remote_early_media| {
                        push_event(
                            &events_for_ring,
                            EngineEvent::DialRinging {
                                peer_name: peer_name_for_ring.clone(),
                                remote_early_media,
                            },
                        );
                    },
                    Some(early_frames),
                ) => res.map_err(|e| e.to_string()),
                _ = cancel_rx => Err("call cancelled by caller".to_string()),
            }
        });

        if let Ok(mut q) = self.early_media_frames.lock() {
            q.clear();
        }

        if let Ok(mut guard) = self.dial_cancel.lock() {
            *guard = None;
        }

        let session = Arc::new(dial_result?);

        self.rt.block_on(install_active_session(
            &self.active_session,
            &self.event_pump_task,
            &self.events,
            session,
        ));
        Ok(())
    }

    /// Reads a local `16 kHz` mono PCM16 LE caller-tune file (up to `300s` / `9,600,000` bytes)
    /// and starts streaming it over E2EE early-media to the currently ringing caller.
    ///
    /// Returns `Ok(false)` when no pending incoming call exists or early media was already started.
    pub fn start_incoming_caller_tune_file(&self, path: &str) -> Result<bool, String> {
        let trimmed = path.trim();
        if trimmed.is_empty() {
            return Err("caller tune path must not be empty".to_string());
        }
        let target = Path::new(trimmed);
        let meta = fs::symlink_metadata(target)
            .map_err(|_| "caller tune file not accessible".to_string())?;
        if meta.file_type().is_symlink() || !meta.is_file() {
            return Err("caller tune path must be a regular file".to_string());
        }
        let file =
            fs::File::open(target).map_err(|_| "failed to open caller tune file".to_string())?;
        let mut buf = Vec::new();
        file.take(MAX_EARLY_MEDIA_PCM_BYTES as u64)
            .read_to_end(&mut buf)
            .map_err(|_| "failed to read caller tune file".to_string())?;
        let aligned_len = (buf.len() / 640) * 640;
        if aligned_len < 640 {
            return Err("caller tune PCM file is shorter than one 20ms frame".to_string());
        }
        buf.truncate(aligned_len);

        let tx_opt = {
            let mut guard = self
                .pending_incoming
                .lock()
                .map_err(|_| "pending_incoming lock poisoned".to_string())?;
            guard.as_mut().and_then(|slot| slot.early_media_tx.take())
        };
        let Some(tx) = tx_opt else {
            return Ok(false);
        };
        Ok(tx.send(buf).is_ok())
    }

    /// Pops the next decoded 20 ms (`640`-byte) PCM16 LE early-media caller-tune frame, if any.
    pub fn pop_early_media_frame(&self) -> Option<Vec<u8>> {
        let mut q = self.early_media_frames.lock().ok()?;
        q.pop_front()
    }

    /// Accepts the currently ringing incoming call and waits for `Connected` activation.
    /// If another call session is currently active (call waiting), cleanly hangs up the previous
    /// session and aborts its event pump before accepting the new incoming call.
    pub fn accept_incoming(&self) -> Result<(), String> {
        let slot = {
            let mut guard = self
                .pending_incoming
                .lock()
                .map_err(|_| "pending_incoming lock poisoned")?;
            guard
                .take()
                .ok_or_else(|| "no pending incoming call".to_string())?
        };

        if let Ok(mut cancel_guard) = self.dial_cancel.lock() {
            if let Some(cancel_tx) = cancel_guard.take() {
                let _ = cancel_tx.send(());
            }
        }

        if let Ok(mut pump) = self.event_pump_task.lock() {
            if let Some(handle) = pump.take() {
                handle.abort();
            }
        }

        let old_session = self
            .active_session
            .lock()
            .map_err(|_| "active_session lock poisoned")?
            .take();

        if let Some(prev_session) = old_session {
            self.rt.block_on(async move {
                let _ = prev_session.hangup().await;
                drop(prev_session);
            });
        }

        let (ack_tx, ack_rx) = oneshot::channel();
        slot.decision_tx
            .send(IncomingDecision::Accept(ack_tx))
            .map_err(|_| "listener task closed before accepting call".to_string())?;

        self.rt
            .block_on(ack_rx)
            .map_err(|_| "listener task dropped accept confirmation".to_string())?
    }

    /// Rejects the currently ringing incoming call with `reason`.
    pub fn reject_incoming(&self, reason: &str) -> Result<(), String> {
        let slot = {
            let mut guard = self
                .pending_incoming
                .lock()
                .map_err(|_| "pending_incoming lock poisoned")?;
            guard
                .take()
                .ok_or_else(|| "no pending incoming call".to_string())?
        };

        slot.decision_tx
            .send(IncomingDecision::Reject(reason.to_string()))
            .map_err(|_| "listener task closed before rejecting call".to_string())
    }

    /// Sends an encrypted UTF-8 text message in the active call session.
    pub fn send_chat(&self, text: &str) -> Result<(), String> {
        let session = self.require_active_session()?;
        self.rt
            .block_on(session.send_chat(text))
            .map_err(|e| e.to_string())
    }

    /// Sends a direct PQ-Hybrid encrypted UTF-8 text message to `contact_name` without initiating
    /// a ringing voice call. If the peer is offline or unreachable, the message is persisted locally
    /// with `status = "pending"` in `<state_dir>/chats/<peer_fingerprint>.jsonl` for later
    /// delivery via [`TalkEngine::flush_outbox`], and returns the serialized `ChatRecord` JSON.
    pub fn send_direct_text(&self, contact_name: &str, text: &str) -> Result<String, String> {
        self.send_direct_text_with_reply(contact_name, text, None, None)
    }

    /// Sends a direct PQ-Hybrid encrypted UTF-8 text message with optional reply/quote metadata.
    pub fn send_direct_text_with_reply(
        &self,
        contact_name: &str,
        text: &str,
        reply_to_id: Option<&str>,
        reply_to_preview: Option<&str>,
    ) -> Result<String, String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        let contact = self.lookup_contact(contact_name)?;

        let (norm_reply_id, norm_reply_preview) =
            normalize_reply_metadata(reply_to_id, reply_to_preview);

        let msg_id = generate_msg_id();
        let ts = now_unix_secs();
        let payload = DirectTextPayload {
            id: msg_id.clone(),
            text: text.to_string(),
            ts,
            reply_to_id: norm_reply_id.clone(),
            reply_to_preview: norm_reply_preview.clone(),
        };

        let delivery_ok = self.rt.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(8), async {
                let mut stream =
                    match CallSession::connect_direct_stream(&ep, &id, &contact).await {
                        Ok(s) => s,
                        Err(_) => return false,
                    };
                let json_bytes = match serde_json::to_vec(&payload) {
                    Ok(b) => b,
                    Err(_) => return false,
                };
                if stream
                    .send_encrypted(FrameType::DirectText, &json_bytes)
                    .await
                    .is_err()
                {
                    return false;
                }
                match stream.finish_and_recv_ack().await {
                    Ok(ack) => ack.ok && ack.id == msg_id,
                    Err(_) => false,
                }
            })
            .await
            .unwrap_or(false)
        });

        let status = if delivery_ok { "sent" } else { "pending" };
        let record = ChatRecord {
            id: msg_id,
            peer_fingerprint: contact.peer_fingerprint.clone(),
            direction: "out".to_string(),
            kind: "text".to_string(),
            text: Some(text.to_string()),
            file_name: None,
            file_path: None,
            file_size: None,
            sha256: None,
            ts,
            status: status.to_string(),
            reply_to_id: norm_reply_id,
            reply_to_preview: norm_reply_preview,
        };

        let storage_key = self.current_storage_key();
        chat_store::append_record_with_key(&self.state_dir, &record, storage_key.as_deref())
            .map_err(|e| e.to_string())?;
        serde_json::to_string(&record).map_err(|e| e.to_string())
    }

    /// Streams `file_path` to `contact_name` over a silent PQ-Hybrid session in `<= 64 KiB` chunks
    /// (constant RAM), verifies `SHA-256` end-to-end via `DirectAck`, persists the record in
    /// `chat_store`, and returns the serialized `ChatRecord` JSON.
    pub fn send_direct_file(&self, contact_name: &str, file_path: &str) -> Result<String, String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        let contact = self.lookup_contact(contact_name)?;

        let src_path = Path::new(file_path);
        let meta = fs::metadata(src_path)
            .map_err(|e| format!("cannot access file '{}': {}", file_path, e))?;
        if !meta.is_file() {
            return Err(format!("'{}' is not a regular file", file_path));
        }
        let file_size = meta.len();

        // Pass 1: compute streaming SHA-256 without loading entire file into RAM
        let sha256_hex = compute_file_sha256_streaming(src_path)?;

        let raw_name = src_path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("file.bin");
        let safe_name = sanitize_filename(raw_name);
        let mime = guess_mime_from_name(&safe_name).to_string();
        let msg_id = generate_msg_id();
        let ts = now_unix_secs();

        let start_payload = FileStartPayload {
            id: msg_id.clone(),
            name: safe_name.clone(),
            size: file_size,
            sha256: sha256_hex.clone(),
            mime,
            ts,
        };
        let end_payload = FileEndPayload {
            id: msg_id.clone(),
            sha256: sha256_hex.clone(),
        };

        let send_res: Result<(), String> = self.rt.block_on(async {
            let mut stream = tokio::time::timeout(
                crate::call::DEFAULT_DIRECT_CONNECT_TIMEOUT,
                CallSession::connect_direct_stream(&ep, &id, &contact),
            )
            .await
            .map_err(|_| "peer unreachable (file connect timeout after 10s)".to_string())?
            .map_err(|e| e.to_string())?;

            let start_json = serde_json::to_vec(&start_payload).map_err(|e| e.to_string())?;
            stream
                .send_encrypted(FrameType::FileStart, &start_json)
                .await
                .map_err(|e| e.to_string())?;

            let mut file = fs::File::open(src_path).map_err(|e| e.to_string())?;
            let mut buf = vec![0u8; FILE_CHUNK_SIZE];
            loop {
                let n = file.read(&mut buf).map_err(|e| e.to_string())?;
                if n == 0 {
                    break;
                }
                stream
                    .send_encrypted(FrameType::FileChunk, &buf[..n])
                    .await
                    .map_err(|e| e.to_string())?;
            }

            let end_json = serde_json::to_vec(&end_payload).map_err(|e| e.to_string())?;
            stream
                .send_encrypted(FrameType::FileEnd, &end_json)
                .await
                .map_err(|e| e.to_string())?;

            let ack = stream
                .finish_and_recv_ack()
                .await
                .map_err(|e| e.to_string())?;
            if !ack.ok {
                return Err(ack
                    .error
                    .unwrap_or_else(|| "peer rejected file transfer".to_string()));
            }
            Ok(())
        });

        let status = if send_res.is_ok() { "sent" } else { "failed" };
        let canonical_src = fs::canonicalize(src_path)
            .unwrap_or_else(|_| src_path.to_path_buf())
            .to_string_lossy()
            .into_owned();

        let record = ChatRecord {
            id: msg_id,
            peer_fingerprint: contact.peer_fingerprint.clone(),
            direction: "out".to_string(),
            kind: "file".to_string(),
            text: None,
            file_name: Some(safe_name),
            file_path: Some(canonical_src),
            file_size: Some(file_size),
            sha256: Some(sha256_hex),
            ts,
            status: status.to_string(),
            reply_to_id: None,
            reply_to_preview: None,
        };
        let storage_key = self.current_storage_key();
        chat_store::append_record_with_key(&self.state_dir, &record, storage_key.as_deref())
            .map_err(|e| e.to_string())?;

        send_res?;
        serde_json::to_string(&record).map_err(|e| e.to_string())
    }

    /// Loads up to `limit` stored chat records for `peer_fingerprint` as a JSON array.
    pub fn get_chat_history_json(
        &self,
        peer_fingerprint: &str,
        limit: usize,
    ) -> Result<String, String> {
        let storage_key = self.current_storage_key();
        let records = chat_store::load_history_with_key(
            &self.state_dir,
            peer_fingerprint,
            limit,
            storage_key.as_deref(),
        )
        .map_err(|e| e.to_string())?;
        serde_json::to_string(&records).map_err(|e| e.to_string())
    }

    /// Clears all stored chat records for `peer_fingerprint` and safely deletes any associated
    /// files inside `<state_dir>/received_files/`. Returns the count of removed records.
    pub fn clear_chat_history(&self, peer_fingerprint: &str) -> Result<usize, String> {
        let storage_key = self.current_storage_key();
        chat_store::clear_peer_history_with_key(
            &self.state_dir,
            peer_fingerprint,
            storage_key.as_deref(),
        )
        .map_err(|e| e.to_string())
    }

    /// Deletes a single stored chat record matching `msg_id` for `peer_fingerprint` and safely
    /// deletes any associated received file inside `<state_dir>/received_files/`.
    pub fn delete_chat_message(&self, peer_fingerprint: &str, msg_id: &str) -> Result<bool, String> {
        let storage_key = self.current_storage_key();
        chat_store::delete_message_with_key(
            &self.state_dir,
            peer_fingerprint,
            msg_id,
            storage_key.as_deref(),
        )
        .map_err(|e| e.to_string())
    }

    /// Prunes chat records for `peer_fingerprint` older than `max_age_secs` and safely deletes
    /// expired received files inside `<state_dir>/received_files/`. Returns the pruned count.
    pub fn prune_chat_history(
        &self,
        peer_fingerprint: &str,
        max_age_secs: u64,
    ) -> Result<usize, String> {
        let storage_key = self.current_storage_key();
        chat_store::prune_expired_messages_with_key(
            &self.state_dir,
            peer_fingerprint,
            max_age_secs,
            now_unix_secs(),
            storage_key.as_deref(),
        )
        .map_err(|e| e.to_string())
    }

    /// Flushes all pending outbound text messages for `contact_name`, updating each confirmed
    /// record's status from `"pending"` to `"sent"` in `chat_store`. Returns the count sent.
    pub fn flush_outbox(&self, contact_name: &str) -> Result<usize, String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        let contact = self.lookup_contact(contact_name)?;
        let storage_key = self.current_storage_key();

        let pending = chat_store::list_pending_outbox_with_key(
            &self.state_dir,
            &contact.peer_fingerprint,
            storage_key.as_deref(),
        )
        .map_err(|e| e.to_string())?;
        if pending.is_empty() {
            return Ok(0);
        }

        let mut sent_count = 0usize;
        for rec in pending {
            if rec.kind != "text" {
                continue;
            }
            let Some(ref text_body) = rec.text else {
                continue;
            };
            let payload = DirectTextPayload {
                id: rec.id.clone(),
                text: text_body.clone(),
                ts: rec.ts,
                reply_to_id: rec.reply_to_id.clone(),
                reply_to_preview: clamp_reply_preview(rec.reply_to_preview.as_deref()),
            };

            let delivered = self.rt.block_on(async {
                tokio::time::timeout(std::time::Duration::from_secs(8), async {
                    let mut stream =
                        match CallSession::connect_direct_stream(&ep, &id, &contact).await {
                            Ok(s) => s,
                            Err(_) => return false,
                        };
                    let json_bytes = match serde_json::to_vec(&payload) {
                        Ok(b) => b,
                        Err(_) => return false,
                    };
                    if stream
                        .send_encrypted(FrameType::DirectText, &json_bytes)
                        .await
                        .is_err()
                    {
                        return false;
                    }
                    match stream.finish_and_recv_ack().await {
                        Ok(ack) => ack.ok && ack.id == rec.id,
                        Err(_) => false,
                    }
                })
                .await
                .unwrap_or(false)
            });

            if delivered {
                chat_store::update_status_with_key(
                    &self.state_dir,
                    &contact.peer_fingerprint,
                    &rec.id,
                    "sent",
                    storage_key.as_deref(),
                )
                .map_err(|e| e.to_string())?;
                sent_count += 1;
            } else {
                break;
            }
        }

        Ok(sent_count)
    }

    /// Encodes and transmits one 20 ms PCM16 LE voice frame (`640` bytes) over the active call session.
    pub fn send_voice_frame(&self, frame: &[u8]) -> Result<(), String> {
        let session = self.require_active_session()?;
        self.rt
            .block_on(session.send_voice_pcm_le(frame))
            .map_err(|e| e.to_string())
    }

    /// Pops and decodes the next sequence-ordered voice frame (with PLC on loss) as PCM16 LE bytes.
    pub fn pop_voice_frame(&self) -> Option<Vec<u8>> {
        let session = self.require_active_session().ok()?;
        self.rt.block_on(session.pop_voice_pcm_le())
    }

    /// Triggers an on-demand mid-call PQ-Hybrid key rotation (`epoch -> epoch + 1`).
    pub fn trigger_rekey(&self) -> Result<u32, String> {
        let session = self.require_active_session()?;
        self.rt
            .block_on(session.trigger_rekey())
            .map_err(|e| e.to_string())
    }

    /// Sets local mute state and notifies the remote peer over encrypted `CALL_CTRL`.
    pub fn set_muted(&self, muted: bool) -> Result<(), String> {
        let session = self.require_active_session()?;
        self.rt
            .block_on(session.set_muted(muted))
            .map_err(|e| e.to_string())
    }

    /// Sends encrypted `CallControl::Hangup` and closes the active call session,
    /// or cancels an in-progress outgoing dial immediately.
    pub fn hangup(&self) -> Result<(), String> {
        if let Ok(mut q) = self.early_media_frames.lock() {
            q.clear();
        }
        if let Ok(mut cancel_guard) = self.dial_cancel.lock() {
            if let Some(cancel_tx) = cancel_guard.take() {
                let _ = cancel_tx.send(());
            }
        }
        let session = {
            let mut guard = self
                .active_session
                .lock()
                .map_err(|_| "active_session lock poisoned")?;
            guard.take()
        };
        if let Some(session) = session {
            let res = self
                .rt
                .block_on(session.hangup())
                .map_err(|e| e.to_string());
            if let Ok(mut pump) = self.event_pump_task.lock() {
                if let Some(handle) = pump.take() {
                    handle.abort();
                }
            }
            return res;
        }
        Ok(())
    }

    /// Drains all queued `EngineEvent`s and returns them serialized as a JSON array.
    pub fn poll_events_json(&self) -> String {
        let drained: Vec<EngineEvent> = match self.events.lock() {
            Ok(mut q) => q.drain(..).collect(),
            Err(_) => Vec::new(),
        };
        serde_json::to_string(&drained).unwrap_or_else(|_| "[]".to_string())
    }

    fn require_identity(&self) -> Result<StoredIdentity, String> {
        let guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
        guard
            .clone()
            .ok_or_else(|| "identity not initialized or unlocked".to_string())
    }

    fn require_active_session(&self) -> Result<Arc<CallSession>, String> {
        let guard = self
            .active_session
            .lock()
            .map_err(|_| "active_session lock poisoned")?;
        guard
            .clone()
            .ok_or_else(|| "no active call session".to_string())
    }

    fn lookup_contact(&self, query: &str) -> Result<ContactRecord, String> {
        if let Some(c) = self.contacts.get_by_name(query).map_err(|e| e.to_string())? {
            return Ok(c);
        }
        let q = query.trim();
        if let Some(c) = self
            .contacts
            .list()
            .map_err(|e| e.to_string())?
            .into_iter()
            .find(|r| r.peer_fingerprint.eq_ignore_ascii_case(q))
        {
            return Ok(c);
        }
        Err(format!("contact '{}' not found", query))
    }

    /// Notifies the active `iroh` endpoint that the host network may have changed.
    pub fn notify_network_change(&self) -> Result<(), String> {
        let ep = self.endpoint.lock().ok().and_then(|g| g.clone());
        if let Some(ep) = ep {
            self.rt.block_on(ep.network_change());
        }
        Ok(())
    }

    /// Returns the persisted custom `iroh-relay` URL if configured, or `None` for default `n0`.
    pub fn get_custom_relay_url(&self) -> Option<String> {
        self.custom_relay_url
            .lock()
            .ok()
            .and_then(|g| g.clone())
    }

    /// Validates, persists, and applies a custom `iroh-relay` URL (`Some("")` or `None` resets to
    /// default `n0`). Rejects invalid URLs before modifying disk state and refuses changes during
    /// an active call or pending ring/dial.
    pub fn set_custom_relay_url(&self, url: Option<&str>) -> Result<Option<String>, String> {
        let has_active_call = self
            .active_session
            .lock()
            .map(|g| g.is_some())
            .unwrap_or(false)
            || self
                .pending_incoming
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false)
            || self
                .dial_cancel
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false);
        if has_active_call {
            return Err("cannot change relay server during an active call".to_string());
        }

        let normalized: Option<String> = match url {
            None => None,
            Some(raw) => {
                let trimmed = raw.trim();
                if trimmed.is_empty() {
                    None
                } else {
                    let parsed = crate::transport::normalize_custom_relay_url(trimmed)
                        .map_err(|e| e.to_string())?;
                    Some(parsed.to_string())
                }
            }
        };

        save_relay_config(&self.state_dir, normalized.as_deref())?;

        if let Ok(mut guard) = self.custom_relay_url.lock() {
            *guard = normalized.clone();
        }

        let was_listening = self
            .listen_task
            .lock()
            .map(|g| g.is_some())
            .unwrap_or(false);
        if was_listening {
            self.stop_listen();
            self.reset_endpoint();
            self.start_listen()?;
        } else {
            self.reset_endpoint();
            if let Ok(guard) = self.identity.lock() {
                if let Some(ref id) = *guard {
                    let _ = self.ensure_endpoint(id);
                }
            }
        }

        Ok(normalized)
    }

    /// Returns JSON `{ "endpointBound", "relayConnected", "relayUrl", "customRelayUrl", "lastError", "boundAddrs" }`.
    pub fn network_status_json(&self) -> String {
        let custom_relay = self.get_custom_relay_url();
        let ep = self.endpoint.lock().ok().and_then(|g| g.clone());
        match ep {
            Some(ep) => {
                let snap = ep.relay_health();
                serde_json::json!({
                    "endpointBound": true,
                    "relayConnected": snap.connected,
                    "relayUrl": snap.relay_url,
                    "customRelayUrl": custom_relay,
                    "lastError": snap.last_error,
                    "boundAddrs": snap.bound_addrs,
                })
                .to_string()
            }
            None => serde_json::json!({
                "endpointBound": false,
                "relayConnected": false,
                "relayUrl": null,
                "customRelayUrl": custom_relay,
                "lastError": null,
                "boundAddrs": [],
            })
            .to_string(),
        }
    }

    fn reset_endpoint(&self) {
        self.stop_listen();
        let old_ep = self.endpoint.lock().ok().and_then(|mut g| g.take());
        if let Some(ep) = old_ep {
            self.rt.block_on(ep.close());
        }
    }

    fn ensure_endpoint(&self, id: &StoredIdentity) -> Result<TalkEndpoint, String> {
        if let Ok(guard) = self.endpoint.lock() {
            if let Some(ref ep) = *guard {
                return Ok(ep.clone());
            }
        }
        let custom_relay = self.get_custom_relay_url();
        let bound = self
            .rt
            .block_on(TalkEndpoint::bind_with_secret_key_and_relay(
                id.iroh_secret_key(),
                custom_relay.as_deref(),
            ))
            .map_err(|e| e.to_string())?;
        if let Ok(mut guard) = self.endpoint.lock() {
            if let Some(ref existing) = *guard {
                self.rt.block_on(bound.close());
                return Ok(existing.clone());
            }
            *guard = Some(bound.clone());
        }
        Ok(bound)
    }

    fn build_identity_summary_json(&self, id: &StoredIdentity) -> Result<String, String> {
        let direct_addr = match self.ensure_endpoint(id) {
            Ok(ep) => {
                let ep_addr = self.rt.block_on(ep.addr());
                extract_direct_addr(&ep_addr)
            }
            Err(_) => None,
        };
        let bundle = id.pairing_bundle(direct_addr);
        let echo1 = bundle.encode().map_err(|e| e.to_string())?;
        let summary = IdentitySummaryJson {
            display_name: id.display_name.clone(),
            fingerprint: hex::encode(id.fingerprint()),
            endpoint_id: hex::encode(id.endpoint_id()),
            echo1,
        };
        serde_json::to_string(&summary).map_err(|e| e.to_string())
    }
}

impl Drop for TalkEngine {
    fn drop(&mut self) {
        self.stop_listen();
        if let Ok(mut pump) = self.event_pump_task.lock() {
            if let Some(handle) = pump.take() {
                handle.abort();
            }
        }
        if let Ok(mut sess) = self.active_session.lock() {
            *sess = None;
        }
        if let Ok(mut ep_guard) = self.endpoint.lock() {
            if let Some(ep) = ep_guard.take() {
                self.rt.block_on(ep.close());
            }
        }
    }
}

fn load_relay_config(state_dir: &Path) -> Option<String> {
    let path = state_dir.join("relay_config.json");
    let content = fs::read_to_string(&path).ok()?;
    let parsed = serde_json::from_str::<RelayConfigFile>(&content).ok()?;
    let raw = parsed.custom_relay_url?;
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    crate::transport::normalize_custom_relay_url(trimmed)
        .ok()
        .map(|u| u.to_string())
}

fn save_relay_config(state_dir: &Path, normalized_url: Option<&str>) -> Result<(), String> {
    ensure_state_dir(state_dir).map_err(|e| e.to_string())?;
    let path = state_dir.join("relay_config.json");
    let cfg = RelayConfigFile {
        custom_relay_url: normalized_url.map(|s| s.to_string()),
    };
    let json = serde_json::to_string_pretty(&cfg).map_err(|e| e.to_string())?;
    let tmp_path = state_dir.join(format!("relay_config.{}.tmp", generate_msg_id()));
    fs::write(&tmp_path, json).map_err(|e| format!("failed to write relay_config.json: {}", e))?;
    if let Err(e) = fs::rename(&tmp_path, &path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(format!("failed to commit relay_config.json: {}", e));
    }
    Ok(())
}

fn push_event(events: &Arc<Mutex<VecDeque<EngineEvent>>>, ev: EngineEvent) {
    if let Ok(mut q) = events.lock() {
        if matches!(ev, EngineEvent::Diagnostic { .. }) && q.len() >= MAX_DIAGNOSTIC_QUEUE_DEPTH {
            return;
        }
        if q.len() >= MAX_ENGINE_EVENTS {
            if let Some(idx) = q
                .iter()
                .position(|e| matches!(e, EngineEvent::Diagnostic { .. }))
            {
                q.remove(idx);
            } else if let Some(idx) = q.iter().position(|e| matches!(e, EngineEvent::Error { .. })) {
                q.remove(idx);
            } else {
                q.pop_front();
            }
        }
        q.push_back(ev);
    }
}

async fn install_active_session(
    active_session: &Arc<Mutex<Option<Arc<CallSession>>>>,
    event_pump_task: &Arc<Mutex<Option<JoinHandle<()>>>>,
    events: &Arc<Mutex<VecDeque<EngineEvent>>>,
    session: Arc<CallSession>,
) {
    if let Ok(mut pump) = event_pump_task.lock() {
        if let Some(old_handle) = pump.take() {
            old_handle.abort();
        }
    }

    let route_info = session.route_status();
    let epoch = session.epoch().await;
    push_event(
        events,
        EngineEvent::Connected {
            peer_name: session.peer_name().to_string(),
            route: route_info.kind.to_string(),
            rtt_ms: route_info.rtt_ms,
            mode: session.transport_mode().to_string(),
            epoch,
            codec: session.codec_name().to_string(),
        },
    );

    if let Ok(mut sess_guard) = active_session.lock() {
        *sess_guard = Some(Arc::clone(&session));
    }

    let events_clone = Arc::clone(events);
    let active_clone = Arc::clone(active_session);
    let pump_handle = tokio::spawn(async move {
        let mut hangup_pushed = false;
        while let Some(ev) = session.recv_event().await {
            match ev {
                CallEvent::ChatReceived { text, ts, .. } => {
                    push_event(&events_clone, EngineEvent::Chat { text, ts });
                }
                CallEvent::Rekeyed { new_epoch } => {
                    push_event(&events_clone, EngineEvent::Rekeyed { epoch: new_epoch });
                }
                CallEvent::PeerMuted { muted } => {
                    push_event(&events_clone, EngineEvent::Muted { muted });
                }
                CallEvent::Hangup { reason } => {
                    if let Ok(mut g) = active_clone.lock() {
                        if g.as_ref().map(|s| Arc::ptr_eq(s, &session)).unwrap_or(false) {
                            *g = None;
                        }
                    }
                    hangup_pushed = true;
                    push_event(&events_clone, EngineEvent::Hangup { reason });
                    break;
                }
                CallEvent::Error(message) => {
                    push_event(&events_clone, EngineEvent::Error { message });
                }
                CallEvent::VoiceFrameReceived { .. } => {
                    // Pulled synchronously via TalkEngine::pop_voice_frame()
                }
            }
        }
        if !hangup_pushed {
            if let Ok(mut g) = active_clone.lock() {
                if g.as_ref().map(|s| Arc::ptr_eq(s, &session)).unwrap_or(false) {
                    *g = None;
                }
            }
            push_event(
                &events_clone,
                EngineEvent::Hangup {
                    reason: "call ended".to_string(),
                },
            );
        }
    });

    if let Ok(mut pump) = event_pump_task.lock() {
        *pump = Some(pump_handle);
    }
}

fn extract_direct_addr(ep_addr: &iroh::EndpointAddr) -> Option<String> {
    let addrs: Vec<SocketAddr> = ep_addr.ip_addrs().copied().collect();
    addrs
        .iter()
        .find(|a| a.is_ipv4() && !a.ip().is_loopback() && !a.ip().is_unspecified())
        .or_else(|| addrs.iter().find(|a| a.is_ipv4() && !a.ip().is_unspecified()))
        .or_else(|| addrs.first())
        .map(|s| s.to_string())
}

fn generate_msg_id() -> String {
    let mut rand_id = [0u8; 12];
    let _ = getrandom::fill(&mut rand_id);
    hex::encode(rand_id)
}

fn now_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

const MAX_REPLY_PREVIEW_CHARS: usize = 120;

fn clamp_reply_preview(raw: Option<&str>) -> Option<String> {
    let text = raw?.trim();
    if text.is_empty() {
        return None;
    }
    let single_line: String = text
        .chars()
        .map(|c| if c == '\r' || c == '\n' || c == '\t' { ' ' } else { c })
        .collect();
    let trimmed = single_line.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut chars = trimmed.chars();
    let clamped: String = chars.by_ref().take(MAX_REPLY_PREVIEW_CHARS).collect();
    Some(clamped)
}

fn normalize_reply_metadata(
    reply_to_id: Option<&str>,
    reply_to_preview: Option<&str>,
) -> (Option<String>, Option<String>) {
    let clean_id = reply_to_id
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned);
    let clean_preview = clamp_reply_preview(reply_to_preview);
    (clean_id, clean_preview)
}

fn compute_file_sha256_streaming(path: &Path) -> Result<String, String> {
    let mut file = fs::File::open(path).map_err(|e| e.to_string())?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; FILE_CHUNK_SIZE];
    loop {
        let n = file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

fn guess_mime_from_name(name: &str) -> &'static str {
    let lower = name.to_ascii_lowercase();
    if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".webp") {
        "image/webp"
    } else if lower.ends_with(".pdf") {
        "application/pdf"
    } else if lower.ends_with(".txt") || lower.ends_with(".md") || lower.ends_with(".json") {
        "text/plain"
    } else if lower.ends_with(".mp4") {
        "video/mp4"
    } else if lower.ends_with(".mp3") || lower.ends_with(".ogg") || lower.ends_with(".opus") {
        "audio/ogg"
    } else {
        "application/octet-stream"
    }
}

fn allocate_unique_target_path(dir: &Path, safe_name: &str) -> PathBuf {
    let candidate = dir.join(safe_name);
    if !candidate.exists() {
        return candidate;
    }
    let path_ref = Path::new(safe_name);
    let stem = path_ref
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("file");
    let ext = path_ref.extension().and_then(|s| s.to_str());

    for idx in 1u32..10_000 {
        let next_name = match ext {
            Some(e) if !e.is_empty() => format!("{}_{}.{}", stem, idx, e),
            _ => format!("{}_{}", stem, idx),
        };
        let next_path = dir.join(next_name);
        if !next_path.exists() {
            return next_path;
        }
    }
    dir.join(format!("{}_{}", generate_msg_id(), safe_name))
}

async fn handle_incoming_direct_session(
    state_dir: PathBuf,
    storage_key: Arc<RwLock<Option<Zeroizing<[u8; 32]>>>>,
    events: Arc<Mutex<VecDeque<EngineEvent>>>,
    mut direct: PreparedDirectSession,
) {
    let peer_fp = direct.peer_fingerprint_hex();
    let peer_name = direct.peer_name().to_string();

    match direct.first_frame_type() {
        FrameType::DirectText => {
            let payload = match serde_json::from_slice::<DirectTextPayload>(direct.first_plaintext()) {
                Ok(p) => p,
                Err(e) => {
                    let ack = DirectAckPayload {
                        id: String::new(),
                        ok: false,
                        error: Some(format!("invalid DirectText payload: {}", e)),
                    };
                    let _ = direct.send_ack_and_finish(&ack).await;
                    push_event(
                        &events,
                        EngineEvent::Error {
                            message: format!("invalid DirectText payload: {}", e),
                        },
                    );
                    return;
                }
            };

            let (norm_reply_id, norm_reply_preview) = normalize_reply_metadata(
                payload.reply_to_id.as_deref(),
                payload.reply_to_preview.as_deref(),
            );

            let record = ChatRecord {
                id: payload.id.clone(),
                peer_fingerprint: peer_fp.clone(),
                direction: "in".to_string(),
                kind: "text".to_string(),
                text: Some(payload.text.clone()),
                file_name: None,
                file_path: None,
                file_size: None,
                sha256: None,
                ts: payload.ts,
                status: "received".to_string(),
                reply_to_id: norm_reply_id.clone(),
                reply_to_preview: norm_reply_preview.clone(),
            };

            let active_key = storage_key.read().ok().and_then(|g| g.clone());
            if let Err(e) =
                chat_store::append_record_with_key(&state_dir, &record, active_key.as_deref())
            {
                let ack = DirectAckPayload {
                    id: payload.id,
                    ok: false,
                    error: Some(format!("chat_store write error: {}", e)),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                push_event(
                    &events,
                    EngineEvent::Error {
                        message: format!("chat_store write error: {}", e),
                    },
                );
                return;
            }

            let ack = DirectAckPayload {
                id: payload.id.clone(),
                ok: true,
                error: None,
            };
            let _ = direct.send_ack_and_finish(&ack).await;

            push_event(
                &events,
                EngineEvent::DirectMessage {
                    id: payload.id,
                    peer_fingerprint: peer_fp,
                    peer_name,
                    text: payload.text,
                    ts: payload.ts,
                    reply_to_id: norm_reply_id,
                    reply_to_preview: norm_reply_preview,
                },
            );
        }
        FrameType::FileStart => {
            let start = match serde_json::from_slice::<FileStartPayload>(direct.first_plaintext()) {
                Ok(s) => s,
                Err(e) => {
                    let ack = DirectAckPayload {
                        id: String::new(),
                        ok: false,
                        error: Some(format!("invalid FileStart payload: {}", e)),
                    };
                    let _ = direct.send_ack_and_finish(&ack).await;
                    push_event(
                        &events,
                        EngineEvent::Error {
                            message: format!("invalid FileStart payload: {}", e),
                        },
                    );
                    return;
                }
            };

            let safe_name = sanitize_filename(&start.name);
            let safe_id: String = start
                .id
                .chars()
                .filter(|c| c.is_ascii_alphanumeric() || *c == '_' || *c == '-')
                .take(48)
                .collect();
            let id_prefix = if safe_id.is_empty() {
                generate_msg_id()
            } else {
                safe_id
            };

            let recv_dir = state_dir.join("received_files");
            if let Err(e) = ensure_state_dir(&recv_dir) {
                let ack = DirectAckPayload {
                    id: start.id,
                    ok: false,
                    error: Some(format!("cannot create received_files dir: {}", e)),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                return;
            }

            let part_path = recv_dir.join(format!("{}_{}.part", id_prefix, safe_name));
            let file_res = (|| -> Result<BufWriter<fs::File>, String> {
                let mut opts = OpenOptions::new();
                opts.write(true).create(true).truncate(true);
                #[cfg(unix)]
                {
                    use std::os::unix::fs::OpenOptionsExt;
                    opts.mode(0o600);
                }
                let f = opts.open(&part_path).map_err(|e| e.to_string())?;
                Ok(BufWriter::new(f))
            })();

            let mut writer = match file_res {
                Ok(w) => w,
                Err(e) => {
                    let ack = DirectAckPayload {
                        id: start.id,
                        ok: false,
                        error: Some(format!("failed to open .part file: {}", e)),
                    };
                    let _ = direct.send_ack_and_finish(&ack).await;
                    return;
                }
            };

            let mut hasher = Sha256::new();
            let mut received_bytes: u64 = 0;

            let end_payload: FileEndPayload = loop {
                match direct.read_next_frame().await {
                    Ok((FrameType::FileChunk, chunk)) => {
                        if chunk.len() > FILE_CHUNK_SIZE {
                            let _ = fs::remove_file(&part_path);
                            let ack = DirectAckPayload {
                                id: start.id,
                                ok: false,
                                error: Some("FileChunk exceeds 64 KiB limit".to_string()),
                            };
                            let _ = direct.send_ack_and_finish(&ack).await;
                            return;
                        }
                        if let Err(e) = writer.write_all(&chunk) {
                            let _ = fs::remove_file(&part_path);
                            let ack = DirectAckPayload {
                                id: start.id,
                                ok: false,
                                error: Some(format!("disk write failed: {}", e)),
                            };
                            let _ = direct.send_ack_and_finish(&ack).await;
                            return;
                        }
                        hasher.update(&chunk);
                        received_bytes = received_bytes.saturating_add(chunk.len() as u64);
                    }
                    Ok((FrameType::FileEnd, end_bytes)) => {
                        match serde_json::from_slice::<FileEndPayload>(&end_bytes) {
                            Ok(ep) => break ep,
                            Err(e) => {
                                let _ = fs::remove_file(&part_path);
                                let ack = DirectAckPayload {
                                    id: start.id,
                                    ok: false,
                                    error: Some(format!("invalid FileEnd payload: {}", e)),
                                };
                                let _ = direct.send_ack_and_finish(&ack).await;
                                return;
                            }
                        }
                    }
                    Ok((other, _)) => {
                        let _ = fs::remove_file(&part_path);
                        let ack = DirectAckPayload {
                            id: start.id,
                            ok: false,
                            error: Some(format!("unexpected frame {:?} during file transfer", other)),
                        };
                        let _ = direct.send_ack_and_finish(&ack).await;
                        return;
                    }
                    Err(e) => {
                        let _ = fs::remove_file(&part_path);
                        push_event(
                            &events,
                            EngineEvent::Error {
                                message: format!("file transfer stream interrupted: {}", e),
                            },
                        );
                        return;
                    }
                }
            };

            if let Err(e) = writer.flush().and_then(|_| writer.get_ref().sync_all()) {
                drop(writer);
                let _ = fs::remove_file(&part_path);
                let ack = DirectAckPayload {
                    id: start.id,
                    ok: false,
                    error: Some(format!("failed to flush file: {}", e)),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                return;
            }
            drop(writer);

            let actual_sha256 = hex::encode(hasher.finalize());
            let hash_matches = actual_sha256.eq_ignore_ascii_case(start.sha256.trim())
                && actual_sha256.eq_ignore_ascii_case(end_payload.sha256.trim())
                && received_bytes == start.size;

            if !hash_matches {
                let _ = fs::remove_file(&part_path);
                let ack = DirectAckPayload {
                    id: start.id,
                    ok: false,
                    error: Some(format!(
                        "SHA-256 or byte-length mismatch (expected {} / {}B, got {} / {}B)",
                        start.sha256, start.size, actual_sha256, received_bytes
                    )),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                push_event(
                    &events,
                    EngineEvent::Error {
                        message: "incoming file failed SHA-256 integrity verification".to_string(),
                    },
                );
                return;
            }

            let final_path = allocate_unique_target_path(&recv_dir, &safe_name);
            if let Err(e) = fs::rename(&part_path, &final_path) {
                let _ = fs::remove_file(&part_path);
                let ack = DirectAckPayload {
                    id: start.id,
                    ok: false,
                    error: Some(format!("failed to finalize received file: {}", e)),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                return;
            }

            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(&final_path, fs::Permissions::from_mode(0o600));
            }

            let canonical_final = fs::canonicalize(&final_path)
                .unwrap_or_else(|_| final_path.clone())
                .to_string_lossy()
                .into_owned();

            let record = ChatRecord {
                id: start.id.clone(),
                peer_fingerprint: peer_fp.clone(),
                direction: "in".to_string(),
                kind: "file".to_string(),
                text: None,
                file_name: Some(safe_name.clone()),
                file_path: Some(canonical_final.clone()),
                file_size: Some(received_bytes),
                sha256: Some(actual_sha256.clone()),
                ts: start.ts,
                status: "received".to_string(),
                reply_to_id: None,
                reply_to_preview: None,
            };

            let active_key = storage_key.read().ok().and_then(|g| g.clone());
            if let Err(e) =
                chat_store::append_record_with_key(&state_dir, &record, active_key.as_deref())
            {
                let ack = DirectAckPayload {
                    id: start.id,
                    ok: false,
                    error: Some(format!("chat_store write error: {}", e)),
                };
                let _ = direct.send_ack_and_finish(&ack).await;
                return;
            }

            let ack = DirectAckPayload {
                id: start.id.clone(),
                ok: true,
                error: None,
            };
            let _ = direct.send_ack_and_finish(&ack).await;

            push_event(
                &events,
                EngineEvent::DirectFileReceived {
                    id: start.id,
                    peer_fingerprint: peer_fp,
                    peer_name,
                    file_name: safe_name,
                    file_path: canonical_final,
                    file_size: received_bytes,
                    sha256: actual_sha256,
                    ts: start.ts,
                },
            );
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_accept_noise_rate_limiter_suppresses_and_counts() {
        let limiter = AcceptNoiseRateLimiter::with_interval(std::time::Duration::from_millis(60));
        let first = limiter.record("authentication failed");
        assert_eq!(first.as_deref(), Some("authentication failed"));

        assert_eq!(limiter.record("authentication failed"), None);
        assert_eq!(limiter.record("authentication failed"), None);
        assert_eq!(limiter.record("authentication failed"), None);

        std::thread::sleep(std::time::Duration::from_millis(80));
        let after = limiter.record("authentication failed");
        assert_eq!(
            after.as_deref(),
            Some("authentication failed (suppressed 3 similar errors)")
        );
    }

    #[test]
    fn test_bounded_event_queue_preserves_important_events() {
        let events: Arc<Mutex<VecDeque<EngineEvent>>> = Arc::new(Mutex::new(VecDeque::new()));
        push_event(
            &events,
            EngineEvent::IncomingCall {
                caller_name: "Alice".to_string(),
                fingerprint: "abcd".to_string(),
            },
        );
        for i in 0..(MAX_DIAGNOSTIC_QUEUE_DEPTH + 40) {
            push_event(
                &events,
                EngineEvent::Diagnostic {
                    tag: "ACCEPT".to_string(),
                    message: format!("noise {}", i),
                },
            );
        }
        let q = events.lock().unwrap();
        assert!(q.len() <= MAX_ENGINE_EVENTS);
        assert_eq!(q.len(), MAX_DIAGNOSTIC_QUEUE_DEPTH);
        assert!(matches!(q.front(), Some(EngineEvent::IncomingCall { .. })));
        drop(q);

        // Fill queue to MAX_ENGINE_EVENTS with Errors and verify Diagnostic/Error are evicted first
        for i in 0..(MAX_ENGINE_EVENTS - MAX_DIAGNOSTIC_QUEUE_DEPTH) {
            push_event(
                &events,
                EngineEvent::Error {
                    message: format!("err {}", i),
                },
            );
        }
        push_event(
            &events,
            EngineEvent::DirectMessage {
                id: "m1".to_string(),
                peer_fingerprint: "abcd".to_string(),
                peer_name: "Alice".to_string(),
                text: "hi".to_string(),
                ts: 1,
                reply_to_id: None,
                reply_to_preview: None,
            },
        );
        let q = events.lock().unwrap();
        assert_eq!(q.len(), MAX_ENGINE_EVENTS);
        assert!(q
            .iter()
            .any(|e| matches!(e, EngineEvent::IncomingCall { .. })));
        assert!(q
            .iter()
            .any(|e| matches!(e, EngineEvent::DirectMessage { .. })));
    }
}
