//! Encrypted local identity (`identity.enc`) and atomic contact store (`contacts.json`).

use crate::pairing::PairingBundle;
use crate::pq_crypto::IdentityKeypair;
use aes_gcm::{
    aead::{Aead, Payload},
    Aes256Gcm, Key, KeyInit as _, Nonce,
};
use hkdf::Hkdf;
use iroh::{EndpointAddr, EndpointId, SecretKey};
use scrypt::{scrypt, Params as ScryptParams};
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::collections::BTreeMap;
use std::env;
use std::fmt;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

const IDENTITY_MAGIC: &[u8; 11] = b"P2PECHO_ID\x01";
const IDENTITY_HEADER_LEN: usize = 11 + 1 + 1 + 4 + 4 + 16 + 12; // 49 bytes
const IDENTITY_MODE_NO_PASSPHRASE: u8 = 0x00;
const IDENTITY_MODE_PASSPHRASE: u8 = 0x01;
const DEFAULT_NO_PASSPHRASE_KEY: &[u8] = b"p2pecho-no-passphrase-default-v1";
const DEFAULT_SCRYPT_LOG_N: u8 = 14;
const DEFAULT_SCRYPT_R: u32 = 8;
const DEFAULT_SCRYPT_P: u32 = 1;

const BACKUP_MAGIC: &[u8; 12] = b"P2PECHO_BAK\x01";
const BACKUP_HEADER_LEN: usize = 12 + 1 + 4 + 4 + 16 + 12; // 49 bytes
const MAX_BACKUP_SCRYPT_LOG_N: u8 = 20;
const MAX_BACKUP_SCRYPT_R: u32 = 32;
const MAX_BACKUP_SCRYPT_P: u32 = 16;

const CONTACTS_ENC_MAGIC: &[u8; 12] = b"P2PECHO_CT1\x01";
const CONTACTS_ENC_HEADER_LEN: usize = 12 + 12; // 24 bytes
const CONTACTS_ENC_AAD_SUFFIX: &[u8] = b"contacts.json";

const PAIR_REQ_ENC_MAGIC: &[u8; 12] = b"P2PECHO_PR1\x01";
const PAIR_REQ_ENC_HEADER_LEN: usize = 12 + 12; // 24 bytes
const PAIR_REQ_ENC_AAD_SUFFIX: &[u8] = b"pair_requests.json";

/// Maximum pending one-way pair requests retained in `<state_dir>/pair_requests.json`.
pub const MAX_PENDING_PAIR_REQUESTS: usize = 10;

/// Time-to-live (in seconds) for pending one-way pair requests (24 hours).
pub const PAIR_REQUEST_TTL_SECS: u64 = 86_400;

/// Errors produced by encrypted identity storage and contact persistence.
#[derive(Debug)]
pub enum StorageError {
    Io(std::io::Error),
    RngFailure,
    KdfError(String),
    PassphraseRequired,
    InvalidPassphrase,
    CorruptedIdentity(&'static str),
    InvalidUtf8,
    Json(serde_json::Error),
    InvalidHex(&'static str),
    InvalidEndpoint(&'static str),
    StorageEncryptionError(String),
}

impl fmt::Display for StorageError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(e) => write!(f, "storage I/O error: {}", e),
            Self::RngFailure => write!(f, "OS CSPRNG failure"),
            Self::KdfError(e) => write!(f, "scrypt key derivation error: {}", e),
            Self::PassphraseRequired => write!(f, "passphrase required to unlock identity.enc"),
            Self::InvalidPassphrase => write!(f, "invalid passphrase or tampered identity.enc"),
            Self::CorruptedIdentity(ctx) => write!(f, "corrupted identity.enc: {}", ctx),
            Self::InvalidUtf8 => write!(f, "invalid UTF-8 in stored identity"),
            Self::Json(e) => write!(f, "contacts JSON serialization error: {}", e),
            Self::InvalidHex(field) => write!(f, "invalid 32-byte hex field in contact: {}", field),
            Self::InvalidEndpoint(ctx) => write!(f, "invalid endpoint in contact: {}", ctx),
            Self::StorageEncryptionError(msg) => write!(f, "storage encryption error: {}", msg),
        }
    }
}

impl std::error::Error for StorageError {}

impl From<std::io::Error> for StorageError {
    fn from(e: std::io::Error) -> Self {
        Self::Io(e)
    }
}

impl From<serde_json::Error> for StorageError {
    fn from(e: serde_json::Error) -> Self {
        Self::Json(e)
    }
}

/// Resolves the default state directory (`~/.p2pecho`).
pub fn default_state_dir() -> PathBuf {
    if let Some(home) = env::var_os("HOME").or_else(|| env::var_os("USERPROFILE")) {
        return PathBuf::from(home).join(".p2pecho");
    }
    if let (Some(drive), Some(path)) = (env::var_os("HOMEDRIVE"), env::var_os("HOMEPATH")) {
        let mut pb = PathBuf::from(drive);
        pb.push(path);
        pb.push(".p2pecho");
        return pb;
    }
    PathBuf::from(".p2pecho")
}

/// Ensures `<state_dir>` exists and enforces `0700` permissions on Unix.
pub fn ensure_state_dir(dir: &Path) -> Result<(), StorageError> {
    fs::create_dir_all(dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

/// Long-term local identity persisted in `<state_dir>/identity.enc`.
#[derive(Clone)]
pub struct StoredIdentity {
    pub ed25519_seed: Zeroizing<[u8; 32]>,
    pub ml_dsa_seed: Zeroizing<[u8; 32]>,
    pub iroh_secret_key: Zeroizing<[u8; 32]>,
    pub pairing_psk: Zeroizing<[u8; 32]>,
    pub display_name: String,
}

impl fmt::Debug for StoredIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("StoredIdentity")
            .field("ed25519_seed", &"[REDACTED]")
            .field("ml_dsa_seed", &"[REDACTED]")
            .field("iroh_secret_key", &"[REDACTED]")
            .field("pairing_psk", &"[REDACTED]")
            .field("display_name", &self.display_name)
            .finish()
    }
}

impl StoredIdentity {
    /// Generates a fresh random local identity from the OS CSPRNG.
    pub fn generate(display_name: impl Into<String>) -> Result<Self, StorageError> {
        let mut ed25519_seed = Zeroizing::new([0u8; 32]);
        let mut ml_dsa_seed = Zeroizing::new([0u8; 32]);
        let mut iroh_secret_key = Zeroizing::new([0u8; 32]);
        let mut pairing_psk = Zeroizing::new([0u8; 32]);
        getrandom::fill(&mut *ed25519_seed).map_err(|_| StorageError::RngFailure)?;
        getrandom::fill(&mut *ml_dsa_seed).map_err(|_| StorageError::RngFailure)?;
        getrandom::fill(&mut *iroh_secret_key).map_err(|_| StorageError::RngFailure)?;
        getrandom::fill(&mut *pairing_psk).map_err(|_| StorageError::RngFailure)?;
        Ok(Self {
            ed25519_seed,
            ml_dsa_seed,
            iroh_secret_key,
            pairing_psk,
            display_name: display_name.into(),
        })
    }

