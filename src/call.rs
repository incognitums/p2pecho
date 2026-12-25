//! Encrypted 1:1 call signaling (`CALL_CTRL`), live session multiplexing, and mid-call rekeying.

use crate::jitter::{
    CodecError, JitterBuffer, JitterPop, JitterStats, NegotiatedCodec, PassthroughCodec, VoiceCodec,
    DEFAULT_MAX_CAPACITY, DEFAULT_TARGET_DELAY_FRAMES,
};
use crate::pq_crypto::{
    CryptoError, HsInitMessage, HsRespMessage, IdentityKeypair, IdentityPublicKey,
    PqHandshakeInitiator, PqHandshakeResponder, RekeyInitMessage, RekeyInitiatorState,
    RekeyRespMessage, SessionCipher, VOICE_DATAGRAM_HEADER_LEN,
};
use crate::storage::{ContactRecord, ContactStore, StorageError, StoredIdentity};
use crate::transport::{
    QuicBiStream, RouteStatus, TalkConnection, TalkEndpoint, TransportError,
};
use crate::pairing::{compute_pair_sas, PairingBundle};
use crate::wire::{
    clamp_pair_note, read_frame, write_frame, DirectAckPayload, FrameType, PairAcceptedPayload,
    PairAckPayload, PairRequestPayload, WireError,
};
use bytes::Bytes;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::fmt;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{mpsc, oneshot, Mutex};
use tokio::task::JoinHandle;

/// Default automatic mid-call rekey interval (`3 minutes`, per `docs/spec.md §3.2`).
pub const DEFAULT_REKEY_INTERVAL: Duration = Duration::from_secs(180);

/// Default timeout for establishing QUIC + PQ-Hybrid handshake + `RING` when dialing.
pub const DEFAULT_DIAL_CONNECT_TIMEOUT: Duration = Duration::from_secs(20);

/// Default timeout for waiting for peer `ACCEPT` / `REJECT` after `RING` is sent.
pub const DEFAULT_DIAL_RING_TIMEOUT: Duration = Duration::from_secs(40);

/// Default timeout for connecting a direct silent stream before sending a file.
pub const DEFAULT_DIRECT_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

/// Default timeout for completing an incoming QUIC control stream + PQ-Hybrid handshake.
pub const DEFAULT_INCOMING_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);

/// Maximum allowed early-media caller tune PCM16 LE buffer size (`300s` / 5 min @ `16 kHz` mono PCM16).
pub const MAX_EARLY_MEDIA_PCM_BYTES: usize = 9_600_000;

/// Bytes in a single 20 ms 16 kHz mono PCM16 LE audio frame (`320 * 2`).
const EARLY_MEDIA_FRAME_BYTES: usize = 640;

/// Maximum queued early-media frames on the caller side (`25 * 20 ms = 500 ms`).
const MAX_EARLY_MEDIA_QUEUE_FRAMES: usize = 25;

/// Interval between encrypted-call liveness `Ping` heartbeats.
const CALL_HEARTBEAT_INTERVAL: Duration = Duration::from_secs(3);

/// Silence timeout (no control frames or voice datagrams received) before declaring a peer dead.
const CALL_LIVENESS_TIMEOUT: Duration = Duration::from_secs(10);

fn emit_hangup_once(
    emitted: &AtomicBool,
    tx: &mpsc::UnboundedSender<CallEvent>,
    reason: String,
) {
    if emitted
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_ok()
    {
        let _ = tx.send(CallEvent::Hangup { reason });
    }
}

/// Encrypted call control messages carried over `FrameType::CallCtrl` (`0x03`).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "SCREAMING_SNAKE_CASE")]
pub enum CallControl {
    Ring {
        caller_name: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        codecs: Option<Vec<String>>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        early_media: Option<bool>,
    },
    Ringing {
        #[serde(default)]
        early_media: bool,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        codec: Option<String>,
    },
    Accept {
        #[serde(default, skip_serializing_if = "Option::is_none")]
        codec: Option<String>,
    },
    Reject { reason: String },
    Hangup,
    Mute { muted: bool },
}

impl CallControl {
    /// Serializes this `CallControl` message into UTF-8 JSON bytes.
    pub fn encode(&self) -> Result<Vec<u8>, CallError> {
        serde_json::to_vec(self).map_err(|e| CallError::Protocol(e.to_string()))
    }

    /// Deserializes a `CallControl` message from UTF-8 JSON bytes.
    pub fn decode(bytes: &[u8]) -> Result<Self, CallError> {
        serde_json::from_slice(bytes).map_err(|e| CallError::Protocol(e.to_string()))
    }
}

/// Structured encrypted chat payload carried over `FrameType::ChatMsg` (`0x04`).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ChatEnvelope {
    pub id: String,
    pub ts: u64,
    pub kind: String,
    pub body: String,
}

impl ChatEnvelope {
    /// Creates a new UTF-8 text chat message envelope.
    pub fn text(body: impl Into<String>) -> Self {
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let mut rand_id = [0u8; 8];
        let _ = getrandom::fill(&mut rand_id);
        Self {
            id: hex::encode(rand_id),
            ts,
            kind: "text".to_string(),
            body: body.into(),
        }
    }
}

/// Errors produced during call signaling and live 1:1 sessions.
#[derive(Debug)]
pub enum CallError {
    Transport(TransportError),
    Wire(WireError),
    Crypto(CryptoError),
    Storage(StorageError),
    Codec(CodecError),
    CallRejected(String),
    UnknownCaller(String),
    Protocol(String),
    SessionClosed,
}

impl fmt::Display for CallError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Transport(e) => write!(f, "transport error: {}", e),
            Self::Wire(e) => write!(f, "wire error: {}", e),
            Self::Crypto(e) => write!(f, "crypto error: {}", e),
            Self::Storage(e) => write!(f, "storage error: {}", e),
            Self::Codec(e) => write!(f, "codec error: {}", e),
            Self::CallRejected(reason) => write!(f, "call rejected by peer: {}", reason),
            Self::UnknownCaller(fp) => write!(f, "incoming call from unpaired fingerprint: {}", fp),
            Self::Protocol(msg) => write!(f, "call protocol error: {}", msg),
            Self::SessionClosed => write!(f, "call session closed"),
        }
    }
}

impl std::error::Error for CallError {}

impl From<TransportError> for CallError {
    fn from(e: TransportError) -> Self {
        Self::Transport(e)
    }
}

impl From<WireError> for CallError {
    fn from(e: WireError) -> Self {
        Self::Wire(e)
    }
}

impl From<CryptoError> for CallError {
    fn from(e: CryptoError) -> Self {
        Self::Crypto(e)
    }
}

impl From<StorageError> for CallError {
    fn from(e: StorageError) -> Self {
        Self::Storage(e)
    }
}

impl From<CodecError> for CallError {
    fn from(e: CodecError) -> Self {
        Self::Codec(e)
    }
}

/// Configuration parameters for a live [`CallSession`].
#[derive(Clone, Debug)]
pub struct CallConfig {
    /// Optional periodic mid-call rekey timer (`None` disables automatic timer rekeying).
    pub rekey_interval: Option<Duration>,
    /// Target playout buffer delay in 20 ms frames (default `3`).
    pub jitter_target_frames: usize,
    /// Maximum jitter buffer capacity in frames (default `64`).
    pub jitter_max_capacity: usize,
    /// Prefer Opus 20 ms VoIP compression when supported by both peers (default `true`).
    pub prefer_opus: bool,
}

impl Default for CallConfig {
    fn default() -> Self {
        Self {
            rekey_interval: Some(DEFAULT_REKEY_INTERVAL),
            jitter_target_frames: DEFAULT_TARGET_DELAY_FRAMES,
            jitter_max_capacity: DEFAULT_MAX_CAPACITY,
            prefer_opus: true,
        }
    }
}

impl CallConfig {
    fn offered_codecs(&self) -> Option<Vec<String>> {
        if self.prefer_opus {
            Some(vec!["opus".to_string(), "pcm16".to_string()])
        } else {
            None
        }
    }

    fn negotiate_incoming(&self, offered_codecs: Option<&[String]>) -> (NegotiatedCodec, Option<String>) {
        let peer_supports_opus = offered_codecs
            .map(|list| list.iter().any(|c| c.eq_ignore_ascii_case("opus")))
            .unwrap_or(false);
        if self.prefer_opus && peer_supports_opus {
            (NegotiatedCodec::Opus, Some("opus".to_string()))
        } else {
            (NegotiatedCodec::Pcm16, None)
        }
    }

    fn negotiate_dial_accept(&self, accept_codec: Option<&str>) -> NegotiatedCodec {
        let accepted_opus = accept_codec
            .map(|c| c.eq_ignore_ascii_case("opus"))
            .unwrap_or(false);
        if self.prefer_opus && accepted_opus {
            NegotiatedCodec::Opus
        } else {
            NegotiatedCodec::Pcm16
        }
    }
}

/// Asynchronous events emitted by a live [`CallSession`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CallEvent {
    ChatReceived {
        sender: String,
        text: String,
        ts: u64,
    },
    VoiceFrameReceived {
        seq: u64,
    },
    Rekeyed {
        new_epoch: u32,
    },
    PeerMuted {
        muted: bool,
    },
    Hangup {
        reason: String,
    },
    Error(String),
}

