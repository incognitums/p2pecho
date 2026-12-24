//! Control Bi-Stream Wire Framing (`docs/spec.md §4.1`).
//!
//! Wire layout:
//! `[len: uint32 BE][type: uint8][payload]`
//! where `len` is the byte count of `[type: uint8][payload]` (`1 <= len <= MAX_FRAME_BYTES`).

use serde::{Deserialize, Serialize};
use std::fmt;
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// Maximum permitted frame body length (`type + payload`) = 1 MiB.
pub const MAX_FRAME_BYTES: usize = 1024 * 1024;

/// Maximum plaintext chunk size for streaming file transfers (`64 KiB`).
pub const FILE_CHUNK_SIZE: usize = 64 * 1024;

/// Maximum UTF-8 codepoints allowed in a one-way pair request greeting note.
pub const MAX_PAIR_NOTE_CHARS: usize = 120;

/// Truncates a note string safely by UTF-8 codepoint boundary to `MAX_PAIR_NOTE_CHARS`.
pub fn clamp_pair_note(note: &str) -> String {
    note.trim().chars().take(MAX_PAIR_NOTE_CHARS).collect()
}

/// Control stream frame type identifiers (`docs/spec.md §4.1`).
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameType {
    /// `0x01`: Initiator -> Responder PQ-Hybrid handshake initiation.
    HsInit = 0x01,
    /// `0x02`: Responder -> Initiator PQ-Hybrid handshake response.
    HsResp = 0x02,
    /// `0x03`: Encrypted call signaling (`RING`, `ACCEPT`, `REJECT`, `HANGUP`, `MUTE`).
    CallCtrl = 0x03,
    /// `0x04`: Encrypted UTF-8 chat message or file offer (in-call).
    ChatMsg = 0x04,
    /// `0x05`: Initiator -> Responder mid-call PQ-Hybrid rekey initiation.
    RekeyInit = 0x05,
    /// `0x06`: Responder -> Initiator mid-call PQ-Hybrid rekey response.
    RekeyResp = 0x06,
    /// `0x07`: Encrypted voice frame fallback over reliable stream.
    VoiceStream = 0x07,
    /// `0x08`: Direct silent PQ-Hybrid UTF-8 text message (no call ringing).
    DirectText = 0x08,
    /// `0x09`: Direct silent PQ-Hybrid file transfer metadata header.
    FileStart = 0x09,
    /// `0x0A`: Direct silent PQ-Hybrid encrypted file data chunk (`<= 64 KiB` plaintext).
    FileChunk = 0x0A,
    /// `0x0B`: Direct silent PQ-Hybrid file transfer completion & SHA-256 verification.
    FileEnd = 0x0B,
    /// `0x0C`: Direct silent PQ-Hybrid delivery/transfer acknowledgement.
    DirectAck = 0x0C,
    /// `0x0D`: Encrypted one-way pairing request sent after `HsResp`.
    PairRequest = 0x0D,
    /// `0x0E`: Encrypted acknowledgement from responder (`status` + `sas`).
    PairAck = 0x0E,
    /// `0x0F`: Encrypted acceptance callback from accepter back to requester.
    PairAccepted = 0x0F,
    /// `0x20`: Keep-alive / RTT probe request.
    Ping = 0x20,
    /// `0x21`: Keep-alive / RTT probe response.
    Pong = 0x21,
}

impl FrameType {
    /// Parses a wire frame type byte.
    pub fn from_u8(byte: u8) -> Result<Self, WireError> {
        match byte {
            0x01 => Ok(Self::HsInit),
            0x02 => Ok(Self::HsResp),
            0x03 => Ok(Self::CallCtrl),
            0x04 => Ok(Self::ChatMsg),
            0x05 => Ok(Self::RekeyInit),
            0x06 => Ok(Self::RekeyResp),
            0x07 => Ok(Self::VoiceStream),
            0x08 => Ok(Self::DirectText),
            0x09 => Ok(Self::FileStart),
            0x0A => Ok(Self::FileChunk),
            0x0B => Ok(Self::FileEnd),
            0x0C => Ok(Self::DirectAck),
            0x0D => Ok(Self::PairRequest),
            0x0E => Ok(Self::PairAck),
            0x0F => Ok(Self::PairAccepted),
            0x20 => Ok(Self::Ping),
            0x21 => Ok(Self::Pong),
            other => Err(WireError::UnknownFrameType(other)),
        }
    }

    /// Returns the wire byte representation of this frame type.
    #[inline]
    pub const fn as_u8(self) -> u8 {
        self as u8
    }
}

/// Encrypted payload for `FrameType::DirectText` (`0x08`). Supports full UTF-8 (Thai + Emoji)
/// and optional backward-compatible reply/quote metadata.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DirectTextPayload {
    pub id: String,
    pub text: String,
    pub ts: u64,
    #[serde(default, skip_serializing_if = "Option::is_none", rename = "replyToId")]
    pub reply_to_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none", rename = "replyToPreview")]
    pub reply_to_preview: Option<String>,
}