    /// Reconstructs the PQ-Hybrid `IdentityKeypair` (`Ed25519 + ML-DSA-65`).
    pub fn identity_keypair(&self) -> IdentityKeypair {
        IdentityKeypair::from_seeds(*self.ed25519_seed, *self.ml_dsa_seed)
    }

    /// Reconstructs the persistent `iroh::SecretKey`.
    pub fn iroh_secret_key(&self) -> SecretKey {
        SecretKey::from_bytes(&self.iroh_secret_key)
    }

    /// Returns the 256-bit hybrid identity fingerprint.
    pub fn fingerprint(&self) -> [u8; 32] {
        self.identity_keypair().fingerprint()
    }

    /// Returns the 32-byte `iroh::EndpointId`.
    pub fn endpoint_id(&self) -> [u8; 32] {
        *self.iroh_secret_key().public().as_bytes()
    }

    /// Builds a `ECHO1.` pairing bundle using this identity's `pairing_psk`.
    pub fn pairing_bundle(&self, direct_addr: Option<String>) -> PairingBundle {
        PairingBundle::new(
            *self.pairing_psk,
            self.fingerprint(),
            self.endpoint_id(),
            direct_addr,
            self.display_name.clone(),
        )
    }

    /// Derives the 256-bit local storage encryption key (`HKDF-SHA256`) from the 128-byte
    /// secret material (`ed25519_seed || ml_dsa_seed || iroh_secret_key || pairing_psk`),
    /// independent of `display_name`.
    pub fn derive_storage_key(&self) -> Zeroizing<[u8; 32]> {
        let mut ikm = Zeroizing::new([0u8; 128]);
        ikm[0..32].copy_from_slice(&*self.ed25519_seed);
        ikm[32..64].copy_from_slice(&*self.ml_dsa_seed);
        ikm[64..96].copy_from_slice(&*self.iroh_secret_key);
        ikm[96..128].copy_from_slice(&*self.pairing_psk);

        let hk = Hkdf::<Sha256>::new(Some(b"p2pecho-local-storage-v1-salt"), &*ikm);
        let mut okm = Zeroizing::new([0u8; 32]);
        hk.expand(b"p2pecho-local-storage-aes256gcm-v1", &mut *okm)
            .expect("32-byte HKDF-SHA256 output length is always valid");
        okm
    }

    /// Encrypts and saves this identity to `<state_dir>/identity.enc` using `scrypt + AES-256-GCM`.
    pub fn save_to_state_dir(
        &self,
        state_dir: &Path,
        passphrase: Option<&str>,
    ) -> Result<PathBuf, StorageError> {
        ensure_state_dir(state_dir)?;
        let path = state_dir.join("identity.enc");
        self.save_encrypted(&path, passphrase)?;
        Ok(path)
    }

    /// Loads and decrypts `<state_dir>/identity.enc`.
    pub fn load_from_state_dir(
        state_dir: &Path,
        passphrase: Option<&str>,
    ) -> Result<Self, StorageError> {
        let path = state_dir.join("identity.enc");
        Self::load_encrypted(&path, passphrase)
    }

