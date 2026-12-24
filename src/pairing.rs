//! Out-of-band `ECHO1.` pairing bundle encoding/decoding and compact terminal QR rendering.

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use hkdf::Hkdf;
use iroh::{EndpointAddr, EndpointId};
use qrcode::{Color, EcLevel, QrCode};
use sha2::Sha256;
use std::fmt;
use std::net::SocketAddr;
use zeroize::Zeroizing;

/// Human-readable URI prefix for `p2pecho` v1 pairing bundles.
pub const PAIRING_PREFIX: &str = "ECHO1.";

/// Supported pairing bundle schema version.
pub const PAIRING_VERSION: u8 = 1;

/// Errors produced when encoding, decoding, or rendering `ECHO1.` pairing bundles.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairingError {
    InvalidPrefix,
    EmptyPayload,
    InvalidBase64,
    UnsupportedVersion(u8),
    InvalidFieldLength(&'static str),
    InvalidFieldValue(&'static str),
    InvalidUtf8(&'static str),
    InvalidEndpointId(String),
    InvalidDirectAddr(String),
    QrError(String),
}

impl fmt::Display for PairingError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidPrefix => write!(f, "pairing code must start with '{}'", PAIRING_PREFIX),
            Self::EmptyPayload => write!(f, "pairing code payload is empty"),
            Self::InvalidBase64 => write!(f, "invalid URL-safe base64 payload in pairing code"),
            Self::UnsupportedVersion(v) => write!(f, "unsupported pairing bundle version: {}", v),
            Self::InvalidFieldLength(field) => {
                write!(f, "invalid or truncated field length in pairing bundle: {}", field)
            }
            Self::InvalidFieldValue(field) => {
                write!(f, "invalid field tag/value in pairing bundle: {}", field)
            }
            Self::InvalidUtf8(field) => {
                write!(f, "invalid UTF-8 string in pairing bundle field: {}", field)
            }
            Self::InvalidEndpointId(e) => write!(f, "invalid iroh EndpointId: {}", e),
            Self::InvalidDirectAddr(e) => write!(f, "invalid direct socket address: {}", e),
            Self::QrError(e) => write!(f, "QR code generation failed: {}", e),
        }
    }
}

impl std::error::Error for PairingError {}

/// Out-of-band pairing payload exchanged via `ECHO1.<payload>` string or terminal QR code.
#[derive(Clone, PartialEq, Eq)]
pub struct PairingBundle {
    pub v: u8,
    pub psk: [u8; 32],
    pub peer_fingerprint: [u8; 32],
    pub endpoint_id: [u8; 32],
    pub direct_addr: Option<String>,
    pub name: String,
}

impl fmt::Debug for PairingBundle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PairingBundle")
            .field("v", &self.v)
            .field("psk", &"[REDACTED]")
            .field("peer_fingerprint", &hex::encode(self.peer_fingerprint))
            .field("endpoint_id", &hex::encode(self.endpoint_id))
            .field("direct_addr", &self.direct_addr)
            .field("name", &self.name)
            .finish()
    }
}

impl PairingBundle {
    /// Creates a new `v = 1` `PairingBundle`.
    pub fn new(
        psk: [u8; 32],
        peer_fingerprint: [u8; 32],
        endpoint_id: [u8; 32],
        direct_addr: Option<String>,
        name: impl Into<String>,
    ) -> Self {
        Self {
            v: PAIRING_VERSION,
            psk,
            peer_fingerprint,
            endpoint_id,
            direct_addr,
            name: name.into(),
        }
    }

