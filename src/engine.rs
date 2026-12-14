//! Platform-neutral synchronous/non-blocking `TalkEngine` facade for Android JNI and desktop FFI.

use crate::call::{CallConfig, CallEvent, CallSession, PreparedIncomingCall};
use crate::jitter::JitterPop;
use crate::pairing::PairingBundle;
use crate::storage::{ContactRecord, ContactStore, StoredIdentity};
use crate::transport::TalkEndpoint;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::oneshot;
use tokio::task::JoinHandle;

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
    Connected {
        peer_name: String,
        route: String,
        rtt_ms: Option<f64>,
        mode: String,
        epoch: u32,
    },
    #[serde(rename_all = "camelCase")]
    Chat {
        text: String,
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
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct IdentitySummaryJson {
    display_name: String,
    fingerprint: String,
    endpoint_id: String,
    talk1: String,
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
}

/// Thread-safe, synchronous facade wrapping `tokio::runtime::Runtime`, `StoredIdentity`,
/// `ContactStore`, `TalkEndpoint`, active `CallSession`, and a non-blocking `EngineEvent` queue.
pub struct TalkEngine {
    rt: Runtime,
    state_dir: PathBuf,
    contacts: ContactStore,
    identity: Mutex<Option<StoredIdentity>>,
    endpoint: Mutex<Option<TalkEndpoint>>,
    active_session: Arc<Mutex<Option<Arc<CallSession>>>>,
    pending_incoming: Arc<Mutex<Option<PendingIncomingSlot>>>,
    dial_cancel: Arc<Mutex<Option<oneshot::Sender<()>>>>,
    listen_task: Mutex<Option<JoinHandle<()>>>,
    event_pump_task: Arc<Mutex<Option<JoinHandle<()>>>>,
    events: Arc<Mutex<VecDeque<EngineEvent>>>,
    call_config: CallConfig,
}

impl TalkEngine {
    /// Creates a new `TalkEngine` rooted at `state_dir` with a dedicated multi-thread Tokio runtime.
    pub fn new(state_dir: PathBuf) -> Result<Self, String> {
        crate::storage::ensure_state_dir(&state_dir).map_err(|e| e.to_string())?;
        let rt = Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("p2ptalk-engine")
            .build()
            .map_err(|e| format!("failed to build tokio runtime: {}", e))?;

        let contacts = ContactStore::from_state_dir(&state_dir);
        Ok(Self {
            rt,
            state_dir,
            contacts,
            identity: Mutex::new(None),
            endpoint: Mutex::new(None),
            active_session: Arc::new(Mutex::new(None)),
            pending_incoming: Arc::new(Mutex::new(None)),
            dial_cancel: Arc::new(Mutex::new(None)),
            listen_task: Mutex::new(None),
            event_pump_task: Arc::new(Mutex::new(None)),
            events: Arc::new(Mutex::new(VecDeque::new())),
            call_config: CallConfig::default(),
        })
    }

    /// Generates a new PQ-Hybrid identity, encrypts `identity.enc` to `state_dir`, binds the local
    /// `TalkEndpoint`, and returns JSON `{ "displayName", "fingerprint", "endpointId", "talk1" }`.
    pub fn init_identity(
        &self,
        display_name: &str,
        passphrase: Option<&str>,
    ) -> Result<String, String> {
        let clean_name = display_name.trim();
        if clean_name.is_empty() {
            return Err("display_name must not be empty".to_string());
        }
        let id = StoredIdentity::generate(clean_name).map_err(|e| e.to_string())?;
        id.save_to_state_dir(&self.state_dir, passphrase)
            .map_err(|e| e.to_string())?;

        self.reset_endpoint();
        {
            let mut guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
            *guard = Some(id.clone());
        }
        self.build_identity_summary_json(&id)
    }

    /// Unlocks `<state_dir>/identity.enc` with `passphrase` (`None` for `--no-passphrase` mode),
    /// binds the local `TalkEndpoint`, and returns `{ "displayName", "fingerprint", "endpointId", "talk1" }`.
    pub fn unlock_identity(&self, passphrase: Option<&str>) -> Result<String, String> {
        let id = StoredIdentity::load_from_state_dir(&self.state_dir, passphrase)
            .map_err(|e| e.to_string())?;

        self.reset_endpoint();
        {
            let mut guard = self.identity.lock().map_err(|_| "identity lock poisoned")?;
            *guard = Some(id.clone());
        }
        self.build_identity_summary_json(&id)
    }

    /// Returns JSON `{ "displayName", "fingerprint", "endpointId", "talk1" }` for the currently
    /// unlocked identity.
    pub fn whoami_json(&self) -> Result<String, String> {
        let id = self.require_identity()?;
        self.build_identity_summary_json(&id)
    }

    /// Decodes a `TALK1.<payload>` pairing bundle, stores/updates the contact in `contacts.json`,
    /// and returns the saved contact as JSON.
    pub fn pair_add(
        &self,
        talk1_code: &str,
        alias_override: Option<&str>,
    ) -> Result<String, String> {
        let bundle = PairingBundle::decode(talk1_code).map_err(|e| e.to_string())?;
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

    /// Starts background listening for incoming `p2ptalk/1` calls on the local `TalkEndpoint`.
    pub fn start_listen(&self) -> Result<(), String> {
        let id = self.require_identity()?;
        let ep = self.ensure_endpoint(&id)?;
        self.stop_listen();

        let contacts = self.contacts.clone();
        let events = Arc::clone(&self.events);
        let pending_incoming = Arc::clone(&self.pending_incoming);
        let active_session = Arc::clone(&self.active_session);
        let event_pump_task = Arc::clone(&self.event_pump_task);
        let call_config = self.call_config.clone();

        let handle = self.rt.spawn(async move {
            loop {
                let prepared: PreparedIncomingCall =
                    match CallSession::prepare_incoming(&ep, &id, &contacts).await {
                        Ok(p) => p,
                        Err(e) => {
                            let msg = e.to_string();
                            if msg.contains("endpoint closed") {
                                break;
                            }
                            push_event(&events, EngineEvent::Error { message: msg });
                            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                            continue;
                        }
                    };

                let caller_name = prepared.caller_name().to_string();
                let fingerprint = prepared.peer_fingerprint_hex();
                let (decision_tx, decision_rx) = oneshot::channel::<IncomingDecision>();

                {
                    if let Ok(mut slot) = pending_incoming.lock() {
                        *slot = Some(PendingIncomingSlot { decision_tx });
                    }
                }

                push_event(
                    &events,
                    EngineEvent::IncomingCall {
                        caller_name,
                        fingerprint,
                    },
                );

                enum RingOutcome {
                    Decision(Result<IncomingDecision, oneshot::error::RecvError>),
                    CallerClosed,
                }

                let outcome = tokio::select! {
                    dec = decision_rx => RingOutcome::Decision(dec),
                    _ = prepared.wait_closed() => RingOutcome::CallerClosed,
                };

                match outcome {
                    RingOutcome::CallerClosed => {
                        if let Ok(mut slot) = pending_incoming.lock() {
                            *slot = None;
                        }
                        push_event(
                            &events,
                            EngineEvent::Hangup {
                                reason: "caller cancelled".to_string(),
                            },
                        );
                    }
                    RingOutcome::Decision(Ok(IncomingDecision::Accept(ack_tx))) => {
                        match prepared.accept(call_config.clone()).await {
                            Ok(session) => {
                                let session = Arc::new(session);
                                install_active_session(
                                    &active_session,
                                    &event_pump_task,
                                    &events,
                                    Arc::clone(&session),
                                )
                                .await;
                                let _ = ack_tx.send(Ok(()));
                            }
                            Err(e) => {
                                let err_str = e.to_string();
                                push_event(
                                    &events,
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

        let (cancel_tx, cancel_rx) = oneshot::channel::<()>();
        if let Ok(mut guard) = self.dial_cancel.lock() {
            if let Some(prev) = guard.take() {
                let _ = prev.send(());
            }
            *guard = Some(cancel_tx);
        }

        let dial_result = self.rt.block_on(async {
            tokio::select! {
                res = CallSession::dial(&ep, &id, &contact, cfg) => res.map_err(|e| e.to_string()),
                _ = cancel_rx => Err("call cancelled by caller".to_string()),
            }
        });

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

    /// Accepts the currently ringing incoming call and waits for `Connected` activation.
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

    /// Encrypts and transmits one 20 ms encoded voice frame over the active call session.
    pub fn send_voice_frame(&self, frame: &[u8]) -> Result<(), String> {
        let session = self.require_active_session()?;
        self.rt
            .block_on(session.send_voice_encoded(frame))
            .map_err(|e| e.to_string())
    }

    /// Pops the next sequence-ordered voice frame from the active session's `JitterBuffer`.
    pub fn pop_voice_frame(&self) -> Option<Vec<u8>> {
        let session = self.require_active_session().ok()?;
        match self.rt.block_on(session.pop_voice_frame()) {
            JitterPop::Frame(bytes) => Some(bytes),
            JitterPop::Buffering | JitterPop::Missing => None,
        }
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
        let bound = self
            .rt
            .block_on(TalkEndpoint::bind_with_secret_key(id.iroh_secret_key()))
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
        let talk1 = bundle.encode().map_err(|e| e.to_string())?;
        let summary = IdentitySummaryJson {
            display_name: id.display_name.clone(),
            fingerprint: hex::encode(id.fingerprint()),
            endpoint_id: hex::encode(id.endpoint_id()),
            talk1,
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

fn push_event(events: &Arc<Mutex<VecDeque<EngineEvent>>>, ev: EngineEvent) {
    if let Ok(mut q) = events.lock() {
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
        },
    );

    if let Ok(mut sess_guard) = active_session.lock() {
        *sess_guard = Some(Arc::clone(&session));
    }

    let events_clone = Arc::clone(events);
    let active_clone = Arc::clone(active_session);
    let pump_handle = tokio::spawn(async move {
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