    /// Encrypts and writes this identity to `path` atomically with `0600` permissions on Unix.
    pub fn save_encrypted(&self, path: &Path, passphrase: Option<&str>) -> Result<(), StorageError> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                ensure_state_dir(parent)?;
            }
        }

        let (mode, pw_bytes): (u8, &[u8]) = match passphrase {
            Some(pw) if !pw.is_empty() => (IDENTITY_MODE_PASSPHRASE, pw.as_bytes()),
            _ => (IDENTITY_MODE_NO_PASSPHRASE, DEFAULT_NO_PASSPHRASE_KEY),
        };

        let mut salt = [0u8; 16];
        let mut nonce_bytes = [0u8; 12];
        getrandom::fill(&mut salt).map_err(|_| StorageError::RngFailure)?;
        getrandom::fill(&mut nonce_bytes).map_err(|_| StorageError::RngFailure)?;

        let params = ScryptParams::new(
            DEFAULT_SCRYPT_LOG_N,
            DEFAULT_SCRYPT_R,
            DEFAULT_SCRYPT_P,
            32,
        )
        .map_err(|e| StorageError::KdfError(e.to_string()))?;
        let mut derived_key = Zeroizing::new([0u8; 32]);
        scrypt(pw_bytes, &salt, &params, &mut *derived_key)
            .map_err(|e| StorageError::KdfError(e.to_string()))?;

        let name_bytes = self.display_name.as_bytes();
        let name_len = u16::try_from(name_bytes.len())
            .map_err(|_| StorageError::CorruptedIdentity("display_name too long"))?;

        let mut plaintext = Zeroizing::new(Vec::with_capacity(128 + 2 + name_bytes.len()));
        plaintext.extend_from_slice(&*self.ed25519_seed);
        plaintext.extend_from_slice(&*self.ml_dsa_seed);
        plaintext.extend_from_slice(&*self.iroh_secret_key);
        plaintext.extend_from_slice(&*self.pairing_psk);
        plaintext.extend_from_slice(&name_len.to_be_bytes());
        plaintext.extend_from_slice(name_bytes);

        let mut header = Vec::with_capacity(IDENTITY_HEADER_LEN);
        header.extend_from_slice(IDENTITY_MAGIC);
        header.push(mode);
        header.push(DEFAULT_SCRYPT_LOG_N);
        header.extend_from_slice(&DEFAULT_SCRYPT_R.to_be_bytes());
        header.extend_from_slice(&DEFAULT_SCRYPT_P.to_be_bytes());
        header.extend_from_slice(&salt);
        header.extend_from_slice(&nonce_bytes);

        let key = Key::<Aes256Gcm>::try_from(derived_key.as_slice())
            .map_err(|_| StorageError::KdfError("invalid key size".to_string()))?;
        let cipher = Aes256Gcm::new(&key);
        let nonce = Nonce::try_from(nonce_bytes.as_slice())
            .map_err(|_| StorageError::KdfError("invalid nonce size".to_string()))?;

        let ciphertext = cipher
            .encrypt(
                &nonce,
                Payload {
                    msg: &plaintext,
                    aad: &header,
                },
            )
            .map_err(|_| StorageError::KdfError("AES-256-GCM encrypt failed".to_string()))?;

        let mut file_bytes = Vec::with_capacity(header.len() + ciphertext.len());
        file_bytes.extend_from_slice(&header);
        file_bytes.extend_from_slice(&ciphertext);

        atomic_write_secret_file(path, &file_bytes)
    }

    /// Reads and decrypts `identity.enc` from `path`.
    pub fn load_encrypted(path: &Path, passphrase: Option<&str>) -> Result<Self, StorageError> {
        let raw = fs::read(path)?;
        if raw.len() < IDENTITY_HEADER_LEN + 128 + 2 + 16 {
            return Err(StorageError::CorruptedIdentity("file too short"));
        }
        if &raw[..11] != IDENTITY_MAGIC {
            return Err(StorageError::CorruptedIdentity("invalid magic header"));
        }

        let mode = raw[11];
        let pw_bytes: &[u8] = match mode {
            IDENTITY_MODE_PASSPHRASE => match passphrase {
                Some(pw) if !pw.is_empty() => pw.as_bytes(),
                _ => return Err(StorageError::PassphraseRequired),
            },
            IDENTITY_MODE_NO_PASSPHRASE => match passphrase {
                None | Some("") => DEFAULT_NO_PASSPHRASE_KEY,
                Some(_) => return Err(StorageError::InvalidPassphrase),
            },
            _ => return Err(StorageError::CorruptedIdentity("unknown encryption mode")),
        };

        let log_n = raw[12];
        let r = u32::from_be_bytes([raw[13], raw[14], raw[15], raw[16]]);
        let p = u32::from_be_bytes([raw[17], raw[18], raw[19], raw[20]]);
        let salt = &raw[21..37];
        let nonce_bytes = &raw[37..49];
        let header = &raw[..IDENTITY_HEADER_LEN];
        let ciphertext = &raw[IDENTITY_HEADER_LEN..];

        let params = ScryptParams::new(log_n, r, p, 32)
            .map_err(|e| StorageError::KdfError(e.to_string()))?;
        let mut derived_key = Zeroizing::new([0u8; 32]);
        scrypt(pw_bytes, salt, &params, &mut *derived_key)
            .map_err(|e| StorageError::KdfError(e.to_string()))?;

        let key = Key::<Aes256Gcm>::try_from(derived_key.as_slice())
            .map_err(|_| StorageError::KdfError("invalid key size".to_string()))?;
        let cipher = Aes256Gcm::new(&key);
        let nonce = Nonce::try_from(nonce_bytes)
            .map_err(|_| StorageError::KdfError("invalid nonce size".to_string()))?;

        let pt_vec = cipher
            .decrypt(
                &nonce,
                Payload {
                    msg: ciphertext,
                    aad: header,
                },
            )
            .map_err(|_| StorageError::InvalidPassphrase)?;
        let pt = Zeroizing::new(pt_vec);

        if pt.len() < 130 {
            return Err(StorageError::CorruptedIdentity("decrypted payload too short"));
        }
        let mut ed25519_seed = Zeroizing::new([0u8; 32]);
        let mut ml_dsa_seed = Zeroizing::new([0u8; 32]);
        let mut iroh_secret_key = Zeroizing::new([0u8; 32]);
        let mut pairing_psk = Zeroizing::new([0u8; 32]);
        ed25519_seed.copy_from_slice(&pt[0..32]);
        ml_dsa_seed.copy_from_slice(&pt[32..64]);
        iroh_secret_key.copy_from_slice(&pt[64..96]);
        pairing_psk.copy_from_slice(&pt[96..128]);

        let name_len = u16::from_be_bytes([pt[128], pt[129]]) as usize;
        if 130 + name_len != pt.len() {
            return Err(StorageError::CorruptedIdentity("display_name length mismatch"));
        }
        let display_name =
            String::from_utf8(pt[130..130 + name_len].to_vec()).map_err(|_| StorageError::InvalidUtf8)?;

        Ok(Self {
            ed25519_seed,
            ml_dsa_seed,
            iroh_secret_key,
            pairing_psk,
            display_name,
        })
    }
}

/// A paired peer record stored in `<state_dir>/contacts.json`.
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ContactRecord {
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub alias: Option<String>,
    pub peer_fingerprint: String,
    pub psk: String,
    pub endpoint_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub direct_addr: Option<String>,
    pub added_at: u64,
}

impl fmt::Debug for ContactRecord {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ContactRecord")
            .field("name", &self.name)
            .field("alias", &self.alias)
            .field("peer_fingerprint", &self.peer_fingerprint)
            .field("psk", &"[REDACTED]")
            .field("endpoint_id", &self.endpoint_id)
            .field("direct_addr", &self.direct_addr)
            .field("added_at", &self.added_at)
            .finish()
    }
}

impl ContactRecord {
    /// Creates a `ContactRecord` from a decoded `PairingBundle` and optional local alias.
    pub fn from_pairing_bundle(bundle: &PairingBundle, alias: Option<&str>) -> Self {
        let clean_alias = alias
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned);
        let effective_name = clean_alias
            .clone()
            .unwrap_or_else(|| bundle.name.clone());
        let added_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);

        Self {
            name: effective_name,
            alias: clean_alias,
            peer_fingerprint: hex::encode(bundle.peer_fingerprint),
            psk: hex::encode(bundle.psk),
            endpoint_id: hex::encode(bundle.endpoint_id),
            direct_addr: bundle.direct_addr.clone(),
            added_at,
        }
    }

    /// Decodes the 32-byte `psk`.
    pub fn psk_bytes(&self) -> Result<[u8; 32], StorageError> {
        decode_hex_32(&self.psk, "psk")
    }

    /// Decodes the 32-byte `peer_fingerprint`.
    pub fn peer_fingerprint_bytes(&self) -> Result<[u8; 32], StorageError> {
        decode_hex_32(&self.peer_fingerprint, "peer_fingerprint")
    }

    /// Decodes the 32-byte `endpoint_id`.
    pub fn endpoint_id_bytes(&self) -> Result<[u8; 32], StorageError> {
        decode_hex_32(&self.endpoint_id, "endpoint_id")
    }

    /// Constructs an `iroh::EndpointAddr` for dialing this contact.
    pub fn endpoint_addr(&self) -> Result<EndpointAddr, StorageError> {
        let id_bytes = self.endpoint_id_bytes()?;
        let id = EndpointId::from_bytes(&id_bytes)
            .map_err(|_| StorageError::InvalidEndpoint("invalid iroh EndpointId bytes"))?;
        let mut addr = EndpointAddr::new(id);
        if let Some(ref raw_sock) = self.direct_addr {
            let sock: SocketAddr = raw_sock
                .parse()
                .map_err(|_| StorageError::InvalidEndpoint("invalid direct_addr socket"))?;
            addr = addr.with_ip_addr(sock);
        }
        Ok(addr)
    }
}

fn decode_hex_32(s: &str, field: &'static str) -> Result<[u8; 32], StorageError> {
    let bytes = hex::decode(s.trim()).map_err(|_| StorageError::InvalidHex(field))?;
    if bytes.len() != 32 {
        return Err(StorageError::InvalidHex(field));
    }
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&bytes);
    Ok(arr)
}