    /// Encodes this bundle into a compact `ECHO1.<url-safe-base64>` string.
    pub fn encode(&self) -> Result<String, PairingError> {
        if self.v != PAIRING_VERSION {
            return Err(PairingError::UnsupportedVersion(self.v));
        }

        let addr_opt = self
            .direct_addr
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        let addr_len = match addr_opt {
            Some(addr) => u16::try_from(addr.len())
                .map_err(|_| PairingError::InvalidFieldLength("direct_addr"))?,
            None => 0,
        };
        let name_len = u16::try_from(self.name.len())
            .map_err(|_| PairingError::InvalidFieldLength("name"))?;

        let total_len = 1
            + 32
            + 32
            + 32
            + 1
            + if addr_opt.is_some() {
                2 + addr_len as usize
            } else {
                0
            }
            + 2
            + name_len as usize;
        let mut buf = Vec::with_capacity(total_len);
        buf.push(self.v);
        buf.extend_from_slice(&self.psk);
        buf.extend_from_slice(&self.peer_fingerprint);
        buf.extend_from_slice(&self.endpoint_id);

        match addr_opt {
            Some(addr) => {
                buf.push(0x01);
                buf.extend_from_slice(&addr_len.to_be_bytes());
                buf.extend_from_slice(addr.as_bytes());
            }
            None => {
                buf.push(0x00);
            }
        }

        buf.extend_from_slice(&name_len.to_be_bytes());
        buf.extend_from_slice(self.name.as_bytes());

        let payload = URL_SAFE_NO_PAD.encode(&buf);
        Ok(format!("{}{}", PAIRING_PREFIX, payload))
    }

    /// Decodes and validates a `ECHO1.<url-safe-base64>` pairing string.
    pub fn decode(encoded: &str) -> Result<Self, PairingError> {
        let trimmed = encoded.trim();
        let payload_b64 = trimmed
            .strip_prefix(PAIRING_PREFIX)
            .ok_or(PairingError::InvalidPrefix)?;
        if payload_b64.is_empty() {
            return Err(PairingError::EmptyPayload);
        }

        let raw = URL_SAFE_NO_PAD
            .decode(payload_b64)
            .map_err(|_| PairingError::InvalidBase64)?;

        // Minimum header: v (1) + psk (32) + peer_fingerprint (32) + endpoint_id (32) + has_addr (1) + name_len (2) = 100 bytes
        if raw.len() < 100 {
            return Err(PairingError::InvalidFieldLength("bundle header"));
        }

        let v = raw[0];
        if v != PAIRING_VERSION {
            return Err(PairingError::UnsupportedVersion(v));
        }

        let mut psk = [0u8; 32];
        psk.copy_from_slice(&raw[1..33]);

        let mut peer_fingerprint = [0u8; 32];
        peer_fingerprint.copy_from_slice(&raw[33..65]);

        let mut endpoint_id = [0u8; 32];
        endpoint_id.copy_from_slice(&raw[65..97]);

        let mut pos = 97usize;
        let has_addr = raw[pos];
        pos += 1;

        let direct_addr = match has_addr {
            0x00 => None,
            0x01 => {
                if pos + 2 > raw.len() {
                    return Err(PairingError::InvalidFieldLength("direct_addr length"));
                }
                let addr_len = u16::from_be_bytes([raw[pos], raw[pos + 1]]) as usize;
                pos += 2;
                if addr_len == 0 || pos + addr_len > raw.len() {
                    return Err(PairingError::InvalidFieldLength("direct_addr"));
                }
                let addr_str = String::from_utf8(raw[pos..pos + addr_len].to_vec())
                    .map_err(|_| PairingError::InvalidUtf8("direct_addr"))?;
                pos += addr_len;
                Some(addr_str)
            }
            _ => return Err(PairingError::InvalidFieldValue("direct_addr flag")),
        };

        if pos + 2 > raw.len() {
            return Err(PairingError::InvalidFieldLength("name length"));
        }
        let name_len = u16::from_be_bytes([raw[pos], raw[pos + 1]]) as usize;
        pos += 2;

        if pos + name_len != raw.len() {
            return Err(PairingError::InvalidFieldLength("name / trailing bytes"));
        }
        let name = String::from_utf8(raw[pos..pos + name_len].to_vec())
            .map_err(|_| PairingError::InvalidUtf8("name"))?;

        Ok(Self {
            v,
            psk,
            peer_fingerprint,
            endpoint_id,
            direct_addr,
            name,
        })
    }

