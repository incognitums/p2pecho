//! Post-Quantum Hybrid E2EE Core (`docs/spec.md §3.2` & `§4.2`).
//!
//! Combines:
//! - Long-term hybrid authentication: `Ed25519` + `ML-DSA-65` (FIPS 204)
//! - Ephemeral hybrid key exchange: `X25519` + `ML-KEM-768` (FIPS 203) + 256-bit `PSK`
//! - Key derivation: `HKDF-SHA256` with domain separation and transcript binding
//! - Authenticated encryption: `AES-256-GCM` with deterministic 96-bit nonces
//! - Anti-replay: 128-packet sliding bitmap window (`ReplayWindow`)
//! - Forward secrecy: `zeroize` on ephemeral secrets & old epoch keys + mid-call `rekey()`

use aes_gcm::{
    aead::{Aead, Payload},
    Aes256Gcm, Key, KeyInit as AeadKeyInit, Nonce,
};
use ed25519_dalek::{
    Signature as EdSignature, Signer as EdSigner, SigningKey as EdSigningKey,
    Verifier as EdVerifier, VerifyingKey as EdVerifyingKey,
};
use hkdf::Hkdf;
use ml_dsa::{
    EncodedSignature as MlDsaEncodedSig, EncodedVerifyingKey as MlDsaEncodedVk, KeyExport as _,
    KeySizeUser as _, Keypair as _, MlDsa65, Signature as MlDsaSignature,
    SignatureEncoding as _, SigningKey as MlDsaSigningKey,
    VerifyingKey as MlDsaVerifyingKey,
};
use ml_kem::{
    kem::{Decapsulate, Encapsulate},
    Ciphertext as MlKemCiphertext, DecapsulationKey as MlKemDecapsulationKey,
    EncapsulationKey as MlKemEncapsulationKey, Kem as _, MlKem768,
};
use sha2::{Digest, Sha256};
use std::fmt;
use x25519_dalek::{EphemeralSecret as X25519EphemeralSecret, PublicKey as X25519PublicKey};
use zeroize::Zeroizing;

/// Wire protocol version for Phase 0 PQ-Hybrid handshake.
pub const PROTOCOL_VERSION: u8 = 1;

/// Magic byte identifying `p2ptalk` encrypted voice datagrams (`docs/spec.md §4.2`).
pub const VOICE_DATAGRAM_MAGIC: u8 = 0x54;

/// Length of the unencrypted authenticated header (`magic || epoch_be || seq_be`) on voice datagrams.
pub const VOICE_DATAGRAM_HEADER_LEN: usize = 12;

/// Maximum 24-bit epoch value (`0x00FF_FFFF`).
pub const MAX_EPOCH: u32 = 0x00FF_FFFF;

/// Direction byte in 96-bit AEAD nonce for Initiator -> Responder traffic.
pub const DIR_INITIATOR_TO_RESPONDER: u8 = 0x01;

/// Direction byte in 96-bit AEAD nonce for Responder -> Initiator traffic.
pub const DIR_RESPONDER_TO_INITIATOR: u8 = 0x02;

const HKDF_HANDSHAKE_SALT: &[u8] = b"p2ptalk-pq-v1";
const HKDF_REKEY_SALT: &[u8] = b"p2ptalk-rekey-v1";
const HS_INIT_SIG_DOMAIN: &[u8] = b"p2ptalk-hs-init-v1";
const REKEY_INIT_SIG_DOMAIN: &[u8] = b"p2ptalk-rekey-init-v1";

/// Cryptographic and protocol errors in `pq_crypto`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CryptoError {
    RngFailure,
    InvalidEncoding(&'static str),
    UnsupportedVersion(u8),
    PeerFingerprintMismatch,
    InvalidEd25519Signature,
    InvalidMlDsaSignature,
    KeyDerivationFailed,
    EncryptionFailed,
    DecryptionFailed,
    InvalidDatagramMagic(u8),
    DatagramTooShort,
    EpochMismatch { expected: u32, got: u32 },
    EpochOverflow,
    SequenceOverflow,
    SequenceMismatch { expected: u64, got: u64 },
    ReplayDuplicate { epoch: u32, seq: u64 },
    ReplayTooOld { epoch: u32, seq: u64, highest: u64 },
}

impl fmt::Display for CryptoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::RngFailure => write!(f, "OS CSPRNG failure"),
            Self::InvalidEncoding(ctx) => write!(f, "invalid cryptographic encoding: {}", ctx),
            Self::UnsupportedVersion(v) => write!(f, "unsupported protocol version: {}", v),
            Self::PeerFingerprintMismatch => {
                write!(f, "peer identity fingerprint does not match pinned fingerprint")
            }
            Self::InvalidEd25519Signature => write!(f, "Ed25519 signature verification failed"),
            Self::InvalidMlDsaSignature => write!(f, "ML-DSA-65 signature verification failed"),
            Self::KeyDerivationFailed => write!(f, "HKDF-SHA256 key derivation failed"),
            Self::EncryptionFailed => write!(f, "AES-256-GCM encryption failed"),
            Self::DecryptionFailed => write!(f, "AES-256-GCM decryption/authentication failed"),
            Self::InvalidDatagramMagic(m) => {
                write!(f, "invalid voice datagram magic byte: 0x{:02x}", m)
            }
            Self::DatagramTooShort => write!(f, "voice datagram shorter than header + tag"),
            Self::EpochMismatch { expected, got } => {
                write!(f, "epoch mismatch: expected {}, got {}", expected, got)
            }
            Self::EpochOverflow => write!(f, "24-bit rekey epoch overflow"),
            Self::SequenceOverflow => write!(f, "64-bit packet sequence counter overflow"),
            Self::SequenceMismatch { expected, got } => {
                write!(
                    f,
                    "stream sequence mismatch: expected {}, got {}",
                    expected, got
                )
            }
            Self::ReplayDuplicate { epoch, seq } => {
                write!(f, "replayed duplicate packet (epoch={}, seq={})", epoch, seq)
            }
            Self::ReplayTooOld {
                epoch,
                seq,
                highest,
            } => write!(
                f,
                "packet outside 128-packet replay window (epoch={}, seq={}, highest={})",
                epoch, seq, highest
            ),
        }
    }
}

impl std::error::Error for CryptoError {}

/// Hybrid public identity key (`Ed25519` + `ML-DSA-65`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IdentityPublicKey {
    pub ed25519: [u8; 32],
    pub ml_dsa_65: Vec<u8>,
}

impl IdentityPublicKey {
    /// Expected byte length of an encoded `IdentityPublicKey` (`32 + 1952 = 1984` bytes).
    pub fn encoded_len() -> usize {
        32 + MlDsaVerifyingKey::<MlDsa65>::key_size()
    }

    /// Computes the 256-bit identity fingerprint: `SHA-256(ed25519_pk || ml_dsa_65_pk)`.
    pub fn fingerprint(&self) -> [u8; 32] {
        let mut hasher = Sha256::new();
        hasher.update(self.ed25519);
        hasher.update(&self.ml_dsa_65);
        hasher.finalize().into()
    }