/// Atomic JSON file store for paired contacts (`<state_dir>/contacts.json`),
/// supporting transparent AES-256-GCM encryption at rest when a storage key is configured.
#[derive(Clone, Debug)]
pub struct ContactStore {
    path: PathBuf,
    storage_key: Arc<RwLock<Option<Zeroizing<[u8; 32]>>>>,
}

impl ContactStore {
    /// Creates a `ContactStore` rooted at `<state_dir>/contacts.json` (plaintext mode until key is set).
    pub fn from_state_dir(state_dir: &Path) -> Self {
        Self {
            path: state_dir.join("contacts.json"),
            storage_key: Arc::new(RwLock::new(None)),
        }
    }

    /// Creates a `ContactStore` rooted at `<state_dir>/contacts.json` with a 256-bit AES-GCM storage key.
    pub fn from_state_dir_with_key(state_dir: &Path, mut key: [u8; 32]) -> Self {
        let z = Zeroizing::new(key);
        key.zeroize();
        Self {
            path: state_dir.join("contacts.json"),
            storage_key: Arc::new(RwLock::new(Some(z))),
        }
    }

    /// Creates a `ContactStore` pointing directly to `path`.
    pub fn new(path: impl Into<PathBuf>) -> Self {
        Self {
            path: path.into(),
            storage_key: Arc::new(RwLock::new(None)),
        }
    }

    /// Updates the shared 256-bit AES-GCM storage key across all clones of this `ContactStore`.
    pub fn set_storage_key(&self, mut key: Option<[u8; 32]>) {
        let wrapped = key.take().map(|mut k| {
            let z = Zeroizing::new(k);
            k.zeroize();
            z
        });
        if let Ok(mut guard) = self.storage_key.write() {
            *guard = wrapped;
        }
    }

    fn current_storage_key(&self) -> Result<Option<Zeroizing<[u8; 32]>>, StorageError> {
        let guard = self.storage_key.read().map_err(|_| {
            StorageError::StorageEncryptionError("contact store key lock poisoned".to_string())
        })?;
        Ok(guard.clone())
    }

    /// Returns the path to `contacts.json`.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Migrates an existing plaintext `contacts.json` file on disk to AES-256-GCM encrypted format
    /// if a `storage_key` is currently configured. Returns `Ok(true)` if migration occurred,
    /// or `Ok(false)` if the file does not exist, no key is set, or it is already encrypted.
    pub fn migrate_to_encrypted(&self) -> Result<bool, StorageError> {
        if !self.path.exists() {
            return Ok(false);
        }
        if self.current_storage_key()?.is_none() {
            return Ok(false);
        }
        let raw = Zeroizing::new(fs::read(&self.path)?);
        if raw.starts_with(CONTACTS_ENC_MAGIC) {
            return Ok(false);
        }
        let records: Vec<ContactRecord> = if raw.iter().all(|b| b.is_ascii_whitespace()) {
            Vec::new()
        } else {
            serde_json::from_slice(&raw)?
        };
        self.save_all(&records)?;
        Ok(true)
    }

    /// Lists all saved contacts (returns empty list if `contacts.json` does not exist yet).
    /// Transparently decrypts `P2PECHO_CT1\x01` files and auto-migrates legacy plaintext files
    /// when a storage key is configured.
    pub fn list(&self) -> Result<Vec<ContactRecord>, StorageError> {
        if !self.path.exists() {
            return Ok(Vec::new());
        }
        let raw = Zeroizing::new(fs::read(&self.path)?);
        if raw.iter().all(|b| b.is_ascii_whitespace()) {
            return Ok(Vec::new());
        }

        let current_key = self.current_storage_key()?;

        if raw.starts_with(CONTACTS_ENC_MAGIC) {
            let Some(key_bytes) = current_key else {
                return Err(StorageError::StorageEncryptionError(
                    "missing storage key to decrypt contacts.json".to_string(),
                ));
            };
            if raw.len() < CONTACTS_ENC_HEADER_LEN + 16 {
                return Err(StorageError::StorageEncryptionError(
                    "encrypted contacts.json is truncated".to_string(),
                ));
            }
            let header = &raw[..CONTACTS_ENC_HEADER_LEN];
            let nonce_bytes = &raw[CONTACTS_ENC_MAGIC.len()..CONTACTS_ENC_HEADER_LEN];
            let ciphertext = &raw[CONTACTS_ENC_HEADER_LEN..];

            let mut aad = Vec::with_capacity(CONTACTS_ENC_HEADER_LEN + CONTACTS_ENC_AAD_SUFFIX.len());
            aad.extend_from_slice(header);
            aad.extend_from_slice(CONTACTS_ENC_AAD_SUFFIX);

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
                        "failed to decrypt or authenticate contacts.json".to_string(),
                    )
                })?;
            let pt = Zeroizing::new(pt_vec);
            let records: Vec<ContactRecord> = serde_json::from_slice(&pt)?;
            return Ok(records);
        }

        let records: Vec<ContactRecord> = serde_json::from_slice(&raw)?;
        if current_key.is_some() {
            self.save_all(&records)?;
        }
        Ok(records)
    }

    /// Inserts a new contact or updates an existing entry matching `peer_fingerprint` or `name`.
    pub fn add_or_update(&self, record: ContactRecord) -> Result<(), StorageError> {
        let mut records = self.list()?;
        if let Some(existing) = records.iter_mut().find(|r| {
            r.peer_fingerprint.eq_ignore_ascii_case(&record.peer_fingerprint)
                || r.name == record.name
        }) {
            *existing = record;
        } else {
            records.push(record);
        }
        self.save_all(&records)
    }

    /// Looks up a contact by `name` or `alias`.
    pub fn get_by_name(&self, query: &str) -> Result<Option<ContactRecord>, StorageError> {
        let q = query.trim();
        let records = self.list()?;
        if let Some(exact) = records
            .iter()
            .find(|r| r.name == q || r.alias.as_deref() == Some(q))
        {
            return Ok(Some(exact.clone()));
        }
        let ci = records.into_iter().find(|r| {
            r.name.eq_ignore_ascii_case(q)
                || r.alias
                    .as_deref()
                    .map(|a| a.eq_ignore_ascii_case(q))
                    .unwrap_or(false)
        });
        Ok(ci)
    }

    /// Looks up a contact by its 32-byte `peer_fingerprint`.
    pub fn get_by_fingerprint(&self, fp: &[u8; 32]) -> Result<Option<ContactRecord>, StorageError> {
        let target_hex = hex::encode(fp);
        let records = self.list()?;
        Ok(records
            .into_iter()
            .find(|r| r.peer_fingerprint.eq_ignore_ascii_case(&target_hex)))
    }

    /// Removes a contact by `name` or `alias`. Returns `true` if a record was removed.
    pub fn remove(&self, query: &str) -> Result<bool, StorageError> {
        let q = query.trim();
        let mut records = self.list()?;
        let before = records.len();
        records.retain(|r| {
            !(r.name == q
                || r.alias.as_deref() == Some(q)
                || r.name.eq_ignore_ascii_case(q)
                || r.alias
                    .as_deref()
                    .map(|a| a.eq_ignore_ascii_case(q))
                    .unwrap_or(false))
        });
        if records.len() == before {
            return Ok(false);
        }
        self.save_all(&records)?;
        Ok(true)
    }

    /// Atomically replaces all stored contacts in `contacts.json` with `records`.
    pub fn replace_all(&self, records: &[ContactRecord]) -> Result<(), StorageError> {
        self.save_all(records)
    }

    /// Updates the local `alias` (nickname) of an existing contact matched by `peer_fingerprint`
    /// (case-insensitive), `name`, or `alias`, persisting atomically while preserving encryption.
    pub fn update_alias(
        &self,
        peer_fp_or_name: &str,
        new_alias: Option<String>,
    ) -> Result<Option<ContactRecord>, StorageError> {
        let q = peer_fp_or_name.trim();
        if q.is_empty() {
            return Ok(None);
        }
        let clean_alias = new_alias
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());

        let mut records = self.list()?;
        let found_idx = records
            .iter()
            .position(|r| r.peer_fingerprint.eq_ignore_ascii_case(q))
            .or_else(|| {
                records
                    .iter()
                    .position(|r| r.name == q || r.alias.as_deref() == Some(q))
            })
            .or_else(|| {
                records.iter().position(|r| {
                    r.name.eq_ignore_ascii_case(q)
                        || r.alias
                            .as_deref()
                            .map(|a| a.eq_ignore_ascii_case(q))
                            .unwrap_or(false)
                })
            });

        let Some(idx) = found_idx else {
            return Ok(None);
        };

        records[idx].alias = clean_alias;
        let updated = records[idx].clone();
        self.save_all(&records)?;
        Ok(Some(updated))
    }

    fn save_all(&self, records: &[ContactRecord]) -> Result<(), StorageError> {
        if let Some(parent) = self.path.parent() {
            if !parent.as_os_str().is_empty() {
                ensure_state_dir(parent)?;
            }
        }
        let plaintext = Zeroizing::new(serde_json::to_vec_pretty(records)?);
        if let Some(key_bytes) = self.current_storage_key()? {
            let mut nonce_bytes = [0u8; 12];
            getrandom::fill(&mut nonce_bytes).map_err(|_| StorageError::RngFailure)?;

            let mut header = Vec::with_capacity(CONTACTS_ENC_HEADER_LEN);
            header.extend_from_slice(CONTACTS_ENC_MAGIC);
            header.extend_from_slice(&nonce_bytes);

            let mut aad = Vec::with_capacity(CONTACTS_ENC_HEADER_LEN + CONTACTS_ENC_AAD_SUFFIX.len());
            aad.extend_from_slice(&header);
            aad.extend_from_slice(CONTACTS_ENC_AAD_SUFFIX);

            let key = Key::<Aes256Gcm>::try_from(key_bytes.as_slice()).map_err(|_| {
                StorageError::StorageEncryptionError("invalid AES-256-GCM key size".to_string())
            })?;
            let cipher = Aes256Gcm::new(&key);
            let nonce = Nonce::try_from(nonce_bytes.as_slice()).map_err(|_| {
                StorageError::StorageEncryptionError("invalid AES-256-GCM nonce size".to_string())
            })?;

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
                        "AES-256-GCM encryption failed for contacts.json".to_string(),
                    )
                })?;

            let mut file_bytes = Vec::with_capacity(header.len() + ciphertext.len());
            file_bytes.extend_from_slice(&header);
            file_bytes.extend_from_slice(&ciphertext);
            atomic_write_secret_file(&self.path, &file_bytes)
        } else {
            atomic_write_secret_file(&self.path, &plaintext)
        }
    }
}