    /// Converts `endpoint_id` bytes into an `iroh::EndpointId`.
    pub fn iroh_endpoint_id(&self) -> Result<EndpointId, PairingError> {
        EndpointId::from_bytes(&self.endpoint_id)
            .map_err(|e| PairingError::InvalidEndpointId(e.to_string()))
    }

    /// Builds an `iroh::EndpointAddr` combining `endpoint_id` and optional `direct_addr` LAN hint.
    pub fn iroh_endpoint_addr(&self) -> Result<EndpointAddr, PairingError> {
        let id = self.iroh_endpoint_id()?;
        let mut addr = EndpointAddr::new(id);
        if let Some(ref raw_sock) = self.direct_addr {
            let sock: SocketAddr = raw_sock
                .parse()
                .map_err(|e| PairingError::InvalidDirectAddr(format!("{}: {}", raw_sock, e)))?;
            addr = addr.with_ip_addr(sock);
        }
        Ok(addr)
    }
}

/// Renders `data` into a compact Unicode half-block QR string (`▀`, `▄`, `█`, ` `)
/// with 1-module horizontal width and a 1-module quiet zone so it fits cleanly in terminals.
pub fn render_terminal_qr(data: &str) -> Result<String, PairingError> {
    if data.is_empty() {
        return Err(PairingError::EmptyPayload);
    }
    let code = QrCode::with_error_correction_level(data.as_bytes(), EcLevel::L)
        .map_err(|e| PairingError::QrError(e.to_string()))?;
    let width = code.width();
    let quiet = 1usize;
    let total = width + quiet * 2;
    let colors = code.to_colors();

    let is_dark = |x: usize, y: usize| -> bool {
        if x < quiet || y < quiet || x >= quiet + width || y >= quiet + width {
            false
        } else {
            colors[(y - quiet) * width + (x - quiet)] == Color::Dark
        }
    };

    let mut out = String::new();
    let mut y = 0usize;
    while y < total {
        for x in 0..total {
            let top = is_dark(x, y);
            let bot = if y + 1 < total {
                is_dark(x, y + 1)
            } else {
                false
            };
            let ch = match (top, bot) {
                (true, true) => '█',
                (true, false) => '▀',
                (false, true) => '▄',
                (false, false) => ' ',
            };
            out.push(ch);
        }
        if y + 2 < total {
            out.push('\n');
        }
        y += 2;
    }
    Ok(out)
}

/// Computes a deterministic, order-independent 6-digit Short Authentication String (`"XXX-XXX"`)
/// from both peers' hybrid identity fingerprints and `pairing_psk` values using HKDF-SHA256.
pub fn compute_pair_sas(
    fp_a: &[u8; 32],
    psk_a: &[u8; 32],
    fp_b: &[u8; 32],
    psk_b: &[u8; 32],
) -> String {
    let ((low_fp, low_psk), (high_fp, high_psk)) = if fp_a <= fp_b {
        ((fp_a, psk_a), (fp_b, psk_b))
    } else {
        ((fp_b, psk_b), (fp_a, psk_a))
    };
    let mut ikm = Zeroizing::new([0u8; 128]);
    ikm[0..32].copy_from_slice(low_fp);
    ikm[32..64].copy_from_slice(low_psk);
    ikm[64..96].copy_from_slice(high_fp);
    ikm[96..128].copy_from_slice(high_psk);

    let hk = Hkdf::<Sha256>::new(Some(b"p2pecho-pair-sas-v1"), &*ikm);
    let mut okm = [0u8; 4];
    hk.expand(b"sas-6-digit", &mut okm)
        .expect("4-byte HKDF-SHA256 output length is always valid");
    let code = u32::from_be_bytes(okm) % 1_000_000;
    format!("{:03}-{:03}", code / 1000, code % 1000)
}