/// Encrypted metadata header payload for `FrameType::FileStart` (`0x09`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileStartPayload {
    pub id: String,
    pub name: String,
    pub size: u64,
    pub sha256: String,
    pub mime: String,
    pub ts: u64,
}

/// Encrypted completion payload for `FrameType::FileEnd` (`0x0B`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileEndPayload {
    pub id: String,
    pub sha256: String,
}

/// Encrypted acknowledgement payload for `FrameType::DirectAck` (`0x0C`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DirectAckPayload {
    pub id: String,
    pub ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

/// Encrypted payload for `FrameType::PairRequest` (`0x0D`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairRequestPayload {
    pub echo1: String,
    #[serde(default)]
    pub note: String,
}

/// Encrypted acknowledgement payload for `FrameType::PairAck` (`0x0E`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairAckPayload {
    /// One of: "pending", "already_paired", "queue_full".
    pub status: String,
    /// Deterministic 6-digit SAS formatted as "XXX-XXX".
    pub sas: String,
}

/// Encrypted acceptance callback payload for `FrameType::PairAccepted` (`0x0F`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairAcceptedPayload {
    pub accepter_name: String,
    pub accepter_fingerprint: String,
}

/// A decoded control stream frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub frame_type: FrameType,
    pub payload: Vec<u8>,
}

/// Errors produced during control stream framing and parsing.
#[derive(Debug)]
pub enum WireError {
    /// Clean end-of-file encountered at a frame boundary (0 bytes read of length header).
    CleanEof,
    /// Stream closed unexpectedly mid-header or mid-payload.
    UnexpectedEof,
    /// Frame declared `len == 0`, which cannot hold even a 1-byte `type` field.
    ZeroLengthFrame,
    /// Frame declared `len > MAX_FRAME_BYTES` (1 MiB).
    FrameTooLarge { len: usize, max: usize },
    /// Unrecognized frame type byte.
    UnknownFrameType(u8),
    /// Underlying async I/O error.
    Io(io::Error),
}

impl fmt::Display for WireError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::CleanEof => write!(f, "clean EOF on control stream"),
            Self::UnexpectedEof => write!(f, "unexpected EOF while reading frame"),
            Self::ZeroLengthFrame => write!(f, "invalid zero-length frame"),
            Self::FrameTooLarge { len, max } => {
                write!(f, "frame length {} exceeds MAX_FRAME_BYTES ({})", len, max)
            }
            Self::UnknownFrameType(t) => write!(f, "unknown frame type: 0x{:02x}", t),
            Self::Io(e) => write!(f, "wire I/O error: {}", e),
        }
    }
}

impl std::error::Error for WireError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(e) => Some(e),
            _ => None,
        }
    }
}

impl From<io::Error> for WireError {
    fn from(err: io::Error) -> Self {
        if err.kind() == io::ErrorKind::UnexpectedEof {
            Self::UnexpectedEof
        } else {
            Self::Io(err)
        }
    }
}

/// Writes one length-prefixed frame `[len: u32 BE][type: u8][payload]` to `writer` and flushes.
pub async fn write_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    frame_type: FrameType,
    payload: &[u8],
) -> Result<(), WireError> {
    let body_len = 1usize
        .checked_add(payload.len())
        .ok_or(WireError::FrameTooLarge {
            len: usize::MAX,
            max: MAX_FRAME_BYTES,
        })?;
    if body_len > MAX_FRAME_BYTES {
        return Err(WireError::FrameTooLarge {
            len: body_len,
            max: MAX_FRAME_BYTES,
        });
    }
    let len_u32 = u32::try_from(body_len).map_err(|_| WireError::FrameTooLarge {
        len: body_len,
        max: MAX_FRAME_BYTES,
    })?;

    writer.write_all(&len_u32.to_be_bytes()).await?;
    writer.write_all(&[frame_type.as_u8()]).await?;
    if !payload.is_empty() {
        writer.write_all(payload).await?;
    }
    writer.flush().await?;
    Ok(())
}

/// Reads one length-prefixed frame `[len: u32 BE][type: u8][payload]` from `reader`.
///
/// Returns `Err(WireError::CleanEof)` if the stream closes cleanly on a frame boundary
/// before any length bytes are read.
pub async fn read_frame<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Frame, WireError> {
    let mut len_buf = [0u8; 4];
    let first_read = reader.read(&mut len_buf[..1]).await.map_err(WireError::Io)?;
    if first_read == 0 {
        return Err(WireError::CleanEof);
    }
    reader.read_exact(&mut len_buf[1..]).await?;

    let body_len = u32::from_be_bytes(len_buf) as usize;
    if body_len == 0 {
        return Err(WireError::ZeroLengthFrame);
    }
    if body_len > MAX_FRAME_BYTES {
        return Err(WireError::FrameTooLarge {
            len: body_len,
            max: MAX_FRAME_BYTES,
        });
    }

    let mut body = vec![0u8; body_len];
    reader.read_exact(&mut body).await?;

    let frame_type = FrameType::from_u8(body[0])?;
    let payload = body.split_off(1);

    Ok(Frame {
        frame_type,
        payload,
    })
}