fn atomic_write_secret_file(target: &Path, bytes: &[u8]) -> Result<(), StorageError> {
    let mut nonce = [0u8; 4];
    let _ = getrandom::fill(&mut nonce);
    let suffix = hex::encode(nonce);
    let file_name = target
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("state");
    let tmp_path = target.with_file_name(format!(".{}.tmp.{}", file_name, suffix));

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
        fs::rename(&tmp_path, target)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(target, fs::Permissions::from_mode(0o600))?;
        }
        Ok(())
    })();

    if write_res.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    write_res
}

/// Summary metadata describing an exported or restored `.p2pecho-backup` archive.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BackupSummary {
    pub display_name: String,
    pub fingerprint: String,
    pub contact_count: usize,
    pub chat_peer_count: usize,
    pub created_at: u64,
}

#[derive(Serialize, Deserialize, Zeroize, ZeroizeOnDrop)]
#[serde(rename_all = "camelCase")]
struct BackupIdentityV1 {
    ed25519_seed_hex: String,
    ml_dsa_seed_hex: String,
    iroh_secret_key_hex: String,
    pairing_psk_hex: String,
    display_name: String,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BackupPayloadV1 {
    format_version: u32,
    created_at: u64,
    identity: BackupIdentityV1,
    contacts: Vec<ContactRecord>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    chats: Option<BTreeMap<String, String>>,
}

struct ValidatedBackup {
    identity: StoredIdentity,
    contacts: Vec<ContactRecord>,
    chats: Option<BTreeMap<String, String>>,
    summary: BackupSummary,
}

fn decode_zeroizing_hex_32(
    s: &str,
    field: &'static str,
) -> Result<Zeroizing<[u8; 32]>, StorageError> {
    let mut bytes =
        Zeroizing::new(hex::decode(s.trim()).map_err(|_| StorageError::InvalidHex(field))?);
    if bytes.len() != 32 {
        bytes.zeroize();
        return Err(StorageError::InvalidHex(field));
    }
    let mut arr = Zeroizing::new([0u8; 32]);
    arr.copy_from_slice(&bytes);
    Ok(arr)
}

fn collect_chat_history_map(
    state_dir: &Path,
    storage_key: Option<&[u8; 32]>,
) -> Result<BTreeMap<String, String>, StorageError> {
    let chats_dir = state_dir.join("chats");
    if !chats_dir.exists() {
        return Ok(BTreeMap::new());
    }
    let mut map = BTreeMap::new();
    for entry in fs::read_dir(&chats_dir)? {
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
        let records = crate::chat_store::load_history_with_key(state_dir, stem, 0, storage_key)?;
        let mut canonical_jsonl = String::new();
        for rec in &records {
            let line = Zeroizing::new(serde_json::to_string(rec)?);
            canonical_jsonl.push_str(&line);
            canonical_jsonl.push('\n');
        }
        map.insert(stem.to_ascii_lowercase(), canonical_jsonl);
    }
    Ok(map)
}

/// Encrypts the current identity, contact list, and optional per-peer JSONL chat history into
/// the 49-byte-header + AES-256-GCM `.p2pecho-backup` binary format.
pub fn export_encrypted_backup(
    state_dir: &Path,
    identity: &StoredIdentity,
    passphrase: &str,
    include_chats: bool,
) -> Result<(Vec<u8>, BackupSummary), StorageError> {
    if passphrase.is_empty() {
        return Err(StorageError::PassphraseRequired);
    }
    if passphrase.chars().count() < 8 {
        return Err(StorageError::KdfError(
            "backup passphrase must be at least 8 characters".to_string(),
        ));
    }

    let storage_key = identity.derive_storage_key();
    let contacts = ContactStore::from_state_dir_with_key(state_dir, *storage_key).list()?;
    let chats = if include_chats {
        Some(collect_chat_history_map(state_dir, Some(&*storage_key))?)
    } else {
        None
    };
    let chat_peer_count = chats.as_ref().map(|m| m.len()).unwrap_or(0);
    let created_at = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);