    /// Serializes as `ed25519_pk (32B) || ml_dsa_65_pk`.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(32 + self.ml_dsa_65.len());
        out.extend_from_slice(&self.ed25519);
        out.extend_from_slice(&self.ml_dsa_65);
        out
    }

    /// Parses an encoded `IdentityPublicKey` from bytes and validates both underlying keys.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, CryptoError> {
        let expected = Self::encoded_len();
        if bytes.len() != expected {
            return Err(CryptoError::InvalidEncoding("IdentityPublicKey length"));
        }
        let mut ed = [0u8; 32];
        ed.copy_from_slice(&bytes[..32]);
        EdVerifyingKey::from_bytes(&ed)
            .map_err(|_| CryptoError::InvalidEncoding("Ed25519 verifying key"))?;

        let ml_slice = &bytes[32..];
        let ml_arr = MlDsaEncodedVk::<MlDsa65>::try_from(ml_slice)
            .map_err(|_| CryptoError::InvalidEncoding("ML-DSA-65 verifying key"))?;
        let _vk = MlDsaVerifyingKey::<MlDsa65>::new(&ml_arr);

        Ok(Self {
            ed25519: ed,
            ml_dsa_65: ml_slice.to_vec(),
        })
    }
}

/// Hybrid digital signature (`Ed25519` + `ML-DSA-65`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HybridSignature {
    pub ed25519: [u8; 64],
    pub ml_dsa_65: Vec<u8>,
}

impl HybridSignature {
    /// Expected byte length of an encoded `HybridSignature` (`64 + 3309 = 3373` bytes).
    pub fn encoded_len() -> usize {
        64 + std::mem::size_of::<MlDsaEncodedSig<MlDsa65>>()
    }

    /// Serializes as `ed25519_sig (64B) || ml_dsa_65_sig`.
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(64 + self.ml_dsa_65.len());
        out.extend_from_slice(&self.ed25519);
        out.extend_from_slice(&self.ml_dsa_65);
        out
    }

    /// Parses an encoded `HybridSignature` from bytes.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, CryptoError> {
        let expected = Self::encoded_len();
        if bytes.len() != expected {
            return Err(CryptoError::InvalidEncoding("HybridSignature length"));
        }
        let mut ed = [0u8; 64];
        ed.copy_from_slice(&bytes[..64]);
        Ok(Self {
            ed25519: ed,
            ml_dsa_65: bytes[64..].to_vec(),
        })
    }
}

/// Long-term dual-algorithm identity keypair (`Ed25519` + `ML-DSA-65`).
pub struct IdentityKeypair {
    ed25519: EdSigningKey,
    ml_dsa_65: MlDsaSigningKey<MlDsa65>,
}

impl IdentityKeypair {
    /// Generates a fresh random hybrid identity keypair from the OS CSPRNG.
    pub fn generate() -> Result<Self, CryptoError> {
        let mut ed_seed = Zeroizing::new([0u8; 32]);
        getrandom::fill(&mut *ed_seed).map_err(|_| CryptoError::RngFailure)?;
        let ed25519 = EdSigningKey::from_bytes(&ed_seed);

        let mut ml_seed = Zeroizing::new([0u8; 32]);
        getrandom::fill(&mut *ml_seed).map_err(|_| CryptoError::RngFailure)?;
        let ml_arr = ml_dsa::Seed::from(*ml_seed);
        let ml_dsa_65 = MlDsaSigningKey::<MlDsa65>::from_seed(&ml_arr);

        Ok(Self { ed25519, ml_dsa_65 })
    }

    /// Deterministic construction from two 32-byte seeds (useful for reproducible tests).
    pub fn from_seeds(ed25519_seed: [u8; 32], ml_dsa_seed: [u8; 32]) -> Self {
        let ed25519 = EdSigningKey::from_bytes(&ed25519_seed);
        let ml_arr = ml_dsa::Seed::from(ml_dsa_seed);
        let ml_dsa_65 = MlDsaSigningKey::<MlDsa65>::from_seed(&ml_arr);
        Self { ed25519, ml_dsa_65 }
    }

    /// Returns the corresponding hybrid public key.
    pub fn public_key(&self) -> IdentityPublicKey {
        let ed_pk = self.ed25519.verifying_key().to_bytes();
        let ml_pk = self.ml_dsa_65.verifying_key().to_bytes();
        IdentityPublicKey {
            ed25519: ed_pk,
            ml_dsa_65: ml_pk.as_slice().to_vec(),
        }
    }

    /// Computes `SHA-256(ed25519_pk || ml_dsa_65_pk)`.
    pub fn fingerprint(&self) -> [u8; 32] {
        self.public_key().fingerprint()
    }

    /// Signs `transcript` with **both** `Ed25519` and `ML-DSA-65`.
    pub fn sign_transcript(&self, transcript: &[u8]) -> HybridSignature {
        let ed_sig: EdSignature = self.ed25519.sign(transcript);
        let ml_sig: MlDsaSignature<MlDsa65> = self.ml_dsa_65.sign(transcript);
        HybridSignature {
            ed25519: ed_sig.to_bytes(),
            ml_dsa_65: ml_sig.to_bytes().as_slice().to_vec(),
        }
    }

    /// Verifies **both** `Ed25519` and `ML-DSA-65` signatures over `transcript`.
    ///
    /// Rejects immediately if either signature is malformed or fails verification.
    pub fn verify_transcript(
        peer_pk: &IdentityPublicKey,
        transcript: &[u8],
        sig: &HybridSignature,
    ) -> Result<(), CryptoError> {
        let ed_vk = EdVerifyingKey::from_bytes(&peer_pk.ed25519)
            .map_err(|_| CryptoError::InvalidEncoding("Ed25519 verifying key"))?;
        let ed_sig = EdSignature::from_bytes(&sig.ed25519);
        ed_vk
            .verify(transcript, &ed_sig)
            .map_err(|_| CryptoError::InvalidEd25519Signature)?;

        let ml_vk_arr = MlDsaEncodedVk::<MlDsa65>::try_from(peer_pk.ml_dsa_65.as_slice())
            .map_err(|_| CryptoError::InvalidEncoding("ML-DSA-65 verifying key"))?;
        let ml_vk = MlDsaVerifyingKey::<MlDsa65>::new(&ml_vk_arr);

        let ml_sig_arr = MlDsaEncodedSig::<MlDsa65>::try_from(sig.ml_dsa_65.as_slice())
            .map_err(|_| CryptoError::InvalidMlDsaSignature)?;
        let ml_sig = MlDsaSignature::<MlDsa65>::decode(&ml_sig_arr)
            .ok_or(CryptoError::InvalidMlDsaSignature)?;
        ml_vk
            .verify(transcript, &ml_sig)
            .map_err(|_| CryptoError::InvalidMlDsaSignature)?;

        Ok(())
    }
}

/// Wire message for `0x01 HS_INIT` (Initiator -> Responder).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HsInitMessage {
    pub version: u8,
    pub ephemeral_x25519_pk: [u8; 32],
    pub ml_kem_768_ek: Vec<u8>,
    pub client_nonce: [u8; 16],
    pub identity_pk: IdentityPublicKey,
    pub signature: HybridSignature,
}

impl HsInitMessage {
    /// Serializes the unsigned body (`version || x25519_pk || ml_kem_ek || client_nonce || identity_pk`).
    pub fn body_bytes(&self) -> Vec<u8> {
        let id_bytes = self.identity_pk.to_bytes();
        let mut out =
            Vec::with_capacity(1 + 32 + self.ml_kem_768_ek.len() + 16 + id_bytes.len());
        out.push(self.version);
        out.extend_from_slice(&self.ephemeral_x25519_pk);
        out.extend_from_slice(&self.ml_kem_768_ek);
        out.extend_from_slice(&self.client_nonce);
        out.extend_from_slice(&id_bytes);
        out
    }