struct SessionInner {
    conn: TalkConnection,
    ctrl_send: Mutex<iroh::endpoint::SendStream>,
    cipher: Mutex<SessionCipher>,
    our_identity: IdentityKeypair,
    peer_pk: IdentityPublicKey,
    peer_name: String,
    jitter: Mutex<JitterBuffer>,
    codec: Mutex<Box<dyn VoiceCodec>>,
    codec_name: &'static str,
    pending_rekey: Mutex<Option<(RekeyInitiatorState, oneshot::Sender<Result<u32, CallError>>)>>,
    stream_voice_tx_seq: Mutex<u64>,
    muted: Mutex<bool>,
}

impl SessionInner {
    async fn send_encrypted_frame(
        &self,
        frame_type: FrameType,
        plaintext: &[u8],
    ) -> Result<(), CallError> {
        let encrypted = {
            let mut cipher = self.cipher.lock().await;
            cipher.encrypt_stream_payload(frame_type.as_u8(), plaintext)?
        };
        let mut send = self.ctrl_send.lock().await;
        write_frame(&mut *send, frame_type, &encrypted).await?;
        Ok(())
    }

    async fn initiate_rekey(&self) -> Result<u32, CallError> {
        let (rx, init_wire) = {
            let mut pending = self.pending_rekey.lock().await;
            if pending.is_some() {
                return Err(CallError::Protocol("rekey already in progress".to_string()));
            }
            let (state, init_msg) = {
                let cipher = self.cipher.lock().await;
                cipher.begin_rekey(&self.our_identity)?
            };
            let wire = init_msg.encode();
            let (tx, rx) = oneshot::channel();
            *pending = Some((state, tx));
            (rx, wire)
        };

        {
            let mut send = self.ctrl_send.lock().await;
            if let Err(e) = write_frame(&mut *send, FrameType::RekeyInit, &init_wire).await {
                let mut pending = self.pending_rekey.lock().await;
                *pending = None;
                return Err(CallError::Wire(e));
            }
        }

        rx.await.map_err(|_| CallError::SessionClosed)?
    }
}

/// Active, post-handshake 1:1 encrypted call & chat session over `iroh` QUIC.
pub struct CallSession {
    inner: Arc<SessionInner>,
    events_rx: Mutex<mpsc::UnboundedReceiver<CallEvent>>,
    tasks: Vec<JoinHandle<()>>,
}

struct EarlyMediaGuard(Option<(oneshot::Sender<()>, JoinHandle<()>)>);

impl Drop for EarlyMediaGuard {
    fn drop(&mut self) {
        if let Some((stop_tx, handle)) = self.0.take() {
            let _ = stop_tx.send(());
            handle.abort();
        }
    }
}

/// Authenticated incoming call awaiting local `accept` or `reject` decision.
pub struct PreparedIncomingCall {
    conn: TalkConnection,
    ctrl: QuicBiStream,
    cipher: Arc<Mutex<SessionCipher>>,
    our_identity: IdentityKeypair,
    peer_pk: IdentityPublicKey,
    peer_fingerprint: [u8; 32],
    caller_name: String,
    offered_codecs: Option<Vec<String>>,
    caller_supports_early_media: bool,
    early_media_task: EarlyMediaGuard,
}

impl PreparedIncomingCall {
    /// Returns the caller's display name / contact alias.
    pub fn caller_name(&self) -> &str {
        &self.caller_name
    }

    /// Returns `true` if the caller advertised early-media / `RINGING` support (`ORDER-AH+`).
    pub fn caller_supports_early_media(&self) -> bool {
        self.caller_supports_early_media
    }

    /// Waits until the caller closes or aborts the incoming QUIC connection before accept.
    pub async fn wait_closed(&self) {
        self.conn.wait_closed().await;
    }

    /// Returns the caller's 32-byte hybrid identity fingerprint.
    pub fn peer_fingerprint(&self) -> [u8; 32] {
        self.peer_fingerprint
    }

    /// Returns the caller's hex-encoded hybrid identity fingerprint.
    pub fn peer_fingerprint_hex(&self) -> String {
        hex::encode(self.peer_fingerprint)
    }

    /// Starts streaming an E2EE caller-tune PCM16 LE (`16 kHz` mono) buffer back to the caller
    /// if the caller advertised `early_media: Some(true)` in `CallControl::Ring`.
    ///
    /// Returns `Ok(false)` without sending any pre-accept frames for legacy `v0.5.3` callers.
    pub async fn start_early_media_pcm(&mut self, mut pcm16_le: Vec<u8>) -> Result<bool, CallError> {
        if !self.caller_supports_early_media {
            return Ok(false);
        }
        self.stop_early_media().await;

        if pcm16_le.len() > MAX_EARLY_MEDIA_PCM_BYTES {
            pcm16_le.truncate(MAX_EARLY_MEDIA_PCM_BYTES);
        }
        let aligned_len = (pcm16_le.len() / EARLY_MEDIA_FRAME_BYTES) * EARLY_MEDIA_FRAME_BYTES;
        if aligned_len < EARLY_MEDIA_FRAME_BYTES {
            return Err(CallError::Protocol("early media PCM too short".to_string()));
        }
        pcm16_le.truncate(aligned_len);

        let default_cfg = CallConfig::default();
        let (negotiated, ringing_codec) =
            default_cfg.negotiate_incoming(self.offered_codecs.as_deref());
        let mut codec: Box<dyn VoiceCodec> = match negotiated.build_codec() {
            Ok(c) => c,
            Err(_) => Box::new(PassthroughCodec::default()),
        };

        let ringing_bytes = CallControl::Ringing {
            early_media: true,
            codec: ringing_codec,
        }
        .encode()?;
        let ringing_ct = {
            let mut cipher = self.cipher.lock().await;
            cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &ringing_bytes)?
        };
        write_frame(&mut self.ctrl, FrameType::CallCtrl, &ringing_ct).await?;

        let (stop_tx, mut stop_rx) = oneshot::channel::<()>();
        let cipher_clone = Arc::clone(&self.cipher);
        let conn_clone = self.conn.clone();
        let total_frames = aligned_len / EARLY_MEDIA_FRAME_BYTES;
        let max_ticks = MAX_EARLY_MEDIA_PCM_BYTES / EARLY_MEDIA_FRAME_BYTES;

        let handle = tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_millis(20));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let mut frame_idx = 0usize;
            let mut ticks_sent = 0usize;
            let mut consec_errors = 0u32;
            let mut samples = [0i16; 320];

            loop {
                tokio::select! {
                    biased;
                    _ = &mut stop_rx => break,
                    _ = ticker.tick() => {
                        if ticks_sent >= max_ticks {
                            break;
                        }
                        let start = (frame_idx % total_frames) * EARLY_MEDIA_FRAME_BYTES;
                        let slice = &pcm16_le[start..start + EARLY_MEDIA_FRAME_BYTES];
                        for (i, ch) in slice.chunks_exact(2).enumerate() {
                            samples[i] = i16::from_le_bytes([ch[0], ch[1]]);
                        }
                        let encoded = match codec.encode_frame(&samples) {
                            Ok(b) => b,
                            Err(_) => break,
                        };
                        let dgram = {
                            let mut cipher = cipher_clone.lock().await;
                            match cipher.encrypt_voice_datagram(&encoded) {
                                Ok(d) => d,
                                Err(_) => break,
                            }
                        };
                        match conn_clone.send_voice_datagram(Bytes::from(dgram)) {
                            Ok(()) => {
                                consec_errors = 0;
                            }
                            Err(_) => {
                                consec_errors += 1;
                                if consec_errors >= 5 {
                                    break;
                                }
                            }
                        }
                        frame_idx += 1;
                        ticks_sent += 1;
                    }
                }
            }
        });

        self.early_media_task.0 = Some((stop_tx, handle));
        Ok(true)
    }

    /// Stops any active early-media caller-tune streaming task cleanly before accept/reject.
    pub async fn stop_early_media(&mut self) {
        if let Some((stop_tx, mut handle)) = self.early_media_task.0.take() {
            let _ = stop_tx.send(());
            if tokio::time::timeout(Duration::from_millis(250), &mut handle)
                .await
                .is_err()
            {
                handle.abort();
                let _ = handle.await;
            }
        }
    }

    /// Accepts the incoming call, transmits encrypted `CallControl::Accept`, and activates the session.
    pub async fn accept(mut self, config: CallConfig) -> Result<CallSession, CallError> {
        self.stop_early_media().await;
        let Self {
            conn,
            mut ctrl,
            cipher,
            our_identity,
            peer_pk,
            caller_name,
            offered_codecs,
            ..
        } = self;
        let cipher_mutex = Arc::try_unwrap(cipher).map_err(|_| {
            CallError::Protocol("early media cipher still referenced during accept".to_string())
        })?;
        let mut cipher = cipher_mutex.into_inner();
        let (negotiated, accept_codec) = config.negotiate_incoming(offered_codecs.as_deref());
        let acc = CallControl::Accept {
            codec: accept_codec,
        }
        .encode()?;
        let acc_ct = cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &acc)?;
        write_frame(&mut ctrl, FrameType::CallCtrl, &acc_ct).await?;

        Ok(CallSession::spawn_active(
            conn,
            ctrl,
            cipher,
            our_identity,
            peer_pk,
            caller_name,
            config,
            negotiated,
        ))
    }

    /// Rejects the incoming call and transmits encrypted `CallControl::Reject`.
    pub async fn reject(mut self, reason: &str) -> Result<(), CallError> {
        self.stop_early_media().await;
        let Self {
            mut ctrl,
            cipher,
            ..
        } = self;
        let rej = CallControl::Reject {
            reason: reason.to_string(),
        }
        .encode()?;
        let rej_ct = {
            let mut c = cipher.lock().await;
            c.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &rej)?
        };
        let _ = write_frame(&mut ctrl, FrameType::CallCtrl, &rej_ct).await;
        let _ = ctrl.send.finish();
        Ok(())
    }
}