    let summary = BackupSummary {
        display_name: identity.display_name.clone(),
        fingerprint: hex::encode(identity.fingerprint()),
        contact_count: contacts.len(),
        chat_peer_count,
        created_at,
    };

    let payload = BackupPayloadV1 {
        format_version: 1,
        created_at,
        identity: BackupIdentityV1 {
            ed25519_seed_hex: hex::encode(&*identity.ed25519_seed),
            ml_dsa_seed_hex: hex::encode(&*identity.ml_dsa_seed),
            iroh_secret_key_hex: hex::encode(&*identity.iroh_secret_key),
            pairing_psk_hex: hex::encode(&*identity.pairing_psk),
            display_name: identity.display_name.clone(),
        },
        contacts,
        chats,
    };

    let plaintext = Zeroizing::new(serde_json::to_vec(&payload)?);

    let mut salt = [0u8; 16];
    let mut nonce_bytes = [0u8; 12];
    getrandom::fill(&mut salt).map_err(|_| StorageError::RngFailure)?;
    getrandom::fill(&mut nonce_bytes).map_err(|_| StorageError::RngFailure)?;

    let params = ScryptParams::new(
        DEFAULT_SCRYPT_LOG_N,
        DEFAULT_SCRYPT_R,
        DEFAULT_SCRYPT_P,
        32,
    )
    .map_err(|e| StorageError::KdfError(e.to_string()))?;
    let mut derived_key = Zeroizing::new([0u8; 32]);
    scrypt(passphrase.as_bytes(), &salt, &params, &mut *derived_key)
        .map_err(|e| StorageError::KdfError(e.to_string()))?;

    let mut header = Vec::with_capacity(BACKUP_HEADER_LEN);
    header.extend_from_slice(BACKUP_MAGIC);
    header.push(DEFAULT_SCRYPT_LOG_N);
    header.extend_from_slice(&DEFAULT_SCRYPT_R.to_be_bytes());
    header.extend_from_slice(&DEFAULT_SCRYPT_P.to_be_bytes());
    header.extend_from_slice(&salt);
    header.extend_from_slice(&nonce_bytes);

    let key = Key::<Aes256Gcm>::try_from(derived_key.as_slice())
        .map_err(|_| StorageError::KdfError("invalid key size".to_string()))?;
    let cipher = Aes256Gcm::new(&key);
    let nonce = Nonce::try_from(nonce_bytes.as_slice())
        .map_err(|_| StorageError::KdfError("invalid nonce size".to_string()))?;

    let ciphertext = cipher
        .encrypt(
            &nonce,
            Payload {
                msg: &plaintext,
                aad: &header,
            },
        )
        .map_err(|_| StorageError::KdfError("AES-256-GCM encrypt failed".to_string()))?;

    let mut out = Vec::with_capacity(header.len() + ciphertext.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&ciphertext);

    Ok((out, summary))
}

/// Encrypts and atomically writes a `.p2pecho-backup` file to `out_path`.
pub fn export_encrypted_backup_to_file(
    state_dir: &Path,
    identity: &StoredIdentity,
    out_path: &Path,
    passphrase: &str,
    include_chats: bool,
) -> Result<BackupSummary, StorageError> {
    let (bytes, summary) = export_encrypted_backup(state_dir, identity, passphrase, include_chats)?;
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            ensure_state_dir(parent)?;
        }
    }
    atomic_write_secret_file(out_path, &bytes)?;
    Ok(summary)
}