    /// Serializes the complete `HS_INIT` wire payload (`body_bytes || signature`).
    pub fn encode(&self) -> Vec<u8> {
        let mut out = self.body_bytes();
        out.extend_from_slice(&self.signature.to_bytes());
        out
    }

    /// Parses an `HS_INIT` wire payload.
    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let ek_len = MlKemEncapsulationKey::<MlKem768>::key_size();
        let id_len = IdentityPublicKey::encoded_len();
        let sig_len = HybridSignature::encoded_len();
        let total = 1 + 32 + ek_len + 16 + id_len + sig_len;
        if bytes.len() != total {
            return Err(CryptoError::InvalidEncoding("HS_INIT length"));
        }

        let version = bytes[0];
        if version != PROTOCOL_VERSION {
            return Err(CryptoError::UnsupportedVersion(version));
        }

        let mut ephemeral_x25519_pk = [0u8; 32];
        ephemeral_x25519_pk.copy_from_slice(&bytes[1..33]);

        let ek_start = 33;
        let ek_end = ek_start + ek_len;
        let ml_kem_768_ek = bytes[ek_start..ek_end].to_vec();

        let nonce_end = ek_end + 16;
        let mut client_nonce = [0u8; 16];
        client_nonce.copy_from_slice(&bytes[ek_end..nonce_end]);

        let id_end = nonce_end + id_len;
        let identity_pk = IdentityPublicKey::from_bytes(&bytes[nonce_end..id_end])?;
        let signature = HybridSignature::from_bytes(&bytes[id_end..])?;

        Ok(Self {
            version,
            ephemeral_x25519_pk,
            ml_kem_768_ek,
            client_nonce,
            identity_pk,
            signature,
        })
    }
}

/// Wire message for `0x02 HS_RESP` (Responder -> Initiator).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HsRespMessage {
    pub version: u8,
    pub ephemeral_x25519_pk: [u8; 32],
    pub ml_kem_768_ct: Vec<u8>,
    pub server_nonce: [u8; 16],
    pub identity_pk: IdentityPublicKey,
    pub signature: HybridSignature,
}

impl HsRespMessage {
    /// Serializes the unsigned body (`version || x25519_pk || ml_kem_ct || server_nonce || identity_pk`).
    pub fn body_without_sig(&self) -> Vec<u8> {
        let id_bytes = self.identity_pk.to_bytes();
        let mut out =
            Vec::with_capacity(1 + 32 + self.ml_kem_768_ct.len() + 16 + id_bytes.len());
        out.push(self.version);
        out.extend_from_slice(&self.ephemeral_x25519_pk);
        out.extend_from_slice(&self.ml_kem_768_ct);
        out.extend_from_slice(&self.server_nonce);
        out.extend_from_slice(&id_bytes);
        out
    }

    /// Serializes the complete `HS_RESP` wire payload (`body_without_sig || signature`).
    pub fn encode(&self) -> Vec<u8> {
        let mut out = self.body_without_sig();
        out.extend_from_slice(&self.signature.to_bytes());
        out
    }

    /// Parses an `HS_RESP` wire payload.
    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let ct_len = <MlKem768 as ml_kem::Kem>::CiphertextSize::USIZE;
        let id_len = IdentityPublicKey::encoded_len();
        let sig_len = HybridSignature::encoded_len();
        let total = 1 + 32 + ct_len + 16 + id_len + sig_len;
        if bytes.len() != total {
            return Err(CryptoError::InvalidEncoding("HS_RESP length"));
        }

        let version = bytes[0];
        if version != PROTOCOL_VERSION {
            return Err(CryptoError::UnsupportedVersion(version));
        }

        let mut ephemeral_x25519_pk = [0u8; 32];
        ephemeral_x25519_pk.copy_from_slice(&bytes[1..33]);

        let ct_start = 33;
        let ct_end = ct_start + ct_len;
        let ml_kem_768_ct = bytes[ct_start..ct_end].to_vec();

        let nonce_end = ct_end + 16;
        let mut server_nonce = [0u8; 16];
        server_nonce.copy_from_slice(&bytes[ct_end..nonce_end]);

        let id_end = nonce_end + id_len;
        let identity_pk = IdentityPublicKey::from_bytes(&bytes[nonce_end..id_end])?;
        let signature = HybridSignature::from_bytes(&bytes[id_end..])?;

        Ok(Self {
            version,
            ephemeral_x25519_pk,
            ml_kem_768_ct,
            server_nonce,
            identity_pk,
            signature,
        })
    }
}

use ml_kem::array::typenum::Unsigned as _;

fn compute_init_digest(init_body: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(HS_INIT_SIG_DOMAIN);
    hasher.update(init_body);
    hasher.finalize().into()
}

/// Computes `transcript_hash = SHA-256(HS_INIT_body || HS_RESP_body_without_sig)`.
pub fn compute_handshake_transcript_hash(
    init_body: &[u8],
    resp_body_without_sig: &[u8],
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(init_body);
    hasher.update(resp_body_without_sig);
    hasher.finalize().into()
}

fn derive_initial_session_keys(
    x25519_ss: &[u8; 32],
    ml_kem_ss: &[u8; 32],
    psk: &[u8; 32],
    transcript_hash: &[u8; 32],
) -> Result<(Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>), CryptoError> {
    let mut ikm = Zeroizing::new([0u8; 96]);
    ikm[..32].copy_from_slice(x25519_ss);
    ikm[32..64].copy_from_slice(ml_kem_ss);
    ikm[64..96].copy_from_slice(psk);

    let hk = Hkdf::<Sha256>::new(Some(HKDF_HANDSHAKE_SALT), &*ikm);
    let mut master_secret = Zeroizing::new([0u8; 32]);
    hk.expand(transcript_hash, &mut *master_secret)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;

    let hk_dir = Hkdf::<Sha256>::from_prk(&*master_secret)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;
    let mut key_i_to_r = Zeroizing::new([0u8; 32]);
    let mut key_r_to_i = Zeroizing::new([0u8; 32]);
    hk_dir
        .expand(b"dir-i->r", &mut *key_i_to_r)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;
    hk_dir
        .expand(b"dir-r->i", &mut *key_r_to_i)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;

    Ok((master_secret, key_i_to_r, key_r_to_i))
}

/// Initiator state for the PQ-Hybrid Handshake (`X25519 + ML-KEM-768 + PSK` + `Ed25519 + ML-DSA-65`).
pub struct PqHandshakeInitiator {
    identity: IdentityKeypair,
    expected_peer_fingerprint: [u8; 32],
    psk: Zeroizing<[u8; 32]>,
    ephemeral_x25519: X25519EphemeralSecret,
    ephemeral_ml_kem_dk: MlKemDecapsulationKey<MlKem768>,
    init_msg: HsInitMessage,
}

impl PqHandshakeInitiator {
    /// Starts a new PQ-Hybrid handshake as Initiator and constructs `HsInitMessage`.
    pub fn new(
        identity: IdentityKeypair,
        expected_peer_fingerprint: [u8; 32],
        psk: [u8; 32],
    ) -> Result<Self, CryptoError> {
        let ephemeral_x25519 = X25519EphemeralSecret::random();
        let x25519_pk = X25519PublicKey::from(&ephemeral_x25519).to_bytes();

        let (ephemeral_ml_kem_dk, ml_kem_ek) = MlKem768::generate_keypair();
        let ml_kem_768_ek = ml_kem_ek.to_bytes().as_slice().to_vec();

        let mut client_nonce = [0u8; 16];
        getrandom::fill(&mut client_nonce).map_err(|_| CryptoError::RngFailure)?;

        let identity_pk = identity.public_key();
        let mut init_msg = HsInitMessage {
            version: PROTOCOL_VERSION,
            ephemeral_x25519_pk: x25519_pk,
            ml_kem_768_ek,
            client_nonce,
            identity_pk,
            signature: HybridSignature {
                ed25519: [0u8; 64],
                ml_dsa_65: Vec::new(),
            },
        };

        let init_digest = compute_init_digest(&init_msg.body_bytes());
        init_msg.signature = identity.sign_transcript(&init_digest);

        Ok(Self {
            identity,
            expected_peer_fingerprint,
            psk: Zeroizing::new(psk),
            ephemeral_x25519,
            ephemeral_ml_kem_dk,
            init_msg,
        })
    }