/// Authenticated silent direct-messaging or file-transfer session (`DirectText` or `FileStart`).
pub struct PreparedDirectSession {
    conn: TalkConnection,
    ctrl: QuicBiStream,
    cipher: SessionCipher,
    peer_fingerprint: [u8; 32],
    peer_name: String,
    first_frame_type: FrameType,
    first_plaintext: Vec<u8>,
}

impl PreparedDirectSession {
    /// Returns the sender's display name / contact alias.
    pub fn peer_name(&self) -> &str {
        &self.peer_name
    }

    /// Returns the sender's 32-byte hybrid identity fingerprint.
    pub fn peer_fingerprint(&self) -> [u8; 32] {
        self.peer_fingerprint
    }

    /// Returns the sender's hex-encoded hybrid identity fingerprint.
    pub fn peer_fingerprint_hex(&self) -> String {
        hex::encode(self.peer_fingerprint)
    }

    /// Returns the first encrypted control frame type (`DirectText` or `FileStart`).
    pub fn first_frame_type(&self) -> FrameType {
        self.first_frame_type
    }

    /// Returns the already-decrypted payload of the first frame (`DirectTextPayload` or `FileStartPayload` JSON).
    pub fn first_plaintext(&self) -> &[u8] {
        &self.first_plaintext
    }

    /// Reads and decrypts the next frame on the direct stream.
    pub async fn read_next_frame(&mut self) -> Result<(FrameType, Vec<u8>), CallError> {
        let frame = read_frame(&mut self.ctrl).await?;
        let pt = self
            .cipher
            .decrypt_stream_payload(frame.frame_type.as_u8(), &frame.payload)?;
        Ok((frame.frame_type, pt))
    }

    /// Encrypts and writes `DirectAckPayload` back to the sender and finishes the outbound stream.
    pub async fn send_ack_and_finish(&mut self, ack: &DirectAckPayload) -> Result<(), CallError> {
        let json = serde_json::to_vec(ack).map_err(|e| CallError::Protocol(e.to_string()))?;
        let ct = self
            .cipher
            .encrypt_stream_payload(FrameType::DirectAck.as_u8(), &json)?;
        write_frame(&mut self.ctrl, FrameType::DirectAck, &ct).await?;
        let _ = self.ctrl.send.finish();
        // Keep connection alive briefly so peer reads DirectAck before QUIC close
        tokio::time::sleep(Duration::from_millis(50)).await;
        let _ = &self.conn;
        Ok(())
    }
}

/// Authenticated incoming one-way pair request awaiting acceptance or rejection.
pub struct PreparedPairRequest {
    pub conn: TalkConnection,
    pub ctrl: QuicBiStream,
    pub cipher: SessionCipher,
    pub peer_fingerprint: [u8; 32],
    pub peer_name: String,
    pub echo1: String,
    pub note: String,
    pub sas: String,
}

impl PreparedPairRequest {
    /// Encrypts and sends `FrameType::PairAck` with the given `status` and computed `sas`,
    /// then finishes the outbound control stream.
    pub async fn send_ack(mut self, status: &str) -> Result<(), CallError> {
        let ack = PairAckPayload {
            status: status.to_string(),
            sas: self.sas.clone(),
        };
        let json = serde_json::to_vec(&ack).map_err(|e| CallError::Protocol(e.to_string()))?;
        let ct = self
            .cipher
            .encrypt_stream_payload(FrameType::PairAck.as_u8(), &json)?;
        write_frame(&mut self.ctrl, FrameType::PairAck, &ct).await?;
        let _ = self.ctrl.send.finish();
        tokio::time::sleep(Duration::from_millis(50)).await;
        let _ = &self.conn;
        Ok(())
    }
}

/// Demultiplexed post-handshake incoming connection: call, direct message/file, or one-way pair signaling.
pub enum IncomingSessionKind {
    Call(PreparedIncomingCall),
    Direct(PreparedDirectSession),
    PairRequest(PreparedPairRequest),
    PairAccepted {
        peer_fingerprint: [u8; 32],
        peer_name: String,
    },
}

/// Outbound PQ-Hybrid authenticated stream for direct text/file delivery.
pub struct DirectClientStream {
    _conn: TalkConnection,
    ctrl: QuicBiStream,
    cipher: SessionCipher,
}

impl DirectClientStream {
    /// Encrypts and writes one frame over the direct control stream.
    pub async fn send_encrypted(
        &mut self,
        frame_type: FrameType,
        plaintext: &[u8],
    ) -> Result<(), CallError> {
        let ct = self
            .cipher
            .encrypt_stream_payload(frame_type.as_u8(), plaintext)?;
        write_frame(&mut self.ctrl, frame_type, &ct).await?;
        Ok(())
    }

    /// Finishes the outbound send half and reads the peer's encrypted `DirectAck`.
    pub async fn finish_and_recv_ack(&mut self) -> Result<DirectAckPayload, CallError> {
        let _ = self.ctrl.send.finish();
        let ack_frame = read_frame(&mut self.ctrl).await?;
        if ack_frame.frame_type != FrameType::DirectAck {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::DirectAck,
                got: ack_frame.frame_type,
            }));
        }
        let ack_pt = self
            .cipher
            .decrypt_stream_payload(FrameType::DirectAck.as_u8(), &ack_frame.payload)?;
        serde_json::from_slice::<DirectAckPayload>(&ack_pt)
            .map_err(|e| CallError::Protocol(e.to_string()))
    }
}

impl CallSession {
    /// Accepts one incoming QUIC connection, authenticates the peer via PQ-Hybrid handshake
    /// against `contacts`, inspects the first encrypted control frame, and dispatches either
    /// [`IncomingSessionKind::Call`] (`CallControl::Ring`) or [`IncomingSessionKind::Direct`]
    /// (`FrameType::DirectText` / `FrameType::FileStart`).
    pub async fn prepare_incoming_connection(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contacts: &ContactStore,
    ) -> Result<IncomingSessionKind, CallError> {
        let conn = endpoint.accept().await?;
        Self::prepare_incoming_from_conn(conn, local_identity, contacts).await
    }

    /// Completes the PQ-Hybrid handshake and first-frame dispatch on an already accepted
    /// [`TalkConnection`], rejecting unpaired callers before `HsResp`.
    pub async fn prepare_incoming_from_conn(
        conn: TalkConnection,
        local_identity: &StoredIdentity,
        contacts: &ContactStore,
    ) -> Result<IncomingSessionKind, CallError> {
        Self::prepare_incoming_from_conn_with_options(conn, local_identity, contacts, false).await
    }