fn validate_and_decode_backup(
    backup_bytes: &[u8],
    passphrase: &str,
) -> Result<ValidatedBackup, StorageError> {
    if passphrase.is_empty() {
        return Err(StorageError::PassphraseRequired);
    }
    if backup_bytes.len() < BACKUP_HEADER_LEN + 16 {
        return Err(StorageError::CorruptedIdentity("backup file too short"));
    }
    if &backup_bytes[..12] != BACKUP_MAGIC {
        return Err(StorageError::CorruptedIdentity(
            "invalid backup magic header",
        ));
    }

    let log_n = backup_bytes[12];
    let r = u32::from_be_bytes([
        backup_bytes[13],
        backup_bytes[14],
        backup_bytes[15],
        backup_bytes[16],
    ]);
    let p = u32::from_be_bytes([
        backup_bytes[17],
        backup_bytes[18],
        backup_bytes[19],
        backup_bytes[20],
    ]);

    if log_n == 0
        || log_n > MAX_BACKUP_SCRYPT_LOG_N
        || r == 0
        || r > MAX_BACKUP_SCRYPT_R
        || p == 0
        || p > MAX_BACKUP_SCRYPT_P
    {
        return Err(StorageError::KdfError(
            "backup scrypt parameters exceed safe bounds".to_string(),
        ));
    }

    let salt = &backup_bytes[21..37];
    let nonce_bytes = &backup_bytes[37..49];
    let header = &backup_bytes[..BACKUP_HEADER_LEN];
    let ciphertext = &backup_bytes[BACKUP_HEADER_LEN..];

    let params =
        ScryptParams::new(log_n, r, p, 32).map_err(|e| StorageError::KdfError(e.to_string()))?;
    let mut derived_key = Zeroizing::new([0u8; 32]);
    scrypt(passphrase.as_bytes(), salt, &params, &mut *derived_key)
        .map_err(|e| StorageError::KdfError(e.to_string()))?;

    let key = Key::<Aes256Gcm>::try_from(derived_key.as_slice())
        .map_err(|_| StorageError::KdfError("invalid key size".to_string()))?;
    let cipher = Aes256Gcm::new(&key);
    let nonce = Nonce::try_from(nonce_bytes)
        .map_err(|_| StorageError::KdfError("invalid nonce size".to_string()))?;

    let pt_vec = cipher
        .decrypt(
            &nonce,
            Payload {
                msg: ciphertext,
                aad: header,
            },
        )
        .map_err(|_| StorageError::InvalidPassphrase)?;
    let pt = Zeroizing::new(pt_vec);

    let payload: BackupPayloadV1 = serde_json::from_slice(&pt)?;
    if payload.format_version != 1 {
        return Err(StorageError::CorruptedIdentity(
            "unsupported backup format version",
        ));
    }

    let clean_name = payload.identity.display_name.trim();
    if clean_name.is_empty() {
        return Err(StorageError::CorruptedIdentity(
            "empty display_name in backup",
        ));
    }
    if u16::try_from(clean_name.len()).is_err() {
        return Err(StorageError::CorruptedIdentity(
            "display_name too long in backup",
        ));
    }

    let ed25519_seed =
        decode_zeroizing_hex_32(&payload.identity.ed25519_seed_hex, "ed25519_seed")?;
    let ml_dsa_seed = decode_zeroizing_hex_32(&payload.identity.ml_dsa_seed_hex, "ml_dsa_seed")?;
    let iroh_secret_key =
        decode_zeroizing_hex_32(&payload.identity.iroh_secret_key_hex, "iroh_secret_key")?;
    let pairing_psk = decode_zeroizing_hex_32(&payload.identity.pairing_psk_hex, "pairing_psk")?;

    let restored_identity = StoredIdentity {
        ed25519_seed,
        ml_dsa_seed,
        iroh_secret_key,
        pairing_psk,
        display_name: clean_name.to_string(),
    };

    for contact in &payload.contacts {
        if contact.name.trim().is_empty() {
            return Err(StorageError::CorruptedIdentity(
                "empty contact name in backup",
            ));
        }
        contact.psk_bytes()?;
        contact.peer_fingerprint_bytes()?;
        contact.endpoint_id_bytes()?;
        contact.endpoint_addr()?;
    }

    let normalized_chats = if let Some(ref raw_chats) = payload.chats {
        let mut map = BTreeMap::new();
        for (peer_fp, jsonl_content) in raw_chats {
            if peer_fp.len() != 64 || !peer_fp.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(StorageError::InvalidHex("peer_fingerprint"));
            }
            for line in jsonl_content.lines() {
                let trimmed = line.trim();
                if trimmed.is_empty() {
                    continue;
                }
                let _: crate::chat_store::ChatRecord = serde_json::from_str(trimmed)?;
            }
            let lower_fp = peer_fp.to_ascii_lowercase();
            if map.contains_key(&lower_fp) {
                return Err(StorageError::CorruptedIdentity(
                    "duplicate chat peer fingerprint in backup",
                ));
            }
            map.insert(lower_fp, jsonl_content.clone());
        }
        Some(map)
    } else {
        None
    };

    let summary = BackupSummary {
        display_name: restored_identity.display_name.clone(),
        fingerprint: hex::encode(restored_identity.fingerprint()),
        contact_count: payload.contacts.len(),
        chat_peer_count: normalized_chats.as_ref().map(|m| m.len()).unwrap_or(0),
        created_at: payload.created_at,
    };

    Ok(ValidatedBackup {
        identity: restored_identity,
        contacts: payload.contacts,
        chats: normalized_chats,
        summary,
    })
}

/// Decrypts, validates in memory, and atomically restores `identity.enc`, `contacts.json`, and
/// optional `<state_dir>/chats/<peer_fp>.jsonl` files into `state_dir`.
///
/// If decryption or validation fails at any step, existing files in `state_dir` are untouched.
pub fn import_encrypted_backup(
    state_dir: &Path,
    backup_bytes: &[u8],
    passphrase: &str,
) -> Result<(StoredIdentity, BackupSummary), StorageError> {
    let validated = validate_and_decode_backup(backup_bytes, passphrase)?;
    let storage_key = validated.identity.derive_storage_key();

    validated.identity.save_to_state_dir(state_dir, None)?;
    ContactStore::from_state_dir_with_key(state_dir, *storage_key)
        .replace_all(&validated.contacts)?;

    if let Some(ref chats_map) = validated.chats {
        ensure_state_dir(state_dir)?;
        let chats_dir = state_dir.join("chats");
        ensure_state_dir(&chats_dir)?;
        for entry in fs::read_dir(&chats_dir)? {
            let entry = entry?;
            if entry.file_type()?.is_file() {
                if let Some(name) = entry.file_name().to_str() {
                    if name.ends_with(".jsonl") {
                        fs::remove_file(entry.path())?;
                    }
                }
            }
        }
        for (peer_fp_lower, content) in chats_map {
            let mut records = Vec::new();
            for line in content.lines() {
                let trimmed = Zeroizing::new(line.trim().to_string());
                if trimmed.is_empty() {
                    continue;
                }
                let rec: crate::chat_store::ChatRecord = serde_json::from_str(&trimmed)?;
                records.push(rec);
            }
            crate::chat_store::write_chat_records_encrypted(
                state_dir,
                peer_fp_lower,
                &records,
                &*storage_key,
            )?;
        }
    }

    Ok((validated.identity, validated.summary))
}

/// Pending incoming one-way pair request stored encrypted in `<state_dir>/pair_requests.json`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingPairRequest {
    pub peer_fingerprint: String,
    pub peer_name: String,
    pub echo1: String,
    pub note: String,
    pub sas: String,
    pub created_at: u64,
    pub expires_at: u64,
}

/// Atomic encrypted store for pending one-way pair requests (`<state_dir>/pair_requests.json`).
#[derive(Clone, Debug)]
pub struct PendingPairStore {
    path: PathBuf,
    storage_key: Arc<RwLock<Option<Zeroizing<[u8; 32]>>>>,
}

impl PendingPairStore {
    /// Creates a `PendingPairStore` rooted at `<state_dir>/pair_requests.json` (plaintext until key is set).
    pub fn from_state_dir(state_dir: &Path) -> Self {
        Self {
            path: state_dir.join("pair_requests.json"),
            storage_key: Arc::new(RwLock::new(None)),
        }
    }

    /// Creates a `PendingPairStore` rooted at `<state_dir>/pair_requests.json` with a 256-bit AES-GCM storage key.
    pub fn from_state_dir_with_key(state_dir: &Path, mut key: [u8; 32]) -> Self {
        let z = Zeroizing::new(key);
        key.zeroize();
        Self {
            path: state_dir.join("pair_requests.json"),
            storage_key: Arc::new(RwLock::new(Some(z))),
        }
    }

    /// Updates the shared 256-bit AES-GCM storage key across all clones of this store.
    pub fn set_storage_key(&self, mut key: Option<[u8; 32]>) {
        let wrapped = key.take().map(|mut k| {
            let z = Zeroizing::new(k);
            k.zeroize();
            z
        });
        if let Ok(mut guard) = self.storage_key.write() {
            *guard = wrapped;
        }
    }

    fn current_storage_key(&self) -> Result<Option<Zeroizing<[u8; 32]>>, StorageError> {
        let guard = self.storage_key.read().map_err(|_| {
            StorageError::StorageEncryptionError("pending pair store key lock poisoned".to_string())
        })?;
        Ok(guard.clone())
    }