    /// Returns a reference to the `HS_INIT` message to transmit on the control stream.
    pub fn init_message(&self) -> &HsInitMessage {
        &self.init_msg
    }

    /// Completes the handshake upon receiving `HS_RESP`, verifying peer fingerprint and dual
    /// signatures over `transcript_hash = SHA-256(HS_INIT_body || HS_RESP_body_without_sig)`,
    /// deriving directional traffic keys, and zeroizing all ephemeral secrets.
    pub fn finish(self, resp: &HsRespMessage) -> Result<SessionCipher, CryptoError> {
        let Self {
            identity,
            expected_peer_fingerprint,
            psk,
            ephemeral_x25519,
            ephemeral_ml_kem_dk,
            init_msg,
        } = self;

        if resp.version != PROTOCOL_VERSION {
            return Err(CryptoError::UnsupportedVersion(resp.version));
        }
        if resp.identity_pk.fingerprint() != expected_peer_fingerprint {
            return Err(CryptoError::PeerFingerprintMismatch);
        }

        let init_body = init_msg.body_bytes();
        let resp_body = resp.body_without_sig();
        let transcript_hash = compute_handshake_transcript_hash(&init_body, &resp_body);

        // Verify Responder's dual signature over transcript_hash.
        IdentityKeypair::verify_transcript(&resp.identity_pk, &transcript_hash, &resp.signature)?;

        // Sign transcript_hash locally with Initiator's identity keypair per spec §3.2.
        let _initiator_transcript_sig = identity.sign_transcript(&transcript_hash);

        // X25519 ECDH (consumes and zeroizes ephemeral_x25519).
        let peer_x25519 = X25519PublicKey::from(resp.ephemeral_x25519_pk);
        let x25519_shared = ephemeral_x25519.diffie_hellman(&peer_x25519);
        let x25519_ss = Zeroizing::new(x25519_shared.to_bytes());

        // ML-KEM-768 decapsulation (then drops & zeroizes ephemeral_ml_kem_dk).
        let ct_arr = MlKemCiphertext::<MlKem768>::try_from(resp.ml_kem_768_ct.as_slice())
            .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 ciphertext"))?;
        let ml_kem_shared = ephemeral_ml_kem_dk.decapsulate(&ct_arr);
        let mut ml_kem_ss = Zeroizing::new([0u8; 32]);
        ml_kem_ss.copy_from_slice(ml_kem_shared.as_slice());
        drop(ephemeral_ml_kem_dk);

        let (master_secret, key_i_to_r, key_r_to_i) =
            derive_initial_session_keys(&x25519_ss, &ml_kem_ss, &psk, &transcript_hash)?;

        SessionCipher::new(
            master_secret,
            key_i_to_r,
            key_r_to_i,
            DIR_INITIATOR_TO_RESPONDER,
            DIR_RESPONDER_TO_INITIATOR,
            0,
        )
    }
}

/// Responder handler for the PQ-Hybrid Handshake.
pub struct PqHandshakeResponder {
    identity: IdentityKeypair,
    expected_peer_fingerprint: [u8; 32],
    psk: Zeroizing<[u8; 32]>,
}

impl PqHandshakeResponder {
    /// Creates a new PQ-Hybrid handshake Responder.
    pub fn new(
        identity: IdentityKeypair,
        expected_peer_fingerprint: [u8; 32],
        psk: [u8; 32],
    ) -> Self {
        Self {
            identity,
            expected_peer_fingerprint,
            psk: Zeroizing::new(psk),
        }
    }

    /// Processes an incoming `HS_INIT`, verifies the peer's fingerprint and dual signature,
    /// performs ephemeral `X25519` + `ML-KEM-768` encapsulation, signs `transcript_hash`,
    /// and returns `(HsRespMessage, SessionCipher)`.
    pub fn respond(
        self,
        init: &HsInitMessage,
    ) -> Result<(HsRespMessage, SessionCipher), CryptoError> {
        let Self {
            identity,
            expected_peer_fingerprint,
            psk,
        } = self;

        if init.version != PROTOCOL_VERSION {
            return Err(CryptoError::UnsupportedVersion(init.version));
        }
        if init.identity_pk.fingerprint() != expected_peer_fingerprint {
            return Err(CryptoError::PeerFingerprintMismatch);
        }

        let init_body = init.body_bytes();
        let init_digest = compute_init_digest(&init_body);
        IdentityKeypair::verify_transcript(&init.identity_pk, &init_digest, &init.signature)?;

        // Validate & decode Initiator's ML-KEM-768 encapsulation key.
        let ek_key = ml_kem::Key::<MlKemEncapsulationKey<MlKem768>>::try_from(
            init.ml_kem_768_ek.as_slice(),
        )
        .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 encapsulation key"))?;
        let peer_ml_kem_ek = MlKemEncapsulationKey::<MlKem768>::new(&ek_key)
            .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 encapsulation key validation"))?;

        // Ephemeral X25519 ECDH (consumes and zeroizes ephemeral_x25519).
        let ephemeral_x25519 = X25519EphemeralSecret::random();
        let our_x25519_pk = X25519PublicKey::from(&ephemeral_x25519).to_bytes();
        let peer_x25519 = X25519PublicKey::from(init.ephemeral_x25519_pk);
        let x25519_shared = ephemeral_x25519.diffie_hellman(&peer_x25519);
        let x25519_ss = Zeroizing::new(x25519_shared.to_bytes());

        // Ephemeral ML-KEM-768 encapsulation.
        let (ml_kem_ct, ml_kem_shared) = peer_ml_kem_ek.encapsulate();
        let mut ml_kem_ss = Zeroizing::new([0u8; 32]);
        ml_kem_ss.copy_from_slice(ml_kem_shared.as_slice());

        let mut server_nonce = [0u8; 16];
        getrandom::fill(&mut server_nonce).map_err(|_| CryptoError::RngFailure)?;

        let mut resp_msg = HsRespMessage {
            version: PROTOCOL_VERSION,
            ephemeral_x25519_pk: our_x25519_pk,
            ml_kem_768_ct: ml_kem_ct.as_slice().to_vec(),
            server_nonce,
            identity_pk: identity.public_key(),
            signature: HybridSignature {
                ed25519: [0u8; 64],
                ml_dsa_65: Vec::new(),
            },
        };

        let resp_body = resp_msg.body_without_sig();
        let transcript_hash = compute_handshake_transcript_hash(&init_body, &resp_body);
        resp_msg.signature = identity.sign_transcript(&transcript_hash);

        let (master_secret, key_i_to_r, key_r_to_i) =
            derive_initial_session_keys(&x25519_ss, &ml_kem_ss, &psk, &transcript_hash)?;

        let cipher = SessionCipher::new(
            master_secret,
            key_r_to_i,
            key_i_to_r,
            DIR_RESPONDER_TO_INITIATOR,
            DIR_INITIATOR_TO_RESPONDER,
            0,
        )?;

        Ok((resp_msg, cipher))
    }
}

