//! `p2ptalk` — Post-Quantum Hybrid 1:1 Private Voice Call & Chat Core.
//!
//! Implements:
//! - [`pq_crypto`]: `Ed25519 + ML-DSA-65` (FIPS 204) hybrid identity signatures,
//!   `X25519 + ML-KEM-768` (FIPS 203) + 256-bit `PSK` hybrid key exchange,
//!   `AES-256-GCM` deterministic-nonce session cipher, 128-packet sliding replay window,
//!   and forward-secure mid-call rekeying with `zeroize`.
//! - [`wire`]: Length-prefixed binary framing (`[len: uint32 BE][type: uint8][payload]`)
//!   for reliable control streams.
//! - [`transport`]: Native `iroh` QUIC endpoint and connection wrapper supporting ALPN
//!   `p2ptalk/1`, bidirectional control streams, and RFC 9221 unreliable voice datagrams.

pub mod pq_crypto;
pub mod transport;
pub mod wire;

pub use pq_crypto::{
    CryptoError, HybridSignature, IdentityKeypair, IdentityPublicKey, PqHandshakeInitiator,
    PqHandshakeResponder, RekeyInitMessage, RekeyInitiatorState, RekeyRespMessage, ReplayWindow,
    SessionCipher, VOICE_DATAGRAM_HEADER_LEN, VOICE_DATAGRAM_MAGIC,
};
pub use transport::{
    QuicBiStream, TalkConnection, TalkEndpoint, TransportError, P2PTALK_ALPN,
};
pub use wire::{read_frame, write_frame, Frame, FrameType, WireError, MAX_FRAME_BYTES};