    /// Completes the PQ-Hybrid handshake and first-frame dispatch on an already accepted
    /// [`TalkConnection`], optionally allowing unpaired peers to submit `FrameType::PairRequest`
    /// only when `allow_pair_requests` is `true`.
    pub async fn prepare_incoming_from_conn_with_options(
        conn: TalkConnection,
        local_identity: &StoredIdentity,
        contacts: &ContactStore,
        allow_pair_requests: bool,
    ) -> Result<IncomingSessionKind, CallError> {
        let (ctrl, cipher, peer_pk, peer_fp, contact_opt, first_frame) = tokio::time::timeout(
            DEFAULT_INCOMING_HANDSHAKE_TIMEOUT,
            async {
                let mut ctrl = conn.accept_control_stream().await?;

                let init_frame = read_frame(&mut ctrl).await?;
                if init_frame.frame_type != FrameType::HsInit {
                    return Err(CallError::Transport(TransportError::UnexpectedFrame {
                        expected: FrameType::HsInit,
                        got: init_frame.frame_type,
                    }));
                }
                let init_msg = HsInitMessage::decode(&init_frame.payload)?;
                let peer_pk = init_msg.identity_pk.clone();
                let peer_fp = peer_pk.fingerprint();

                let contact_opt = contacts.get_by_fingerprint(&peer_fp)?;
                if contact_opt.is_none() && !allow_pair_requests {
                    return Err(CallError::UnknownCaller(hex::encode(peer_fp)));
                }

                let responder = PqHandshakeResponder::new(
                    local_identity.identity_keypair(),
                    peer_fp,
                    *local_identity.pairing_psk,
                );
                let (resp_msg, cipher) = responder.respond(&init_msg)?;
                write_frame(&mut ctrl, FrameType::HsResp, &resp_msg.encode()).await?;

                let first_frame = read_frame(&mut ctrl).await?;
                Ok::<_, CallError>((ctrl, cipher, peer_pk, peer_fp, contact_opt, first_frame))
            },
        )
        .await
        .map_err(|_| CallError::Protocol("incoming handshake timeout after 10s".to_string()))??;
        let mut cipher = cipher;

        // Strict fail-closed gate: unpaired peers may ONLY send FrameType::PairRequest.
        if contact_opt.is_none() && first_frame.frame_type != FrameType::PairRequest {
            return Err(CallError::UnknownCaller(hex::encode(peer_fp)));
        }

        match first_frame.frame_type {
            FrameType::PairRequest => {
                let pt = cipher.decrypt_stream_payload(
                    FrameType::PairRequest.as_u8(),
                    &first_frame.payload,
                )?;
                let payload: PairRequestPayload = serde_json::from_slice(&pt)
                    .map_err(|e| CallError::Protocol(format!("invalid PairRequest payload: {}", e)))?;
                let bundle = PairingBundle::decode(&payload.echo1)
                    .map_err(|e| CallError::Protocol(format!("invalid PairRequest echo1: {}", e)))?;
                if bundle.peer_fingerprint != peer_fp {
                    return Err(CallError::Protocol(
                        "PairRequest echo1 fingerprint mismatch".to_string(),
                    ));
                }
                if peer_fp == local_identity.fingerprint() {
                    return Err(CallError::Protocol("cannot pair with self".to_string()));
                }
                let sas = compute_pair_sas(
                    &local_identity.fingerprint(),
                    &*local_identity.pairing_psk,
                    &peer_fp,
                    &bundle.psk,
                );
                let note = clamp_pair_note(&payload.note);
                let peer_name = if let Some(ref c) = contact_opt {
                    c.alias
                        .clone()
                        .filter(|a| !a.trim().is_empty())
                        .unwrap_or_else(|| c.name.clone())
                } else {
                    bundle.name.clone()
                };
                Ok(IncomingSessionKind::PairRequest(PreparedPairRequest {
                    conn,
                    ctrl,
                    cipher,
                    peer_fingerprint: peer_fp,
                    peer_name,
                    echo1: payload.echo1,
                    note,
                    sas,
                }))
            }
            FrameType::PairAccepted => {
                let contact = contact_opt
                    .ok_or_else(|| CallError::UnknownCaller(hex::encode(peer_fp)))?;
                let pt = cipher.decrypt_stream_payload(
                    FrameType::PairAccepted.as_u8(),
                    &first_frame.payload,
                )?;
                let payload: PairAcceptedPayload = serde_json::from_slice(&pt)
                    .map_err(|e| CallError::Protocol(format!("invalid PairAccepted payload: {}", e)))?;
                if !payload
                    .accepter_fingerprint
                    .eq_ignore_ascii_case(&hex::encode(peer_fp))
                {
                    return Err(CallError::Protocol(
                        "PairAccepted fingerprint mismatch".to_string(),
                    ));
                }
                let peer_name = contact
                    .alias
                    .clone()
                    .filter(|a| !a.trim().is_empty())
                    .unwrap_or_else(|| {
                        if payload.accepter_name.trim().is_empty() {
                            contact.name.clone()
                        } else {
                            payload.accepter_name
                        }
                    });
                Ok(IncomingSessionKind::PairAccepted {
                    peer_fingerprint: peer_fp,
                    peer_name,
                })
            }
            FrameType::CallCtrl => {
                let contact = contact_opt
                    .ok_or_else(|| CallError::UnknownCaller(hex::encode(peer_fp)))?;
                let ring_pt = cipher
                    .decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &first_frame.payload)?;
                let (caller_name, offered_codecs, caller_supports_early_media) =
                    match CallControl::decode(&ring_pt)? {
                        CallControl::Ring {
                            caller_name,
                            codecs,
                            early_media,
                        } => (caller_name, codecs, early_media == Some(true)),
                        other => {
                            return Err(CallError::Protocol(format!(
                                "expected RING, got {:?}",
                                other
                            )))
                        }
                    };

                let display_peer = if caller_name.trim().is_empty() {
                    contact.name.clone()
                } else {
                    caller_name
                };

                Ok(IncomingSessionKind::Call(PreparedIncomingCall {
                    conn,
                    ctrl,
                    cipher: Arc::new(Mutex::new(cipher)),
                    our_identity: local_identity.identity_keypair(),
                    peer_pk,
                    peer_fingerprint: peer_fp,
                    caller_name: display_peer,
                    offered_codecs,
                    caller_supports_early_media,
                    early_media_task: EarlyMediaGuard(None),
                }))
            }
            FrameType::DirectText | FrameType::FileStart => {
                let contact = contact_opt
                    .ok_or_else(|| CallError::UnknownCaller(hex::encode(peer_fp)))?;
                let first_pt = cipher.decrypt_stream_payload(
                    first_frame.frame_type.as_u8(),
                    &first_frame.payload,
                )?;
                Ok(IncomingSessionKind::Direct(PreparedDirectSession {
                    conn,
                    ctrl,
                    cipher,
                    peer_fingerprint: peer_fp,
                    peer_name: contact.name.clone(),
                    first_frame_type: first_frame.frame_type,
                    first_plaintext: first_pt,
                }))
            }
            other => Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::CallCtrl,
                got: other,
            })),
        }
    }

    /// Sends a one-way encrypted `PairRequest` to `peer_bundle` over `conn` and verifies the
    /// responder's `PairAck` 6-digit SAS matches locally computed `compute_pair_sas`.
    pub async fn send_pair_request(
        conn: TalkConnection,
        local_identity: &StoredIdentity,
        local_direct_addr: Option<String>,
        peer_bundle: &PairingBundle,
        note: &str,
    ) -> Result<PairAckPayload, CallError> {
        if peer_bundle.peer_fingerprint == local_identity.fingerprint() {
            return Err(CallError::Protocol("cannot pair with self".to_string()));
        }
        let mut ctrl = conn.open_control_stream().await?;
        let hs = PqHandshakeInitiator::new(
            local_identity.identity_keypair(),
            peer_bundle.peer_fingerprint,
            peer_bundle.psk,
        )?;
        write_frame(&mut ctrl, FrameType::HsInit, &hs.init_message().encode()).await?;
        let resp_frame = read_frame(&mut ctrl).await?;
        if resp_frame.frame_type != FrameType::HsResp {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::HsResp,
                got: resp_frame.frame_type,
            }));
        }
        let resp_msg = HsRespMessage::decode(&resp_frame.payload)?;
        let mut cipher = hs.finish(&resp_msg)?;

        let my_echo1 = local_identity
            .pairing_bundle(local_direct_addr)
            .encode()
            .map_err(|e| CallError::Protocol(e.to_string()))?;
        let payload = PairRequestPayload {
            echo1: my_echo1,
            note: clamp_pair_note(note),
        };
        let req_json =
            serde_json::to_vec(&payload).map_err(|e| CallError::Protocol(e.to_string()))?;
        let req_ct = cipher.encrypt_stream_payload(FrameType::PairRequest.as_u8(), &req_json)?;
        write_frame(&mut ctrl, FrameType::PairRequest, &req_ct).await?;
        let _ = ctrl.send.finish();

        let ack_frame = read_frame(&mut ctrl).await?;
        if ack_frame.frame_type != FrameType::PairAck {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::PairAck,
                got: ack_frame.frame_type,
            }));
        }
        let ack_pt =
            cipher.decrypt_stream_payload(FrameType::PairAck.as_u8(), &ack_frame.payload)?;
        let ack: PairAckPayload = serde_json::from_slice(&ack_pt)
            .map_err(|e| CallError::Protocol(format!("invalid PairAck payload: {}", e)))?;

        let expected_sas = compute_pair_sas(
            &local_identity.fingerprint(),
            &*local_identity.pairing_psk,
            &peer_bundle.peer_fingerprint,
            &peer_bundle.psk,
        );
        if ack.sas != expected_sas {
            return Err(CallError::Protocol("pair SAS mismatch".to_string()));
        }
        Ok(ack)
    }

    /// Sends a best-effort encrypted `PairAccepted` callback to the requester after acceptance.
    pub async fn send_pair_accepted(
        conn: TalkConnection,
        local_identity: &StoredIdentity,
        peer_bundle: &PairingBundle,
    ) -> Result<(), CallError> {
        let mut ctrl = conn.open_control_stream().await?;
        let hs = PqHandshakeInitiator::new(
            local_identity.identity_keypair(),
            peer_bundle.peer_fingerprint,
            peer_bundle.psk,
        )?;
        write_frame(&mut ctrl, FrameType::HsInit, &hs.init_message().encode()).await?;
        let resp_frame = read_frame(&mut ctrl).await?;
        if resp_frame.frame_type != FrameType::HsResp {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::HsResp,
                got: resp_frame.frame_type,
            }));
        }
        let resp_msg = HsRespMessage::decode(&resp_frame.payload)?;
        let mut cipher = hs.finish(&resp_msg)?;

        let payload = PairAcceptedPayload {
            accepter_name: local_identity.display_name.clone(),
            accepter_fingerprint: hex::encode(local_identity.fingerprint()),
        };
        let json = serde_json::to_vec(&payload).map_err(|e| CallError::Protocol(e.to_string()))?;
        let ct = cipher.encrypt_stream_payload(FrameType::PairAccepted.as_u8(), &json)?;
        write_frame(&mut ctrl, FrameType::PairAccepted, &ct).await?;
        let _ = ctrl.send.finish();
        tokio::time::sleep(Duration::from_millis(50)).await;
        Ok(())
    }

    /// Accepts one incoming QUIC connection, authenticates the caller via PQ-Hybrid handshake
    /// against `contacts`, decrypts `CallControl::Ring`, and returns a [`PreparedIncomingCall`]
    /// ready to be accepted or rejected asynchronously.
    pub async fn prepare_incoming(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contacts: &ContactStore,
    ) -> Result<PreparedIncomingCall, CallError> {
        match Self::prepare_incoming_connection(endpoint, local_identity, contacts).await? {
            IncomingSessionKind::Call(call) => Ok(call),
            IncomingSessionKind::Direct(direct) => Err(CallError::Protocol(format!(
                "expected incoming call, got direct frame {:?}",
                direct.first_frame_type()
            ))),
            IncomingSessionKind::PairRequest(_) | IncomingSessionKind::PairAccepted { .. } => {
                Err(CallError::Protocol(
                    "expected incoming call, got pair signaling frame".to_string(),
                ))
            }
        }
    }

    /// Opens an outbound QUIC connection to `contact` and completes the PQ-Hybrid handshake
    /// for silent direct message or streaming file transfer.
    pub async fn connect_direct_stream(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contact: &ContactRecord,
    ) -> Result<DirectClientStream, CallError> {
        let remote_addr = contact.endpoint_addr()?;
        let expected_fp = contact.peer_fingerprint_bytes()?;
        let psk = contact.psk_bytes()?;

        let conn = endpoint.connect(remote_addr).await?;
        let mut ctrl = conn.open_control_stream().await?;

        let hs = PqHandshakeInitiator::new(local_identity.identity_keypair(), expected_fp, psk)?;
        write_frame(&mut ctrl, FrameType::HsInit, &hs.init_message().encode()).await?;

        let resp_frame = read_frame(&mut ctrl).await?;
        if resp_frame.frame_type != FrameType::HsResp {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::HsResp,
                got: resp_frame.frame_type,
            }));
        }
        let resp_msg = HsRespMessage::decode(&resp_frame.payload)?;
        let cipher = hs.finish(&resp_msg)?;

        Ok(DirectClientStream {
            _conn: conn,
            ctrl,
            cipher,
        })
    }

    /// Dials `contact` over `endpoint`, completes PQ-Hybrid handshake, sends `RING`,
    /// awaits `ACCEPT`, and starts the concurrent control + voice session tasks.
    pub async fn dial(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contact: &ContactRecord,
        config: CallConfig,
    ) -> Result<Self, CallError> {
        Self::dial_with_early_media(endpoint, local_identity, contact, config, |_| {}, None).await
    }

    /// Dials `contact` with `ORDER-AH` `Calling -> Ringing` signaling and optional E2EE
    /// remote caller-tune early-media reception.
    pub async fn dial_with_early_media<F>(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contact: &ContactRecord,
        config: CallConfig,
        mut on_ringing: F,
        early_media_frames: Option<Arc<std::sync::Mutex<VecDeque<Vec<u8>>>>>,
    ) -> Result<Self, CallError>
    where
        F: FnMut(bool) + Send,
    {
        let remote_addr = contact.endpoint_addr()?;
        let expected_fp = contact.peer_fingerprint_bytes()?;
        let psk = contact.psk_bytes()?;

        let (conn, mut ctrl, peer_pk, mut cipher) = tokio::time::timeout(
            DEFAULT_DIAL_CONNECT_TIMEOUT,
            async {
                let conn = endpoint.connect(remote_addr).await?;
                let mut ctrl = conn.open_control_stream().await?;

                let hs = PqHandshakeInitiator::new(
                    local_identity.identity_keypair(),
                    expected_fp,
                    psk,
                )?;
                write_frame(&mut ctrl, FrameType::HsInit, &hs.init_message().encode()).await?;

                let resp_frame = read_frame(&mut ctrl).await?;
                if resp_frame.frame_type != FrameType::HsResp {
                    return Err(CallError::Transport(TransportError::UnexpectedFrame {
                        expected: FrameType::HsResp,
                        got: resp_frame.frame_type,
                    }));
                }
                let resp_msg = HsRespMessage::decode(&resp_frame.payload)?;
                let peer_pk = resp_msg.identity_pk.clone();
                let mut cipher = hs.finish(&resp_msg)?;

                // Send encrypted CallControl::Ring with early_media capability advertised
                let ring_bytes = CallControl::Ring {
                    caller_name: local_identity.display_name.clone(),
                    codecs: config.offered_codecs(),
                    early_media: Some(true),
                }
                .encode()?;
                let ring_ct =
                    cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &ring_bytes)?;
                write_frame(&mut ctrl, FrameType::CallCtrl, &ring_ct).await?;

                Ok::<_, CallError>((conn, ctrl, peer_pk, cipher))
            },
        )
        .await
        .map_err(|_| CallError::Protocol("peer unreachable (connect timeout after 20s)".to_string()))??;

        // Notify caller UI that QUIC + PQ-Hybrid + RING reached the remote peer
        on_ringing(false);

        // Wait for encrypted CallControl::Ringing / Accept / Reject within a single 40s deadline
        let ring_deadline = tokio::time::Instant::now() + DEFAULT_DIAL_RING_TIMEOUT;
        let mut early_media_active = false;
        let mut early_codec: Option<Box<dyn VoiceCodec>> = None;

        let negotiated = loop {
            tokio::select! {
                _ = tokio::time::sleep_until(ring_deadline) => {
                    if let Some(ref q) = early_media_frames {
                        if let Ok(mut guard) = q.lock() {
                            guard.clear();
                        }
                    }
                    return Err(CallError::Protocol("no answer (ring timeout after 40s)".to_string()));
                }
                frame_res = read_frame(&mut ctrl) => {
                    let answer_frame = frame_res?;
                    if answer_frame.frame_type != FrameType::CallCtrl {
                        return Err(CallError::Transport(TransportError::UnexpectedFrame {
                            expected: FrameType::CallCtrl,
                            got: answer_frame.frame_type,
                        }));
                    }
                    let answer_pt = cipher
                        .decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &answer_frame.payload)?;
                    match CallControl::decode(&answer_pt)? {
                        CallControl::Ringing { early_media, codec } => {
                            if early_media {
                                let negotiated_early = config.negotiate_dial_accept(codec.as_deref());
                                early_codec = Some(
                                    negotiated_early
                                        .build_codec()
                                        .unwrap_or_else(|_| Box::new(PassthroughCodec::default())),
                                );
                                early_media_active = true;
                                on_ringing(true);
                            }
                        }
                        CallControl::Accept { codec } => {
                            break config.negotiate_dial_accept(codec.as_deref());
                        }
                        CallControl::Reject { reason } => {
                            if let Some(ref q) = early_media_frames {
                                if let Ok(mut guard) = q.lock() {
                                    guard.clear();
                                }
                            }
                            return Err(CallError::CallRejected(reason));
                        }
                        other => {
                            return Err(CallError::Protocol(format!(
                                "expected RINGING, ACCEPT or REJECT, got {:?}",
                                other
                            )));
                        }
                    }
                }
                dgram_res = conn.recv_voice_datagram(), if early_media_active => {
                    if let Ok(dgram) = dgram_res {
                        if dgram.len() >= VOICE_DATAGRAM_HEADER_LEN {
                            if let Ok(encoded) = cipher.decrypt_voice_datagram(&dgram) {
                                if let Some(ref mut dec) = early_codec {
                                    if let Ok(samples) = dec.decode_frame(&encoded) {
                                        let mut pcm_bytes = Vec::with_capacity(samples.len() * 2);
                                        for s in samples {
                                            pcm_bytes.extend_from_slice(&s.to_le_bytes());
                                        }
                                        if let Some(ref q) = early_media_frames {
                                            if let Ok(mut guard) = q.lock() {
                                                if guard.len() >= MAX_EARLY_MEDIA_QUEUE_FRAMES {
                                                    guard.pop_front();
                                                }
                                                guard.push_back(pcm_bytes);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        };

        // Ensure no caller-tune frames bleed into the live voice session
        if let Some(ref q) = early_media_frames {
            if let Ok(mut guard) = q.lock() {
                guard.clear();
            }
        }

        Ok(Self::spawn_active(
            conn,
            ctrl,
            cipher,
            local_identity.identity_keypair(),
            peer_pk,
            contact.name.clone(),
            config,
            negotiated,
        ))
    }

    /// Accepts an incoming QUIC connection on `endpoint`, authenticates the caller against
    /// `contacts` using `local_identity.pairing_psk`, reads `RING`, and replies with `ACCEPT`
    /// or `REJECT` based on `decide_accept(caller_name)`.
    pub async fn accept_incoming<F>(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contacts: &ContactStore,
        config: CallConfig,
        decide_accept: F,
    ) -> Result<Self, CallError>
    where
        F: FnOnce(&str) -> bool,
    {
        let conn = endpoint.accept().await?;
        let mut ctrl = conn.accept_control_stream().await?;

        let init_frame = read_frame(&mut ctrl).await?;
        if init_frame.frame_type != FrameType::HsInit {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::HsInit,
                got: init_frame.frame_type,
            }));
        }
        let init_msg = HsInitMessage::decode(&init_frame.payload)?;
        let peer_pk = init_msg.identity_pk.clone();
        let peer_fp = peer_pk.fingerprint();

        let contact = contacts
            .get_by_fingerprint(&peer_fp)?
            .ok_or_else(|| CallError::UnknownCaller(hex::encode(peer_fp)))?;

        let responder = PqHandshakeResponder::new(
            local_identity.identity_keypair(),
            peer_fp,
            *local_identity.pairing_psk,
        );
        let (resp_msg, mut cipher) = responder.respond(&init_msg)?;
        write_frame(&mut ctrl, FrameType::HsResp, &resp_msg.encode()).await?;

        // Read encrypted CallControl::Ring
        let ring_frame = read_frame(&mut ctrl).await?;
        if ring_frame.frame_type != FrameType::CallCtrl {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::CallCtrl,
                got: ring_frame.frame_type,
            }));
        }
        let ring_pt =
            cipher.decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &ring_frame.payload)?;
        let (caller_name, offered_codecs) = match CallControl::decode(&ring_pt)? {
            CallControl::Ring {
                caller_name,
                codecs,
                ..
            } => (caller_name, codecs),
            other => {
                return Err(CallError::Protocol(format!(
                    "expected RING, got {:?}",
                    other
                )))
            }
        };

        let display_peer = if caller_name.trim().is_empty() {
            contact.name.clone()
        } else {
            caller_name
        };

        if !decide_accept(&display_peer) {
            let rej = CallControl::Reject {
                reason: "call declined".to_string(),
            }
            .encode()?;
            let rej_ct = cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &rej)?;
            let _ = write_frame(&mut ctrl, FrameType::CallCtrl, &rej_ct).await;
            let _ = ctrl.send.finish();
            return Err(CallError::CallRejected("declined locally".to_string()));
        }

        let (negotiated, accept_codec) = config.negotiate_incoming(offered_codecs.as_deref());
        let acc = CallControl::Accept {
            codec: accept_codec,
        }
        .encode()?;
        let acc_ct = cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &acc)?;
        write_frame(&mut ctrl, FrameType::CallCtrl, &acc_ct).await?;

        Ok(Self::spawn_active(
            conn,
            ctrl,
            cipher,
            local_identity.identity_keypair(),
            peer_pk,
            display_peer,
            config,
            negotiated,
        ))
    }

    /// Accepts an incoming QUIC connection using a `StoredIdentity` and explicit `ContactRecord`.
    pub async fn accept_from_stored_contact<F>(
        endpoint: &TalkEndpoint,
        local_identity: &StoredIdentity,
        contact: &ContactRecord,
        config: CallConfig,
        decide_accept: F,
    ) -> Result<Self, CallError>
    where
        F: FnOnce(&str) -> bool,
    {
        let conn = endpoint.accept().await?;
        let mut ctrl = conn.accept_control_stream().await?;

        let init_frame = read_frame(&mut ctrl).await?;
        if init_frame.frame_type != FrameType::HsInit {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::HsInit,
                got: init_frame.frame_type,
            }));
        }
        let init_msg = HsInitMessage::decode(&init_frame.payload)?;
        let peer_pk = init_msg.identity_pk.clone();
        let expected_fp = contact.peer_fingerprint_bytes()?;
        let psk = contact.psk_bytes()?;

        let responder = PqHandshakeResponder::new(local_identity.identity_keypair(), expected_fp, psk);
        let (resp_msg, mut cipher) = responder.respond(&init_msg)?;
        write_frame(&mut ctrl, FrameType::HsResp, &resp_msg.encode()).await?;

        let ring_frame = read_frame(&mut ctrl).await?;
        if ring_frame.frame_type != FrameType::CallCtrl {
            return Err(CallError::Transport(TransportError::UnexpectedFrame {
                expected: FrameType::CallCtrl,
                got: ring_frame.frame_type,
            }));
        }
        let ring_pt =
            cipher.decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &ring_frame.payload)?;
        let (caller_name, offered_codecs) = match CallControl::decode(&ring_pt)? {
            CallControl::Ring {
                caller_name,
                codecs,
                ..
            } => (caller_name, codecs),
            other => {
                return Err(CallError::Protocol(format!(
                    "expected RING, got {:?}",
                    other
                )))
            }
        };

        let display_peer = if caller_name.trim().is_empty() {
            contact.name.clone()
        } else {
            caller_name
        };

        if !decide_accept(&display_peer) {
            let rej = CallControl::Reject {
                reason: "call declined".to_string(),
            }
            .encode()?;
            let rej_ct = cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &rej)?;
            let _ = write_frame(&mut ctrl, FrameType::CallCtrl, &rej_ct).await;
            let _ = ctrl.send.finish();
            return Err(CallError::CallRejected("declined locally".to_string()));
        }

        let (negotiated, accept_codec) = config.negotiate_incoming(offered_codecs.as_deref());
        let acc = CallControl::Accept {
            codec: accept_codec,
        }
        .encode()?;
        let acc_ct = cipher.encrypt_stream_payload(FrameType::CallCtrl.as_u8(), &acc)?;
        write_frame(&mut ctrl, FrameType::CallCtrl, &acc_ct).await?;

        Ok(Self::spawn_active(
            conn,
            ctrl,
            cipher,
            local_identity.identity_keypair(),
            peer_pk,
            display_peer,
            config,
            negotiated,
        ))
    }

    fn spawn_active(
        conn: TalkConnection,
        ctrl: QuicBiStream,
        cipher: SessionCipher,
        our_identity: IdentityKeypair,
        peer_pk: IdentityPublicKey,
        peer_name: String,
        config: CallConfig,
        negotiated_codec: NegotiatedCodec,
    ) -> Self {
        let QuicBiStream { send, mut recv } = ctrl;
        let jitter = JitterBuffer::new(config.jitter_target_frames, config.jitter_max_capacity);
        let codec: Box<dyn VoiceCodec> = match negotiated_codec.build_codec() {
            Ok(c) => c,
            Err(_) => Box::new(PassthroughCodec::default()),
        };
        let codec_name = codec.name();

        let inner = Arc::new(SessionInner {
            conn: conn.clone(),
            ctrl_send: Mutex::new(send),
            cipher: Mutex::new(cipher),
            our_identity,
            peer_pk,
            peer_name,
            jitter: Mutex::new(jitter),
            codec: Mutex::new(codec),
            codec_name,
            pending_rekey: Mutex::new(None),
            stream_voice_tx_seq: Mutex::new(0),
            muted: Mutex::new(false),
        });

        let (events_tx, events_rx) = mpsc::unbounded_channel();
        let mut tasks = Vec::with_capacity(4);
        let session_start = Instant::now();
        let last_rx_ms = Arc::new(AtomicU64::new(0));
        let hangup_emitted = Arc::new(AtomicBool::new(false));

        // Task 1: Reliable Control Bi-Stream Reader (`CALL_CTRL`, `CHAT_MSG`, `REKEY_*`, `VOICE_STREAM`, `PING`/`PONG`)
        let inner_ctrl = Arc::clone(&inner);
        let tx_ctrl = events_tx.clone();
        let last_rx_ctrl = Arc::clone(&last_rx_ms);
        let hangup_ctrl = Arc::clone(&hangup_emitted);
        tasks.push(tokio::spawn(async move {
            loop {
                let frame = match read_frame(&mut recv).await {
                    Ok(f) => {
                        last_rx_ctrl
                            .store(session_start.elapsed().as_millis() as u64, Ordering::Relaxed);
                        f
                    }
                    Err(WireError::CleanEof) => {
                        emit_hangup_once(&hangup_ctrl, &tx_ctrl, "peer closed stream".to_string());
                        break;
                    }
                    Err(e) => {
                        emit_hangup_once(
                            &hangup_ctrl,
                            &tx_ctrl,
                            format!("connection lost: {}", e),
                        );
                        break;
                    }
                };

                match frame.frame_type {
                    FrameType::CallCtrl => {
                        let pt = {
                            let mut cipher = inner_ctrl.cipher.lock().await;
                            cipher.decrypt_stream_payload(FrameType::CallCtrl.as_u8(), &frame.payload)
                        };
                        match pt.map_err(CallError::Crypto).and_then(|b| CallControl::decode(&b)) {
                            Ok(CallControl::Hangup) => {
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, "peer hung up".to_string());
                                break;
                            }
                            Ok(CallControl::Mute { muted }) => {
                                let _ = tx_ctrl.send(CallEvent::PeerMuted { muted });
                            }
                            Ok(CallControl::Reject { reason }) => {
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, reason);
                                break;
                            }
                            Ok(_) => {}
                            Err(e) => {
                                let _ = tx_ctrl.send(CallEvent::Error(e.to_string()));
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                break;
                            }
                        }
                    }
                    FrameType::ChatMsg => {
                        let pt = {
                            let mut cipher = inner_ctrl.cipher.lock().await;
                            cipher.decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &frame.payload)
                        };
                        match pt {
                            Ok(bytes) => {
                                if let Ok(env) = serde_json::from_slice::<ChatEnvelope>(&bytes) {
                                    let _ = tx_ctrl.send(CallEvent::ChatReceived {
                                        sender: inner_ctrl.peer_name.clone(),
                                        text: env.body,
                                        ts: env.ts,
                                    });
                                } else if let Ok(text) = String::from_utf8(bytes) {
                                    let _ = tx_ctrl.send(CallEvent::ChatReceived {
                                        sender: inner_ctrl.peer_name.clone(),
                                        text,
                                        ts: 0,
                                    });
                                } else {
                                    let _ = tx_ctrl
                                        .send(CallEvent::Error("invalid UTF-8 in CHAT_MSG".to_string()));
                                }
                            }
                            Err(e) => {
                                let _ = tx_ctrl.send(CallEvent::Error(e.to_string()));
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                break;
                            }
                        }
                    }
                    FrameType::RekeyInit => {
                        let res = async {
                            let init_msg = RekeyInitMessage::decode(&frame.payload)?;
                            let resp_msg = {
                                let mut cipher = inner_ctrl.cipher.lock().await;
                                cipher.respond_rekey(
                                    &inner_ctrl.our_identity,
                                    &inner_ctrl.peer_pk,
                                    &init_msg,
                                )?
                            };
                            let new_epoch = init_msg.next_epoch;
                            let mut send = inner_ctrl.ctrl_send.lock().await;
                            write_frame(&mut *send, FrameType::RekeyResp, &resp_msg.encode()).await?;
                            Ok::<u32, CallError>(new_epoch)
                        }
                        .await;

                        match res {
                            Ok(new_epoch) => {
                                let _ = tx_ctrl.send(CallEvent::Rekeyed { new_epoch });
                            }
                            Err(e) => {
                                let _ = tx_ctrl.send(CallEvent::Error(e.to_string()));
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                break;
                            }
                        }
                    }
                    FrameType::RekeyResp => {
                        let pending_item = {
                            let mut pending = inner_ctrl.pending_rekey.lock().await;
                            pending.take()
                        };
                        if let Some((state, waiter)) = pending_item {
                            match RekeyRespMessage::decode(&frame.payload) {
                                Ok(resp_msg) => {
                                    let new_epoch = resp_msg.next_epoch;
                                    let finish_res = {
                                        let mut cipher = inner_ctrl.cipher.lock().await;
                                        cipher.finish_rekey(state, &inner_ctrl.peer_pk, &resp_msg)
                                    };
                                    match finish_res {
                                        Ok(()) => {
                                            let _ = waiter.send(Ok(new_epoch));
                                            let _ = tx_ctrl.send(CallEvent::Rekeyed { new_epoch });
                                        }
                                        Err(e) => {
                                            let err_str = e.to_string();
                                            let _ = waiter.send(Err(CallError::Crypto(e)));
                                            let _ = tx_ctrl.send(CallEvent::Error(err_str));
                                            emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                            break;
                                        }
                                    }
                                }
                                Err(e) => {
                                    let err_str = e.to_string();
                                    let _ = waiter.send(Err(CallError::Crypto(e)));
                                    let _ = tx_ctrl.send(CallEvent::Error(err_str));
                                    emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                    break;
                                }
                            }
                        } else {
                            let _ = tx_ctrl.send(CallEvent::Error(
                                "unexpected REKEY_RESP with no pending rekey".to_string(),
                            ));
                        }
                    }
                    FrameType::VoiceStream => {
                        // Wire fallback: [seq: 8B BE][encrypted_stream_payload]
                        if frame.payload.len() < 8 {
                            let _ = tx_ctrl
                                .send(CallEvent::Error("VOICE_STREAM frame too short".to_string()));
                            break;
                        }
                        let mut seq_bytes = [0u8; 8];
                        seq_bytes.copy_from_slice(&frame.payload[..8]);
                        let seq = u64::from_be_bytes(seq_bytes);
                        let pt = {
                            let mut cipher = inner_ctrl.cipher.lock().await;
                            cipher.decrypt_stream_payload(
                                FrameType::VoiceStream.as_u8(),
                                &frame.payload[8..],
                            )
                        };
                        match pt {
                            Ok(voice_bytes) => {
                                let mut jb = inner_ctrl.jitter.lock().await;
                                jb.push(seq, voice_bytes);
                                let _ = tx_ctrl.send(CallEvent::VoiceFrameReceived { seq });
                            }
                            Err(e) => {
                                let _ = tx_ctrl.send(CallEvent::Error(e.to_string()));
                                emit_hangup_once(&hangup_ctrl, &tx_ctrl, "call stream closed".to_string());
                                break;
                            }
                        }
                    }
                    FrameType::Ping => {
                        let mut send = inner_ctrl.ctrl_send.lock().await;
                        let _ = write_frame(&mut *send, FrameType::Pong, &frame.payload).await;
                    }
                    FrameType::Pong
                    | FrameType::HsInit
                    | FrameType::HsResp
                    | FrameType::DirectText
                    | FrameType::FileStart
                    | FrameType::FileChunk
                    | FrameType::FileEnd
                    | FrameType::DirectAck
                    | FrameType::PairRequest
                    | FrameType::PairAck
                    | FrameType::PairAccepted => {}
                }
            }
        }));

        // Task 2: QUIC Unreliable Datagram Reader (`SessionCipher::decrypt_voice_datagram` -> `JitterBuffer`)
        let inner_dgram = Arc::clone(&inner);
        let tx_dgram = events_tx.clone();
        let last_rx_dgram = Arc::clone(&last_rx_ms);
        let hangup_dgram = Arc::clone(&hangup_emitted);
        tasks.push(tokio::spawn(async move {
            loop {
                let dgram = match inner_dgram.conn.recv_voice_datagram().await {
                    Ok(d) => d,
                    Err(_) => {
                        tokio::time::sleep(Duration::from_millis(150)).await;
                        emit_hangup_once(
                            &hangup_dgram,
                            &tx_dgram,
                            "connection closed".to_string(),
                        );
                        break;
                    }
                };
                if dgram.len() < VOICE_DATAGRAM_HEADER_LEN {
                    continue;
                }
                let mut sq = [0u8; 8];
                sq.copy_from_slice(&dgram[4..12]);
                let seq = u64::from_be_bytes(sq);

                let pt = {
                    let mut cipher = inner_dgram.cipher.lock().await;
                    cipher.decrypt_voice_datagram(&dgram)
                };
                if let Ok(voice_bytes) = pt {
                    last_rx_dgram
                        .store(session_start.elapsed().as_millis() as u64, Ordering::Relaxed);
                    let mut jb = inner_dgram.jitter.lock().await;
                    jb.push(seq, voice_bytes);
                    let _ = tx_dgram.send(CallEvent::VoiceFrameReceived { seq });
                }
            }
        }));

        // Task 3: Optional Periodic Mid-Call Rekey Timer
        if let Some(interval_dur) = config.rekey_interval {
            if !interval_dur.is_zero() {
                let inner_timer = Arc::clone(&inner);
                tasks.push(tokio::spawn(async move {
                    let mut ticker = tokio::time::interval(interval_dur);
                    ticker.tick().await;
                    loop {
                        ticker.tick().await;
                        if inner_timer.initiate_rekey().await.is_err() {
                            break;
                        }
                    }
                }));
            }
        }

        // Task 4: Active Call Ping Heartbeat & Liveness Monitor
        let inner_hb = Arc::clone(&inner);
        let tx_hb = events_tx.clone();
        let last_rx_hb = Arc::clone(&last_rx_ms);
        let hangup_hb = Arc::clone(&hangup_emitted);
        tasks.push(tokio::spawn(async move {
            let mut ticker = tokio::time::interval(CALL_HEARTBEAT_INTERVAL);
            ticker.tick().await;
            let mut ping_seq: u64 = 0;
            loop {
                ticker.tick().await;
                ping_seq = ping_seq.wrapping_add(1);
                let send_res = {
                    let mut send = inner_hb.ctrl_send.lock().await;
                    write_frame(&mut *send, FrameType::Ping, &ping_seq.to_be_bytes()).await
                };
                if send_res.is_err() {
                    emit_hangup_once(&hangup_hb, &tx_hb, "connection lost".to_string());
                    inner_hb
                        .conn
                        .connection()
                        .close(0u32.into(), b"connection lost");
                    break;
                }
                let now_ms = session_start.elapsed().as_millis() as u64;
                let last_ms = last_rx_hb.load(Ordering::Relaxed);
                if now_ms.saturating_sub(last_ms) >= CALL_LIVENESS_TIMEOUT.as_millis() as u64 {
                    emit_hangup_once(&hangup_hb, &tx_hb, "peer disconnected".to_string());
                    inner_hb
                        .conn
                        .connection()
                        .close(0u32.into(), b"heartbeat timeout");
                    break;
                }
            }
        }));

        Self {
            inner,
            events_rx: Mutex::new(events_rx),
            tasks,
        }
    }

    /// Returns the remote peer's display name / alias.
    pub fn peer_name(&self) -> &str {
        &self.inner.peer_name
    }

    /// Returns the negotiated active [`VoiceCodec`] identifier (e.g. `"opus-16k-20ms"` or `"pcm16-passthrough"`).
    pub fn codec_name(&self) -> &'static str {
        self.inner.codec_name
    }

    /// Inspects the active `iroh` QUIC route (`DIRECT` vs `RELAY` + RTT).
    pub fn route_status(&self) -> RouteStatus {
        self.inner.conn.route_status()
    }

    /// Returns `"DATAGRAM"` when RFC 9221 QUIC unreliable datagrams are active,
    /// or `"VOICE_STREAM"` when using reliable control-stream fallback.
    pub fn transport_mode(&self) -> &'static str {
        if self.inner.conn.max_datagram_size().is_some() {
            "DATAGRAM"
        } else {
            "VOICE_STREAM"
        }
    }

    /// Returns the current 24-bit cryptographic rekey epoch.
    pub async fn epoch(&self) -> u32 {
        self.inner.cipher.lock().await.epoch()
    }

    /// Sends an encrypted UTF-8 `CHAT_MSG` (supports Thai text).
    pub async fn send_chat(&self, text: &str) -> Result<(), CallError> {
        let env = ChatEnvelope::text(text);
        let json = serde_json::to_vec(&env).map_err(|e| CallError::Protocol(e.to_string()))?;
        self.inner
            .send_encrypted_frame(FrameType::ChatMsg, &json)
            .await
    }

    /// Encodes a 20 ms little-endian PCM16 byte slice (`640` bytes) via the active `VoiceCodec`
    /// and transmits it encrypted over the active voice transport.
    pub async fn send_voice_pcm_le(&self, pcm_le: &[u8]) -> Result<(), CallError> {
        if pcm_le.len() % 2 != 0 {
            return Err(CallError::Codec(CodecError::InvalidByteLength(
                pcm_le.len(),
            )));
        }
        let mut pcm = Vec::with_capacity(pcm_le.len() / 2);
        for chunk in pcm_le.chunks_exact(2) {
            pcm.push(i16::from_le_bytes([chunk[0], chunk[1]]));
        }
        self.send_voice_pcm(&pcm).await
    }

    /// Encodes a 20 ms PCM16 frame via the configured `VoiceCodec` and transmits it encrypted
    /// over QUIC Unreliable Datagrams (or `VOICE_STREAM` fallback if datagrams are disabled).
    pub async fn send_voice_pcm(&self, pcm: &[i16]) -> Result<(), CallError> {
        if *self.inner.muted.lock().await {
            return Ok(());
        }
        let encoded = {
            let mut codec = self.inner.codec.lock().await;
            codec.encode_frame(pcm)?
        };
        self.send_voice_encoded(&encoded).await
    }

    /// Encrypts and transmits an already-encoded 20 ms voice frame over QUIC Unreliable Datagrams
    /// (or `VOICE_STREAM` fallback when datagrams are unavailable).
    pub async fn send_voice_encoded(&self, encoded_frame: &[u8]) -> Result<(), CallError> {
        if *self.inner.muted.lock().await {
            return Ok(());
        }
        if self.inner.conn.max_datagram_size().is_some() {
            let dgram = {
                let mut cipher = self.inner.cipher.lock().await;
                cipher.encrypt_voice_datagram(encoded_frame)?
            };
            self.inner
                .conn
                .send_voice_datagram(Bytes::from(dgram))?;
        } else {
            let seq = {
                let mut s = self.inner.stream_voice_tx_seq.lock().await;
                let cur = *s;
                *s = cur.saturating_add(1);
                cur
            };
            let ct = {
                let mut cipher = self.inner.cipher.lock().await;
                cipher.encrypt_stream_payload(FrameType::VoiceStream.as_u8(), encoded_frame)?
            };
            let mut payload = Vec::with_capacity(8 + ct.len());
            payload.extend_from_slice(&seq.to_be_bytes());
            payload.extend_from_slice(&ct);
            let mut send = self.inner.ctrl_send.lock().await;
            write_frame(&mut *send, FrameType::VoiceStream, &payload).await?;
        }
        Ok(())
    }

    /// Pops the next sequence-ordered voice frame from the inbound [`JitterBuffer`].
    pub async fn pop_voice_frame(&self) -> JitterPop {
        self.inner.jitter.lock().await.pop_next()
    }

    /// Pops the next sequence-ordered voice frame from the inbound [`JitterBuffer`], decodes it
    /// (or invokes Opus/codec PLC on packet loss/corruption), and returns little-endian PCM16 bytes.
    pub async fn pop_voice_pcm_le(&self) -> Option<Vec<u8>> {
        let popped = self.inner.jitter.lock().await.pop_next();
        let samples = match popped {
            JitterPop::Frame(encoded) => {
                let mut codec = self.inner.codec.lock().await;
                match codec.decode_frame(&encoded) {
                    Ok(pcm) => pcm,
                    Err(_) => codec.decode_plc().ok()?,
                }
            }
            JitterPop::Missing => {
                let mut codec = self.inner.codec.lock().await;
                codec.decode_plc().ok()?
            }
            JitterPop::Buffering => return None,
        };
        let mut out = Vec::with_capacity(samples.len() * 2);
        for sample in samples {
            out.extend_from_slice(&sample.to_le_bytes());
        }
        Some(out)
    }

    /// Returns a snapshot of inbound [`JitterStats`].
    pub async fn jitter_stats(&self) -> JitterStats {
        self.inner.jitter.lock().await.stats()
    }

    /// Triggers an on-demand PQ-Hybrid mid-call rekey (`epoch -> epoch + 1`) and waits for
    /// `REKEY_RESP` confirmation from the peer.
    pub async fn trigger_rekey(&self) -> Result<u32, CallError> {
        self.inner.initiate_rekey().await
    }

    /// Updates local mute state and notifies the peer via encrypted `CallControl::Mute`.
    pub async fn set_muted(&self, muted: bool) -> Result<(), CallError> {
        *self.inner.muted.lock().await = muted;
        let payload = CallControl::Mute { muted }.encode()?;
        self.inner
            .send_encrypted_frame(FrameType::CallCtrl, &payload)
            .await
    }

    /// Sends encrypted `CallControl::Hangup` and cleanly finishes the outbound control stream.
    pub async fn hangup(&self) -> Result<(), CallError> {
        let payload = CallControl::Hangup.encode()?;
        let _ = self
            .inner
            .send_encrypted_frame(FrameType::CallCtrl, &payload)
            .await;
        {
            let mut send = self.inner.ctrl_send.lock().await;
            let _ = send.finish();
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
        self.inner.conn.connection().close(0u32.into(), b"hangup");
        Ok(())
    }

    /// Awaits the next asynchronous [`CallEvent`] from the session.
    pub async fn next_event(&mut self) -> Option<CallEvent> {
        self.recv_event().await
    }

    /// Awaits the next asynchronous [`CallEvent`] using shared `&self` access.
    pub async fn recv_event(&self) -> Option<CallEvent> {
        self.events_rx.lock().await.recv().await
    }
}