/// 128-packet sliding bitmap anti-replay window (`docs/spec.md §3.2`).
#[derive(Clone, Debug)]
pub struct ReplayWindow {
    epoch: u32,
    highest_seq: Option<u64>,
    bitmap: u128,
}

impl ReplayWindow {
    /// Creates a fresh replay window bound to `epoch`.
    pub fn new(epoch: u32) -> Self {
        Self {
            epoch,
            highest_seq: None,
            bitmap: 0,
        }
    }

    /// Resets the replay window to a new `epoch` (used upon rekey).
    pub fn reset_epoch(&mut self, new_epoch: u32) {
        self.epoch = new_epoch;
        self.highest_seq = None;
        self.bitmap = 0;
    }

    /// Returns the active epoch tracked by this replay window.
    pub fn epoch(&self) -> u32 {
        self.epoch
    }

    /// Checks whether `(epoch, seq)` is eligible without mutating window state.
    pub fn check(&self, epoch: u32, seq: u64) -> Result<(), CryptoError> {
        if epoch != self.epoch {
            return Err(CryptoError::EpochMismatch {
                expected: self.epoch,
                got: epoch,
            });
        }
        let Some(highest) = self.highest_seq else {
            return Ok(());
        };
        if seq > highest {
            return Ok(());
        }
        let diff = highest - seq;
        if diff >= 128 {
            return Err(CryptoError::ReplayTooOld {
                epoch,
                seq,
                highest,
            });
        }
        if ((self.bitmap >> diff) & 1) != 0 {
            return Err(CryptoError::ReplayDuplicate { epoch, seq });
        }
        Ok(())
    }

    /// Records `(epoch, seq)` as seen after AEAD authentication succeeds.
    pub fn commit(&mut self, epoch: u32, seq: u64) -> Result<(), CryptoError> {
        self.check(epoch, seq)?;
        match self.highest_seq {
            None => {
                self.highest_seq = Some(seq);
                self.bitmap = 1;
            }
            Some(highest) if seq > highest => {
                let shift = seq - highest;
                if shift >= 128 {
                    self.bitmap = 1;
                } else {
                    self.bitmap = (self.bitmap << shift) | 1;
                }
                self.highest_seq = Some(seq);
            }
            Some(highest) => {
                let diff = highest - seq;
                self.bitmap |= 1u128 << diff;
            }
        }
        Ok(())
    }

    /// Convenience helper combining `check` and `commit`.
    pub fn check_and_commit(&mut self, epoch: u32, seq: u64) -> Result<(), CryptoError> {
        self.commit(epoch, seq)
    }
}

/// Wire message for `0x05 REKEY_INIT` (mid-call key rotation initiation).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RekeyInitMessage {
    pub next_epoch: u32,
    pub ephemeral_x25519_pk: [u8; 32],
    pub ml_kem_768_ek: Vec<u8>,
    pub nonce: [u8; 16],
    pub signature: HybridSignature,
}

impl RekeyInitMessage {
    /// Unsigned body (`next_epoch_be: 3B || x25519_pk: 32B || ml_kem_ek || nonce: 16B`).
    pub fn body_bytes(&self) -> Vec<u8> {
        let ep = self.next_epoch.to_be_bytes();
        let mut out = Vec::with_capacity(3 + 32 + self.ml_kem_768_ek.len() + 16);
        out.extend_from_slice(&ep[1..4]);
        out.extend_from_slice(&self.ephemeral_x25519_pk);
        out.extend_from_slice(&self.ml_kem_768_ek);
        out.extend_from_slice(&self.nonce);
        out
    }

    /// Encodes `REKEY_INIT` wire payload.
    pub fn encode(&self) -> Vec<u8> {
        let mut out = self.body_bytes();
        out.extend_from_slice(&self.signature.to_bytes());
        out
    }

    /// Decodes `REKEY_INIT` wire payload.
    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let ek_len = MlKemEncapsulationKey::<MlKem768>::key_size();
        let sig_len = HybridSignature::encoded_len();
        let total = 3 + 32 + ek_len + 16 + sig_len;
        if bytes.len() != total {
            return Err(CryptoError::InvalidEncoding("REKEY_INIT length"));
        }
        let next_epoch = u32::from_be_bytes([0, bytes[0], bytes[1], bytes[2]]);
        let mut ephemeral_x25519_pk = [0u8; 32];
        ephemeral_x25519_pk.copy_from_slice(&bytes[3..35]);
        let ek_end = 35 + ek_len;
        let ml_kem_768_ek = bytes[35..ek_end].to_vec();
        let nonce_end = ek_end + 16;
        let mut nonce = [0u8; 16];
        nonce.copy_from_slice(&bytes[ek_end..nonce_end]);
        let signature = HybridSignature::from_bytes(&bytes[nonce_end..])?;

        Ok(Self {
            next_epoch,
            ephemeral_x25519_pk,
            ml_kem_768_ek,
            nonce,
            signature,
        })
    }
}

/// Wire message for `0x06 REKEY_RESP` (mid-call key rotation response).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RekeyRespMessage {
    pub next_epoch: u32,
    pub ephemeral_x25519_pk: [u8; 32],
    pub ml_kem_768_ct: Vec<u8>,
    pub nonce: [u8; 16],
    pub signature: HybridSignature,
}

impl RekeyRespMessage {
    /// Unsigned body (`next_epoch_be: 3B || x25519_pk: 32B || ml_kem_ct || nonce: 16B`).
    pub fn body_without_sig(&self) -> Vec<u8> {
        let ep = self.next_epoch.to_be_bytes();
        let mut out = Vec::with_capacity(3 + 32 + self.ml_kem_768_ct.len() + 16);
        out.extend_from_slice(&ep[1..4]);
        out.extend_from_slice(&self.ephemeral_x25519_pk);
        out.extend_from_slice(&self.ml_kem_768_ct);
        out.extend_from_slice(&self.nonce);
        out
    }

    /// Encodes `REKEY_RESP` wire payload.
    pub fn encode(&self) -> Vec<u8> {
        let mut out = self.body_without_sig();
        out.extend_from_slice(&self.signature.to_bytes());
        out
    }

    /// Decodes `REKEY_RESP` wire payload.
    pub fn decode(bytes: &[u8]) -> Result<Self, CryptoError> {
        let ct_len = <MlKem768 as ml_kem::Kem>::CiphertextSize::USIZE;
        let sig_len = HybridSignature::encoded_len();
        let total = 3 + 32 + ct_len + 16 + sig_len;
        if bytes.len() != total {
            return Err(CryptoError::InvalidEncoding("REKEY_RESP length"));
        }
        let next_epoch = u32::from_be_bytes([0, bytes[0], bytes[1], bytes[2]]);
        let mut ephemeral_x25519_pk = [0u8; 32];
        ephemeral_x25519_pk.copy_from_slice(&bytes[3..35]);
        let ct_end = 35 + ct_len;
        let ml_kem_768_ct = bytes[35..ct_end].to_vec();
        let nonce_end = ct_end + 16;
        let mut nonce = [0u8; 16];
        nonce.copy_from_slice(&bytes[ct_end..nonce_end]);
        let signature = HybridSignature::from_bytes(&bytes[nonce_end..])?;

        Ok(Self {
            next_epoch,
            ephemeral_x25519_pk,
            ml_kem_768_ct,
            nonce,
            signature,
        })
    }
}