    fn now_secs() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0)
    }

    /// Returns the path to `pair_requests.json`.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Lists all non-expired pending pair requests sorted newest-first by `created_at`.
    /// Expired entries are pruned and persisted back to disk automatically.
    pub fn list(&self) -> Result<Vec<PendingPairRequest>, StorageError> {
        let mut records = self.load_raw()?;
        let now = Self::now_secs();
        let before = records.len();
        records.retain(|r| r.expires_at > now);
        records.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        if records.len() != before {
            self.save_all(&records)?;
        }
        Ok(records)
    }

    /// Inserts or updates a pending pair request deduplicated by `peer_fingerprint`.
    /// Returns `Ok(false)` without modifying disk state if the queue already holds
    /// `MAX_PENDING_PAIR_REQUESTS` distinct entries and `req.peer_fingerprint` is new.
    pub fn upsert(&self, req: PendingPairRequest) -> Result<bool, StorageError> {
        let mut records = self.list()?;
        if let Some(existing) = records
            .iter_mut()
            .find(|r| r.peer_fingerprint.eq_ignore_ascii_case(&req.peer_fingerprint))
        {
            *existing = req;
        } else {
            if records.len() >= MAX_PENDING_PAIR_REQUESTS {
                return Ok(false);
            }
            records.push(req);
        }
        records.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        self.save_all(&records)?;
        Ok(true)
    }

    /// Retrieves a non-expired pending pair request matching `fp_hex` (case-insensitive).
    pub fn get_by_fingerprint(&self, fp_hex: &str) -> Result<Option<PendingPairRequest>, StorageError> {
        let q = fp_hex.trim();
        let records = self.list()?;
        Ok(records
            .into_iter()
            .find(|r| r.peer_fingerprint.eq_ignore_ascii_case(q)))
    }

    /// Removes the pending pair request matching `fp_hex`. Returns `true` if removed.
    pub fn remove(&self, fp_hex: &str) -> Result<bool, StorageError> {
        let q = fp_hex.trim();
        let mut records = self.list()?;
        let before = records.len();
        records.retain(|r| !r.peer_fingerprint.eq_ignore_ascii_case(q));
        if records.len() != before {
            self.save_all(&records)?;
            return Ok(true);
        }
        Ok(false)
    }

    /// Clears all pending pair requests.
    pub fn clear_all(&self) -> Result<(), StorageError> {
        self.save_all(&[])
    }

    fn load_raw(&self) -> Result<Vec<PendingPairRequest>, StorageError> {
        if !self.path.exists() {
            return Ok(Vec::new());
        }
        let raw = Zeroizing::new(fs::read(&self.path)?);
        if raw.iter().all(|b| b.is_ascii_whitespace()) {
            return Ok(Vec::new());
        }
        let current_key = self.current_storage_key()?;
        if raw.starts_with(PAIR_REQ_ENC_MAGIC) {
            let Some(key_bytes) = current_key else {
                return Err(StorageError::StorageEncryptionError(
                    "missing storage key to decrypt pair_requests.json".to_string(),
                ));
            };
            if raw.len() < PAIR_REQ_ENC_HEADER_LEN + 16 {
                return Err(StorageError::StorageEncryptionError(
                    "encrypted pair_requests.json is truncated".to_string(),
                ));
            }
            let header = &raw[..PAIR_REQ_ENC_HEADER_LEN];
            let nonce_bytes = &raw[PAIR_REQ_ENC_MAGIC.len()..PAIR_REQ_ENC_HEADER_LEN];
            let ciphertext = &raw[PAIR_REQ_ENC_HEADER_LEN..];

            let mut aad = Vec::with_capacity(PAIR_REQ_ENC_HEADER_LEN + PAIR_REQ_ENC_AAD_SUFFIX.len());
            aad.extend_from_slice(header);
            aad.extend_from_slice(PAIR_REQ_ENC_AAD_SUFFIX);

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
                        "failed to decrypt or authenticate pair_requests.json".to_string(),
                    )
                })?;
            let pt = Zeroizing::new(pt_vec);
            let records: Vec<PendingPairRequest> = serde_json::from_slice(&pt)?;
            return Ok(records);
        }

        let records: Vec<PendingPairRequest> = serde_json::from_slice(&raw)?;
        if current_key.is_some() {
            self.save_all(&records)?;
        }
        Ok(records)
    }

    fn save_all(&self, records: &[PendingPairRequest]) -> Result<(), StorageError> {
        if let Some(parent) = self.path.parent() {
            if !parent.as_os_str().is_empty() {
                ensure_state_dir(parent)?;
            }
        }
        let json = Zeroizing::new(serde_json::to_vec_pretty(records)?);
        let output_bytes = if let Some(key_bytes) = self.current_storage_key()? {
            let mut nonce_bytes = [0u8; 12];
            getrandom::fill(&mut nonce_bytes).map_err(|_| StorageError::RngFailure)?;

            let mut header = Vec::with_capacity(PAIR_REQ_ENC_HEADER_LEN);
            header.extend_from_slice(PAIR_REQ_ENC_MAGIC);
            header.extend_from_slice(&nonce_bytes);

            let mut aad = Vec::with_capacity(PAIR_REQ_ENC_HEADER_LEN + PAIR_REQ_ENC_AAD_SUFFIX.len());
            aad.extend_from_slice(&header);
            aad.extend_from_slice(PAIR_REQ_ENC_AAD_SUFFIX);

            let key = Key::<Aes256Gcm>::try_from(key_bytes.as_slice()).map_err(|_| {
                StorageError::StorageEncryptionError("invalid AES-256-GCM key size".to_string())
            })?;
            let cipher = Aes256Gcm::new(&key);
            let nonce = Nonce::from_slice(&nonce_bytes);
            let ct = cipher
                .encrypt(
                    nonce,
                    Payload {
                        msg: json.as_slice(),
                        aad: &aad,
                    },
                )
                .map_err(|_| {
                    StorageError::StorageEncryptionError(
                        "failed to encrypt pair_requests.json".to_string(),
                    )
                })?;
            let mut out = Vec::with_capacity(header.len() + ct.len());
            out.extend_from_slice(&header);
            out.extend_from_slice(&ct);
            out
        } else {
            json.to_vec()
        };

        let tmp_name = format!(
            ".{}.{}.tmp",
            self.path
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or("pair_requests.json"),
            std::process::id()
        );
        let tmp_path = self.path.with_file_name(tmp_name);
        {
            let mut opts = OpenOptions::new();
            opts.write(true).create(true).truncate(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                opts.mode(0o600);
            }
            let mut f = opts.open(&tmp_path)?;
            f.write_all(&output_bytes)?;
            f.sync_all()?;
        }
        fs::rename(&tmp_path, &self.path)?;
        Ok(())
    }
}
