//! `p2pecho` — Post-Quantum Hybrid 1:1 Private Voice Call & Chat Core.
//!
//! Implements:
//! - [`pq_crypto`]: `Ed25519 + ML-DSA-65` (FIPS 204) hybrid identity signatures,
//!   `X25519 + ML-KEM-768` (FIPS 203) + 256-bit `PSK` hybrid key exchange,
//!   `AES-256-GCM` deterministic-nonce session cipher, 128-packet sliding replay window,
//!   and forward-secure mid-call rekeying with `zeroize`.
//! - [`wire`]: Length-prefixed binary framing (`[len: uint32 BE][type: uint8][payload]`)
//!   for reliable control streams.
//! - [`transport`]: Native `iroh` QUIC endpoint and connection wrapper supporting ALPN
//!   `p2pecho/1`, bidirectional control streams, and RFC 9221 unreliable voice datagrams.

#[cfg(feature = "android-jni")]
pub mod android_jni;
pub mod call;
pub mod chat_store;
pub mod engine;
pub mod jitter;
pub mod pairing;
pub mod pq_crypto;
pub mod storage;
pub mod transport;
pub mod wire;

pub use call::{
    run_interactive_cli_session, CallConfig, CallControl, CallError, CallEvent, CallSession,
    ChatEnvelope, DirectClientStream, IncomingSessionKind, PreparedDirectSession,
    PreparedIncomingCall, DEFAULT_REKEY_INTERVAL, MAX_EARLY_MEDIA_PCM_BYTES,
};
pub use chat_store::{
    append_record, append_record_with_key, clear_peer_history, clear_peer_history_with_key,
    delete_message, delete_message_with_key, list_pending_outbox, list_pending_outbox_with_key,
    load_history, load_history_with_key, migrate_all_chats_to_encrypted, prune_expired_messages,
    prune_expired_messages_with_key, reencrypt_all_chats, sanitize_filename, update_status,
    update_status_with_key, write_chat_records_encrypted, ChatRecord, CHAT_LINE_ENC_PREFIX,
};
pub use engine::{EngineEvent, TalkEngine};
pub use jitter::{
    CodecError, JitterBuffer, JitterPop, JitterStats, NegotiatedCodec, OpusVoiceCodec,
    PassthroughCodec, VoiceCodec, DEFAULT_FRAME_SAMPLES, DEFAULT_MAX_CAPACITY,
    DEFAULT_OPUS_BITRATE_BPS, DEFAULT_SAMPLE_RATE_HZ, DEFAULT_TARGET_DELAY_FRAMES,
};
pub use pairing::{
    compute_pair_sas, render_terminal_qr, PairingBundle, PairingError, PAIRING_PREFIX,
    PAIRING_VERSION,
};
pub use pq_crypto::{
    CryptoError, HybridSignature, IdentityKeypair, IdentityPublicKey, PqHandshakeInitiator,
    PqHandshakeResponder, RekeyInitMessage, RekeyInitiatorState, RekeyRespMessage, ReplayWindow,
    SessionCipher, VOICE_DATAGRAM_HEADER_LEN, VOICE_DATAGRAM_MAGIC,
};
pub use storage::{
    default_state_dir, ensure_state_dir, export_encrypted_backup, export_encrypted_backup_to_file,
    import_encrypted_backup, BackupSummary, ContactRecord, ContactStore, PendingPairRequest,
    PendingPairStore, StorageError, StoredIdentity, MAX_PENDING_PAIR_REQUESTS,
    PAIR_REQUEST_TTL_SECS,
};
pub use transport::{
    QuicBiStream, RouteKind, RouteStatus, TalkConnection, TalkEndpoint, TalkIncoming,
    TransportError, DEFAULT_QUIC_ACCEPT_TIMEOUT, P2PECHO_ALPN,
};
pub use wire::{
    clamp_pair_note, read_frame, write_frame, DirectAckPayload, DirectTextPayload,
    FileEndPayload, FileStartPayload, Frame, FrameType, PairAcceptedPayload, PairAckPayload,
    PairRequestPayload, WireError, FILE_CHUNK_SIZE, MAX_FRAME_BYTES, MAX_PAIR_NOTE_CHARS,
};