/// Ephemeral initiator state held while awaiting `REKEY_RESP`.
pub struct RekeyInitiatorState {
    next_epoch: u32,
    ephemeral_x25519: X25519EphemeralSecret,
    ephemeral_ml_kem_dk: MlKemDecapsulationKey<MlKem768>,
    init_msg: RekeyInitMessage,
}

fn compute_rekey_init_digest(body: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(REKEY_INIT_SIG_DOMAIN);
    hasher.update(body);
    hasher.finalize().into()
}

fn compute_rekey_transcript_hash(
    next_epoch: u32,
    init_body: &[u8],
    resp_body: &[u8],
) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(&next_epoch.to_be_bytes()[1..4]);
    hasher.update(init_body);
    hasher.update(resp_body);
    hasher.finalize().into()
}

fn derive_rekey_session_keys(
    x25519_ss: &[u8; 32],
    ml_kem_ss: &[u8; 32],
    prev_master_secret: &[u8; 32],
    next_epoch: u32,
    rekey_transcript_hash: &[u8; 32],
) -> Result<(Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>, Zeroizing<[u8; 32]>), CryptoError> {
    let mut ikm = Zeroizing::new([0u8; 96]);
    ikm[..32].copy_from_slice(x25519_ss);
    ikm[32..64].copy_from_slice(ml_kem_ss);
    ikm[64..96].copy_from_slice(prev_master_secret);

    let mut info = Vec::with_capacity(3 + 32);
    info.extend_from_slice(&next_epoch.to_be_bytes()[1..4]);
    info.extend_from_slice(rekey_transcript_hash);

    let hk = Hkdf::<Sha256>::new(Some(HKDF_REKEY_SALT), &*ikm);
    let mut new_master = Zeroizing::new([0u8; 32]);
    hk.expand(&info, &mut *new_master)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;

    let hk_dir =
        Hkdf::<Sha256>::from_prk(&*new_master).map_err(|_| CryptoError::KeyDerivationFailed)?;
    let mut key_i_to_r = Zeroizing::new([0u8; 32]);
    let mut key_r_to_i = Zeroizing::new([0u8; 32]);
    hk_dir
        .expand(b"dir-i->r", &mut *key_i_to_r)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;
    hk_dir
        .expand(b"dir-r->i", &mut *key_r_to_i)
        .map_err(|_| CryptoError::KeyDerivationFailed)?;

    Ok((new_master, key_i_to_r, key_r_to_i))
}

/// Authenticated `AES-256-GCM` session cipher with deterministic nonces, replay protection,
/// and forward-secure `rekey()` rotation.
pub struct SessionCipher {
    master_secret: Zeroizing<[u8; 32]>,
    tx_key: Zeroizing<[u8; 32]>,
    rx_key: Zeroizing<[u8; 32]>,
    tx_cipher: Aes256Gcm,
    rx_cipher: Aes256Gcm,
    tx_direction: u8,
    rx_direction: u8,
    epoch: u32,
    tx_stream_seq: u64,
    tx_datagram_seq: u64,
    rx_stream_seq: u64,
    replay_window: ReplayWindow,
}

impl fmt::Debug for SessionCipher {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SessionCipher")
            .field("epoch", &self.epoch)
            .field("tx_direction", &self.tx_direction)
            .field("rx_direction", &self.rx_direction)
            .field("tx_stream_seq", &self.tx_stream_seq)
            .field("tx_datagram_seq", &self.tx_datagram_seq)
            .field("rx_stream_seq", &self.rx_stream_seq)
            .field("keys", &"[REDACTED]")
            .finish()
    }
}

impl SessionCipher {
    fn new(
        master_secret: Zeroizing<[u8; 32]>,
        tx_key: Zeroizing<[u8; 32]>,
        rx_key: Zeroizing<[u8; 32]>,
        tx_direction: u8,
        rx_direction: u8,
        epoch: u32,
    ) -> Result<Self, CryptoError> {
        if epoch > MAX_EPOCH {
            return Err(CryptoError::EpochOverflow);
        }
        let tx_k = Key::<Aes256Gcm>::try_from(tx_key.as_slice())
            .map_err(|_| CryptoError::KeyDerivationFailed)?;
        let rx_k = Key::<Aes256Gcm>::try_from(rx_key.as_slice())
            .map_err(|_| CryptoError::KeyDerivationFailed)?;
        Ok(Self {
            master_secret,
            tx_key,
            rx_key,
            tx_cipher: Aes256Gcm::new(&tx_k),
            rx_cipher: Aes256Gcm::new(&rx_k),
            tx_direction,
            rx_direction,
            epoch,
            tx_stream_seq: 0,
            tx_datagram_seq: 0,
            rx_stream_seq: 0,
            replay_window: ReplayWindow::new(epoch),
        })
    }

    /// Returns the current 24-bit rekey epoch.
    pub fn epoch(&self) -> u32 {
        self.epoch
    }

    /// Returns the next outbound control-stream sequence number.
    pub fn tx_seq(&self) -> u64 {
        self.tx_stream_seq
    }

    /// Returns the next outbound voice-datagram sequence number.
    pub fn tx_datagram_seq(&self) -> u64 {
        self.tx_datagram_seq
    }

    /// Builds a deterministic 96-bit (`12B`) nonce: `[direction: 1B][epoch_be: 3B][seq_be: 8B]`.
    pub fn build_nonce(direction: u8, epoch: u32, seq: u64) -> Result<[u8; 12], CryptoError> {
        if epoch > MAX_EPOCH {
            return Err(CryptoError::EpochOverflow);
        }
        let ep = epoch.to_be_bytes();
        let sq = seq.to_be_bytes();
        let mut nonce = [0u8; 12];
        nonce[0] = direction;
        nonce[1..4].copy_from_slice(&ep[1..4]);
        nonce[4..12].copy_from_slice(&sq);
        Ok(nonce)
    }

    fn next_tx_stream_nonce(&mut self) -> Result<(u32, u64, [u8; 12]), CryptoError> {
        if self.tx_stream_seq == u64::MAX {
            return Err(CryptoError::SequenceOverflow);
        }
        let seq = self.tx_stream_seq;
        let epoch = self.epoch;
        let nonce = Self::build_nonce(self.tx_direction, epoch, seq)?;
        self.tx_stream_seq += 1;
        Ok((epoch, seq, nonce))
    }

    fn next_tx_datagram_nonce(&mut self) -> Result<(u32, u64, [u8; 12]), CryptoError> {
        if self.tx_datagram_seq == u64::MAX {
            return Err(CryptoError::SequenceOverflow);
        }
        let seq = self.tx_datagram_seq;
        let epoch = self.epoch;
        // Separate domain bit (0x80) ensures datagram nonces never collide with stream nonces.
        let nonce = Self::build_nonce(self.tx_direction | 0x80, epoch, seq)?;
        self.tx_datagram_seq += 1;
        Ok((epoch, seq, nonce))
    }