impl Drop for CallSession {
    fn drop(&mut self) {
        for handle in &self.tasks {
            handle.abort();
        }
    }
}

/// Runs an interactive terminal 1:1 chat + call loop on top of an established [`CallSession`].
pub async fn run_interactive_cli_session(mut session: CallSession) -> Result<(), CallError> {
    println!(
        "[call] Connected with '{}' | route={} | voice={}",
        session.peer_name(),
        session.route_status(),
        session.transport_mode()
    );
    println!("[call] Type a message to chat, or use /rekey, /mute, /unmute, /stats, /hangup");

    let (line_tx, mut line_rx) = mpsc::unbounded_channel::<Option<String>>();
    std::thread::spawn(move || {
        use std::io::BufRead;
        let stdin = std::io::stdin();
        for line in stdin.lock().lines() {
            match line {
                Ok(l) => {
                    if line_tx.send(Some(l)).is_err() {
                        break;
                    }
                }
                Err(_) => {
                    let _ = line_tx.send(None);
                    break;
                }
            }
        }
        let _ = line_tx.send(None);
    });

    let mut is_muted = false;
    loop {
        tokio::select! {
            ev = session.next_event() => {
                match ev {
                    Some(CallEvent::ChatReceived { sender, text, .. }) => {
                        println!("[{}] {}", sender, text);
                    }
                    Some(CallEvent::Rekeyed { new_epoch }) => {
                        println!("[rekey] PQ-Hybrid keys rotated -> epoch={}", new_epoch);
                    }
                    Some(CallEvent::PeerMuted { muted }) => {
                        println!("[call] {} is now {}", session.peer_name(), if muted { "MUTED" } else { "UNMUTED" });
                    }
                    Some(CallEvent::VoiceFrameReceived { .. }) => {
                        let _ = session.pop_voice_frame().await;
                    }
                    Some(CallEvent::Hangup { reason }) => {
                        println!("[call] Ended: {}", reason);
                        break;
                    }
                    Some(CallEvent::Error(err)) => {
                        eprintln!("[call] Session error: {}", err);
                        break;
                    }
                    None => break,
                }
            }
            line_opt = line_rx.recv() => {
                match line_opt {
                    Some(Some(raw_line)) => {
                        let line = raw_line.trim();
                        if line.is_empty() {
                            continue;
                        }
                        match line {
                            "/hangup" | "/quit" | "/exit" => {
                                session.hangup().await?;
                                println!("[call] Hung up.");
                                break;
                            }
                            "/rekey" => {
                                match session.trigger_rekey().await {
                                    Ok(ep) => println!("[rekey] Manual rotation complete -> epoch={}", ep),
                                    Err(e) => eprintln!("[rekey] Failed: {}", e),
                                }
                            }
                            "/mute" => {
                                is_muted = true;
                                session.set_muted(true).await?;
                                println!("[call] Microphone muted");
                            }
                            "/unmute" => {
                                is_muted = false;
                                session.set_muted(false).await?;
                                println!("[call] Microphone unmuted");
                            }
                            "/stats" => {
                                let ep = session.epoch().await;
                                let stats = session.jitter_stats().await;
                                println!(
                                    "[stats] route={} | epoch={} | muted={} | jitter={:?}",
                                    session.route_status(),
                                    ep,
                                    is_muted,
                                    stats
                                );
                            }
                            msg => {
                                session.send_chat(msg).await?;
                            }
                        }
                    }
                    Some(None) | None => {
                        session.hangup().await?;
                        break;
                    }
                }
            }
        }
    }

    Ok(())
}