    /// Encrypts a control-stream payload (e.g. `CHAT_MSG`, `CALL_CTRL`, `VOICE_STREAM`)
    /// into `[epoch: 3B BE][seq: 8B BE][ciphertext + 16B tag]` using `frame_type || epoch || seq` as AAD.
    pub fn encrypt_stream_payload(
        &mut self,
        frame_type_byte: u8,
        plaintext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        let (epoch, seq, nonce_bytes) = self.next_tx_stream_nonce()?;
        let ep = epoch.to_be_bytes();
        let sq = seq.to_be_bytes();

        let mut aad = [0u8; 12];
        aad[0] = frame_type_byte;
        aad[1..4].copy_from_slice(&ep[1..4]);
        aad[4..12].copy_from_slice(&sq);

        let nonce = Nonce::try_from(nonce_bytes.as_slice())
            .map_err(|_| CryptoError::EncryptionFailed)?;
        let ct = self
            .tx_cipher
            .encrypt(
                &nonce,
                Payload {
                    msg: plaintext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::EncryptionFailed)?;

        let mut out = Vec::with_capacity(11 + ct.len());
        out.extend_from_slice(&ep[1..4]);
        out.extend_from_slice(&sq);
        out.extend_from_slice(&ct);
        Ok(out)
    }

    /// Decrypts a control-stream payload `[epoch: 3B BE][seq: 8B BE][ciphertext + 16B tag]`,
    /// enforcing current `epoch` and strictly monotonic `rx_stream_seq`.
    pub fn decrypt_stream_payload(
        &mut self,
        frame_type_byte: u8,
        packet: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        if packet.len() < 11 + 16 {
            return Err(CryptoError::DecryptionFailed);
        }
        let epoch = u32::from_be_bytes([0, packet[0], packet[1], packet[2]]);
        if epoch != self.epoch {
            return Err(CryptoError::EpochMismatch {
                expected: self.epoch,
                got: epoch,
            });
        }
        let mut sq = [0u8; 8];
        sq.copy_from_slice(&packet[3..11]);
        let seq = u64::from_be_bytes(sq);
        if seq != self.rx_stream_seq {
            return Err(CryptoError::SequenceMismatch {
                expected: self.rx_stream_seq,
                got: seq,
            });
        }

        let mut aad = [0u8; 12];
        aad[0] = frame_type_byte;
        aad[1..4].copy_from_slice(&packet[0..3]);
        aad[4..12].copy_from_slice(&packet[3..11]);

        let nonce_bytes = Self::build_nonce(self.rx_direction, epoch, seq)?;
        let nonce = Nonce::try_from(nonce_bytes.as_slice())
            .map_err(|_| CryptoError::DecryptionFailed)?;
        let pt = self
            .rx_cipher
            .decrypt(
                &nonce,
                Payload {
                    msg: &packet[11..],
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::DecryptionFailed)?;

        self.rx_stream_seq = self
            .rx_stream_seq
            .checked_add(1)
            .ok_or(CryptoError::SequenceOverflow)?;
        Ok(pt)
    }

    /// Encrypts an audio frame into the Voice Datagram wire format (`docs/spec.md §4.2`):
    /// `[magic: 1B = 0x54][epoch: 3B BE][seq: 8B BE][ciphertext + 16B tag]`
    /// with 12-byte header (`magic || epoch || seq`) as AEAD AAD.
    pub fn encrypt_voice_datagram(&mut self, opus_frame: &[u8]) -> Result<Vec<u8>, CryptoError> {
        let (epoch, seq, nonce_bytes) = self.next_tx_datagram_nonce()?;
        let ep = epoch.to_be_bytes();
        let sq = seq.to_be_bytes();

        let mut header = [0u8; VOICE_DATAGRAM_HEADER_LEN];
        header[0] = VOICE_DATAGRAM_MAGIC;
        header[1..4].copy_from_slice(&ep[1..4]);
        header[4..12].copy_from_slice(&sq);

        let nonce = Nonce::try_from(nonce_bytes.as_slice())
            .map_err(|_| CryptoError::EncryptionFailed)?;
        let ct = self
            .tx_cipher
            .encrypt(
                &nonce,
                Payload {
                    msg: opus_frame,
                    aad: &header,
                },
            )
            .map_err(|_| CryptoError::EncryptionFailed)?;

        let mut out = Vec::with_capacity(VOICE_DATAGRAM_HEADER_LEN + ct.len());
        out.extend_from_slice(&header);
        out.extend_from_slice(&ct);
        Ok(out)
    }

    /// Validates, authenticates, and decrypts a Voice Datagram against the 128-packet `ReplayWindow`.
    ///
    /// Performs pre-decryption replay checks and commits `(epoch, seq)` to `ReplayWindow`
    /// only after AEAD authentication succeeds.
    pub fn decrypt_voice_datagram(&mut self, datagram: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if datagram.len() < VOICE_DATAGRAM_HEADER_LEN + 16 {
            return Err(CryptoError::DatagramTooShort);
        }
        if datagram[0] != VOICE_DATAGRAM_MAGIC {
            return Err(CryptoError::InvalidDatagramMagic(datagram[0]));
        }

        let epoch = u32::from_be_bytes([0, datagram[1], datagram[2], datagram[3]]);
        let mut sq = [0u8; 8];
        sq.copy_from_slice(&datagram[4..12]);
        let seq = u64::from_be_bytes(sq);

        // Pre-decryption anti-replay gate.
        self.replay_window.check(epoch, seq)?;

        let header = &datagram[..VOICE_DATAGRAM_HEADER_LEN];
        let nonce_bytes = Self::build_nonce(self.rx_direction | 0x80, epoch, seq)?;
        let nonce = Nonce::try_from(nonce_bytes.as_slice())
            .map_err(|_| CryptoError::DecryptionFailed)?;

        let pt = self
            .rx_cipher
            .decrypt(
                &nonce,
                Payload {
                    msg: &datagram[VOICE_DATAGRAM_HEADER_LEN..],
                    aad: header,
                },
            )
            .map_err(|_| CryptoError::DecryptionFailed)?;

        // Post-authentication replay window commit.
        self.replay_window.commit(epoch, seq)?;
        Ok(pt)
    }

    /// Initiates a forward-secure mid-call key rotation (`epoch + 1`) using a fresh ephemeral
    /// `X25519 + ML-KEM-768` exchange signed with `our_identity`.
    pub fn begin_rekey(
        &self,
        our_identity: &IdentityKeypair,
    ) -> Result<(RekeyInitiatorState, RekeyInitMessage), CryptoError> {
        let next_epoch = self
            .epoch
            .checked_add(1)
            .filter(|&e| e <= MAX_EPOCH)
            .ok_or(CryptoError::EpochOverflow)?;

        let ephemeral_x25519 = X25519EphemeralSecret::random();
        let x25519_pk = X25519PublicKey::from(&ephemeral_x25519).to_bytes();

        let (ephemeral_ml_kem_dk, ml_kem_ek) = MlKem768::generate_keypair();
        let ml_kem_768_ek = ml_kem_ek.to_bytes().as_slice().to_vec();

        let mut nonce = [0u8; 16];
        getrandom::fill(&mut nonce).map_err(|_| CryptoError::RngFailure)?;

        let mut msg = RekeyInitMessage {
            next_epoch,
            ephemeral_x25519_pk: x25519_pk,
            ml_kem_768_ek,
            nonce,
            signature: HybridSignature {
                ed25519: [0u8; 64],
                ml_dsa_65: Vec::new(),
            },
        };
        let digest = compute_rekey_init_digest(&msg.body_bytes());
        msg.signature = our_identity.sign_transcript(&digest);

        let state = RekeyInitiatorState {
            next_epoch,
            ephemeral_x25519,
            ephemeral_ml_kem_dk,
            init_msg: msg.clone(),
        };
        Ok((state, msg))
    }

    /// Responds to `REKEY_INIT`, verifies `peer_identity_pk`, derives `epoch + 1` traffic keys
    /// bound to the previous `master_secret` and `next_epoch`, zeroizes old keys, and returns
    /// `REKEY_RESP`.
    pub fn respond_rekey(
        &mut self,
        our_identity: &IdentityKeypair,
        peer_identity_pk: &IdentityPublicKey,
        init_msg: &RekeyInitMessage,
    ) -> Result<RekeyRespMessage, CryptoError> {
        let expected_next = self
            .epoch
            .checked_add(1)
            .filter(|&e| e <= MAX_EPOCH)
            .ok_or(CryptoError::EpochOverflow)?;
        if init_msg.next_epoch != expected_next {
            return Err(CryptoError::EpochMismatch {
                expected: expected_next,
                got: init_msg.next_epoch,
            });
        }

        let init_body = init_msg.body_bytes();
        let init_digest = compute_rekey_init_digest(&init_body);
        IdentityKeypair::verify_transcript(peer_identity_pk, &init_digest, &init_msg.signature)?;

        let ek_key = ml_kem::Key::<MlKemEncapsulationKey<MlKem768>>::try_from(
            init_msg.ml_kem_768_ek.as_slice(),
        )
        .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 encapsulation key"))?;
        let peer_ml_kem_ek = MlKemEncapsulationKey::<MlKem768>::new(&ek_key)
            .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 encapsulation key validation"))?;

        let ephemeral_x25519 = X25519EphemeralSecret::random();
        let our_x25519_pk = X25519PublicKey::from(&ephemeral_x25519).to_bytes();
        let peer_x25519 = X25519PublicKey::from(init_msg.ephemeral_x25519_pk);
        let x25519_shared = ephemeral_x25519.diffie_hellman(&peer_x25519);
        let x25519_ss = Zeroizing::new(x25519_shared.to_bytes());

        let (ml_kem_ct, ml_kem_shared) = peer_ml_kem_ek.encapsulate();
        let mut ml_kem_ss = Zeroizing::new([0u8; 32]);
        ml_kem_ss.copy_from_slice(ml_kem_shared.as_slice());

        let mut nonce = [0u8; 16];
        getrandom::fill(&mut nonce).map_err(|_| CryptoError::RngFailure)?;

        let mut resp_msg = RekeyRespMessage {
            next_epoch: expected_next,
            ephemeral_x25519_pk: our_x25519_pk,
            ml_kem_768_ct: ml_kem_ct.as_slice().to_vec(),
            nonce,
            signature: HybridSignature {
                ed25519: [0u8; 64],
                ml_dsa_65: Vec::new(),
            },
        };
        let resp_body = resp_msg.body_without_sig();
        let transcript_hash =
            compute_rekey_transcript_hash(expected_next, &init_body, &resp_body);
        resp_msg.signature = our_identity.sign_transcript(&transcript_hash);

        let (new_master, key_i_to_r, key_r_to_i) = derive_rekey_session_keys(
            &x25519_ss,
            &ml_kem_ss,
            &self.master_secret,
            expected_next,
            &transcript_hash,
        )?;

        self.apply_rotated_keys(expected_next, new_master, key_i_to_r, key_r_to_i)?;
        Ok(resp_msg)
    }

    /// Completes `rekey()` on the Initiator side after receiving `REKEY_RESP`, verifying
    /// `peer_identity_pk`, deriving `epoch + 1` traffic keys, and zeroizing old keys.
    pub fn finish_rekey(
        &mut self,
        state: RekeyInitiatorState,
        peer_identity_pk: &IdentityPublicKey,
        resp_msg: &RekeyRespMessage,
    ) -> Result<(), CryptoError> {
        let RekeyInitiatorState {
            next_epoch,
            ephemeral_x25519,
            ephemeral_ml_kem_dk,
            init_msg,
        } = state;

        if resp_msg.next_epoch != next_epoch {
            return Err(CryptoError::EpochMismatch {
                expected: next_epoch,
                got: resp_msg.next_epoch,
            });
        }

        let init_body = init_msg.body_bytes();
        let resp_body = resp_msg.body_without_sig();
        let transcript_hash = compute_rekey_transcript_hash(next_epoch, &init_body, &resp_body);
        IdentityKeypair::verify_transcript(
            peer_identity_pk,
            &transcript_hash,
            &resp_msg.signature,
        )?;

        let peer_x25519 = X25519PublicKey::from(resp_msg.ephemeral_x25519_pk);
        let x25519_shared = ephemeral_x25519.diffie_hellman(&peer_x25519);
        let x25519_ss = Zeroizing::new(x25519_shared.to_bytes());

        let ct_arr = MlKemCiphertext::<MlKem768>::try_from(resp_msg.ml_kem_768_ct.as_slice())
            .map_err(|_| CryptoError::InvalidEncoding("ML-KEM-768 ciphertext"))?;
        let ml_kem_shared = ephemeral_ml_kem_dk.decapsulate(&ct_arr);
        let mut ml_kem_ss = Zeroizing::new([0u8; 32]);
        ml_kem_ss.copy_from_slice(ml_kem_shared.as_slice());
        drop(ephemeral_ml_kem_dk);

        let (new_master, key_i_to_r, key_r_to_i) = derive_rekey_session_keys(
            &x25519_ss,
            &ml_kem_ss,
            &self.master_secret,
            next_epoch,
            &transcript_hash,
        )?;

        self.apply_rotated_keys(next_epoch, new_master, key_i_to_r, key_r_to_i)
    }

    /// Convenience helper performing a complete in-memory PQ-Hybrid `rekey()` between
    /// Initiator and Responder (`epoch -> epoch + 1`), zeroizing prior keys on both sides.
    pub fn rekey_pair(
        initiator: &mut SessionCipher,
        initiator_id: &IdentityKeypair,
        responder: &mut SessionCipher,
        responder_id: &IdentityKeypair,
    ) -> Result<(), CryptoError> {
        let initiator_pk = initiator_id.public_key();
        let responder_pk = responder_id.public_key();
        let (state, init_msg) = initiator.begin_rekey(initiator_id)?;
        let resp_msg = responder.respond_rekey(responder_id, &initiator_pk, &init_msg)?;
        initiator.finish_rekey(state, &responder_pk, &resp_msg)?;
        Ok(())
    }

    fn apply_rotated_keys(
        &mut self,
        new_epoch: u32,
        new_master: Zeroizing<[u8; 32]>,
        key_i_to_r: Zeroizing<[u8; 32]>,
        key_r_to_i: Zeroizing<[u8; 32]>,
    ) -> Result<(), CryptoError> {
        let (new_tx, new_rx) = if self.tx_direction == DIR_INITIATOR_TO_RESPONDER {
            (key_i_to_r, key_r_to_i)
        } else {
            (key_r_to_i, key_i_to_r)
        };

        let tx_k = Key::<Aes256Gcm>::try_from(new_tx.as_slice())
            .map_err(|_| CryptoError::KeyDerivationFailed)?;
        let rx_k = Key::<Aes256Gcm>::try_from(new_rx.as_slice())
            .map_err(|_| CryptoError::KeyDerivationFailed)?;

        // Overwrite old keys (Zeroizing drops and wipes previous buffers immediately).
        self.master_secret = new_master;
        self.tx_key = new_tx;
        self.rx_key = new_rx;
        self.tx_cipher = Aes256Gcm::new(&tx_k);
        self.rx_cipher = Aes256Gcm::new(&rx_k);
        self.epoch = new_epoch;
        self.tx_stream_seq = 0;
        self.tx_datagram_seq = 0;
        self.rx_stream_seq = 0;
        self.replay_window.reset_epoch(new_epoch);
        Ok(())
    }
}
