//! Native `iroh` QUIC P2P transport for `p2pecho` (`docs/spec.md §3.1`).
//!
//! Configures `iroh::Endpoint` with ALPN `b"p2pecho/1"`, bidirectional reliable control
//! streams (`QuicBiStream`), and RFC 9221 QUIC Unreliable Datagrams (`send_datagram` /
//! `read_datagram`) for low-latency encrypted voice frames.

use crate::pq_crypto::{
    CryptoError, HsInitMessage, HsRespMessage, IdentityKeypair, PqHandshakeInitiator,
    PqHandshakeResponder, SessionCipher,
};
use crate::wire::{read_frame, write_frame, FrameType, WireError};
use bytes::Bytes;
use iroh::endpoint::{presets, Connection, Incoming, QuicTransportConfig, RecvStream, SendStream};
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, Watcher};
use std::fmt;
use std::io;
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};
use std::pin::Pin;
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

/// Application-Layer Protocol Negotiation identifier for `p2pecho` QUIC sessions.
pub const P2PECHO_ALPN: &[u8] = b"p2pecho/1";

/// Maximum time allowed for an unauthenticated incoming QUIC handshake to complete.
pub const DEFAULT_QUIC_ACCEPT_TIMEOUT: Duration = Duration::from_secs(15);

/// Transport-level errors over `iroh` QUIC.
#[derive(Debug)]
pub enum TransportError {
    Bind(String),
    Connect(String),
    Accept(String),
    Stream(String),
    Datagram(String),
    Wire(WireError),
    Crypto(CryptoError),
    UnexpectedFrame { expected: FrameType, got: FrameType },
}

impl fmt::Display for TransportError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Bind(e) => write!(f, "iroh endpoint bind failed: {}", e),
            Self::Connect(e) => write!(f, "iroh connect failed: {}", e),
            Self::Accept(e) => write!(f, "iroh accept failed: {}", e),
            Self::Stream(e) => write!(f, "QUIC stream error: {}", e),
            Self::Datagram(e) => write!(f, "QUIC datagram error: {}", e),
            Self::Wire(e) => write!(f, "wire framing error: {}", e),
            Self::Crypto(e) => write!(f, "PQ-hybrid crypto error: {}", e),
            Self::UnexpectedFrame { expected, got } => {
                write!(
                    f,
                    "unexpected control frame: expected {:?}, got {:?}",
                    expected, got
                )
            }
        }
    }
}

impl std::error::Error for TransportError {}

impl From<WireError> for TransportError {
    fn from(e: WireError) -> Self {
        Self::Wire(e)
    }
}

impl From<CryptoError> for TransportError {
    fn from(e: CryptoError) -> Self {
        Self::Crypto(e)
    }
}

fn tuned_quic_transport_config() -> QuicTransportConfig {
    QuicTransportConfig::builder()
        .datagram_receive_buffer_size(Some(1024 * 1024))
        .datagram_send_buffer_size(1024 * 1024)
        .build()
}

/// Duplex wrapper bridging `iroh` QUIC `SendStream` and `RecvStream` into `AsyncRead + AsyncWrite`.
pub struct QuicBiStream {
    pub send: SendStream,
    pub recv: RecvStream,
}

impl AsyncRead for QuicBiStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.recv).poll_read(cx, buf)
    }
}

impl AsyncWrite for QuicBiStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.send)
            .poll_write(cx, buf)
            .map_err(|e| io::Error::new(io::ErrorKind::BrokenPipe, e.to_string()))
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.send)
            .poll_flush(cx)
            .map_err(|e| io::Error::new(io::ErrorKind::BrokenPipe, e.to_string()))
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Poll::Ready(
            self.send
                .finish()
                .map_err(|e| io::Error::new(io::ErrorKind::BrokenPipe, e.to_string())),
        )
    }
}

/// Local `iroh::Endpoint` wrapper configured for ALPN `p2pecho/1` and QUIC datagrams.
#[derive(Clone)]
pub struct TalkEndpoint {
    endpoint: Endpoint,
}

/// Validates and normalizes a custom `iroh-relay` HTTP/HTTPS URL.
pub fn normalize_custom_relay_url(raw: &str) -> Result<RelayUrl, TransportError> {
    let cleaned = raw.trim();
    if cleaned.is_empty() {
        return Err(TransportError::Bind("custom relay URL must not be empty".to_string()));
    }
    let has_http = cleaned.starts_with("http://");
    let has_https = cleaned.starts_with("https://");
    if !has_http && !has_https {
        return Err(TransportError::Bind(
            "custom relay URL must use http:// or https:// scheme".to_string(),
        ));
    }
    let after_scheme = if has_https {
        &cleaned["https://".len()..]
    } else {
        &cleaned["http://".len()..]
    };
    let host_part = after_scheme
        .split(['/', '?', '#'])
        .next()
        .unwrap_or("")
        .trim();
    if host_part.is_empty() {
        return Err(TransportError::Bind(
            "custom relay URL must include a non-empty host".to_string(),
        ));
    }
    cleaned
        .parse::<RelayUrl>()
        .map_err(|e| TransportError::Bind(format!("invalid custom relay URL '{}': {}", cleaned, e)))
}

/// Pending incoming QUIC handshake decoupled from the accept loop so slow or malformed
/// peers cannot block subsequent valid connections.
pub struct TalkIncoming {
    incoming: Incoming,
}

impl TalkIncoming {
    /// Completes the incoming QUIC handshake bounded by [`DEFAULT_QUIC_ACCEPT_TIMEOUT`].
    pub async fn finish(self) -> Result<TalkConnection, TransportError> {
        let conn = tokio::time::timeout(DEFAULT_QUIC_ACCEPT_TIMEOUT, self.incoming)
            .await
            .map_err(|_| TransportError::Accept("incoming QUIC handshake timed out".to_string()))?
            .map_err(|e| TransportError::Accept(e.to_string()))?;
        Ok(TalkConnection { conn })
    }
}

impl TalkEndpoint {
    /// Binds a new `iroh::Endpoint` with a fresh random `SecretKey` and `P2PECHO_ALPN`.
    pub async fn bind() -> Result<Self, TransportError> {
        let mut seed = [0u8; 32];
        getrandom::fill(&mut seed).map_err(|e| TransportError::Bind(e.to_string()))?;
        Self::bind_with_secret_key(SecretKey::from_bytes(&seed)).await
    }

    /// Binds a new `iroh::Endpoint` with an explicit `SecretKey` and `P2PECHO_ALPN`.
    pub async fn bind_with_secret_key(secret_key: SecretKey) -> Result<Self, TransportError> {
        Self::bind_with_secret_key_and_relay(secret_key, None).await
    }

    /// Binds a new `iroh::Endpoint` with an explicit `SecretKey`, optional custom `iroh-relay`
    /// URL (`http://` or `https://`), and `P2PECHO_ALPN`.
    pub async fn bind_with_secret_key_and_relay(
        secret_key: SecretKey,
        custom_relay_url: Option<&str>,
    ) -> Result<Self, TransportError> {
        let custom_url: Option<RelayUrl> = match custom_relay_url {
            Some(raw) if !raw.trim().is_empty() => Some(normalize_custom_relay_url(raw)?),
            _ => None,
        };
        let mut builder = Endpoint::builder(presets::N0);
        if let Some(relay_url) = custom_url {
            builder = builder.relay_mode(RelayMode::custom([relay_url]));
        }
        let endpoint = builder
            .secret_key(secret_key)
            .alpns(vec![P2PECHO_ALPN.to_vec()])
            .transport_config(tuned_quic_transport_config())
            .bind()
            .await
            .map_err(|e| TransportError::Bind(e.to_string()))?;
        Ok(Self { endpoint })
    }

    /// Returns the local `EndpointId`.
    pub fn id(&self) -> EndpointId {
        self.endpoint.id()
    }

    /// Returns the local `EndpointAddr` (including loopback/bound IP addresses for direct dialing).
    pub async fn addr(&self) -> EndpointAddr {
        let _ = tokio::time::timeout(Duration::from_millis(300), self.endpoint.online()).await;
        let mut ep_addr = self.endpoint.addr();
        let existing_ips: Vec<SocketAddr> = ep_addr.ip_addrs().copied().collect();
        for sock in &existing_ips {
            if sock.ip().is_unspecified() {
                let loopback = if sock.is_ipv6() {
                    SocketAddr::from((Ipv6Addr::LOCALHOST, sock.port()))
                } else {
                    SocketAddr::from((Ipv4Addr::LOCALHOST, sock.port()))
                };
                ep_addr = ep_addr.with_ip_addr(loopback);
            }
        }
        ep_addr
    }

    /// Dials a remote peer's `EndpointAddr` using ALPN `b"p2pecho/1"`.
    pub async fn connect(&self, remote_addr: EndpointAddr) -> Result<TalkConnection, TransportError> {
        let conn = self
            .endpoint
            .connect(remote_addr, P2PECHO_ALPN)
            .await
            .map_err(|e| TransportError::Connect(e.to_string()))?;
        Ok(TalkConnection { conn })
    }

    /// Accepts the next incoming QUIC handshake handle without waiting for the handshake
    /// itself to complete. Call [`TalkIncoming::finish`] in a bounded worker task.
    pub async fn accept_incoming(&self) -> Result<TalkIncoming, TransportError> {
        let incoming = self
            .endpoint
            .accept()
            .await
            .ok_or_else(|| TransportError::Accept("endpoint closed".to_string()))?;
        Ok(TalkIncoming { incoming })
    }

    /// Accepts one incoming `p2pecho/1` QUIC connection.
    pub async fn accept(&self) -> Result<TalkConnection, TransportError> {
        self.accept_incoming().await?.finish().await
    }

    /// Gracefully closes the underlying `iroh::Endpoint`.
    pub async fn close(&self) {
        self.endpoint.close().await;
    }

    /// Notifies `iroh` that the host network may have changed (e.g. Android Wi-Fi/cellular switch).
    pub async fn network_change(&self) {
        self.endpoint.network_change().await;
    }

    /// Returns a snapshot of the endpoint's home relay connection status and bound UDP sockets.
    pub fn relay_health(&self) -> RelayHealthSnapshot {
        let statuses = self.endpoint.home_relay_status().get();
        let connected = statuses.iter().any(|s| s.is_connected());
        let relay_url = statuses
            .iter()
            .find(|s| s.is_connected())
            .or_else(|| statuses.first())
            .map(|s| s.url().to_string());
        let last_error = if connected {
            None
        } else {
            statuses
                .iter()
                .find_map(|s| s.last_error().map(|e| e.to_string()))
        };
        let bound_addrs = self
            .endpoint
            .bound_sockets()
            .into_iter()
            .map(|a| a.to_string())
            .collect();
        RelayHealthSnapshot {
            connected,
            relay_url,
            last_error,
            bound_addrs,
        }
    }
}

/// Live snapshot of `iroh` home-relay connectivity and bound local sockets.
#[derive(Clone, Debug)]
pub struct RelayHealthSnapshot {
    pub connected: bool,
    pub relay_url: Option<String>,
    pub last_error: Option<String>,
    pub bound_addrs: Vec<String>,
}

/// Active `iroh` QUIC connection supporting control bi-streams and unreliable voice datagrams.
#[derive(Clone)]
pub struct TalkConnection {
    conn: Connection,
}

impl TalkConnection {
    /// Waits until the underlying QUIC connection is closed by either peer.
    pub async fn wait_closed(&self) {
        let _ = self.conn.closed().await;
    }
}

/// Active QUIC path classification (`DIRECT` IP vs `RELAY`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RouteKind {
    Direct,
    Relay,
    Unknown,
}

impl fmt::Display for RouteKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Direct => write!(f, "DIRECT"),
            Self::Relay => write!(f, "RELAY"),
            Self::Unknown => write!(f, "UNKNOWN"),
        }
    }
}

/// Snapshot of the currently selected `iroh` QUIC network path.
#[derive(Clone, Debug, PartialEq)]
pub struct RouteStatus {
    pub kind: RouteKind,
    pub remote_addr: String,
    pub rtt_ms: Option<f64>,
}

impl fmt::Display for RouteStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.rtt_ms {
            Some(rtt) => write!(f, "{} (remote={}, rtt={:.1}ms)", self.kind, self.remote_addr, rtt),
            None => write!(f, "{} (remote={})", self.kind, self.remote_addr),
        }
    }
}

impl TalkConnection {
    /// Returns a reference to the underlying `iroh::endpoint::Connection`.
    pub fn connection(&self) -> &Connection {
        &self.conn
    }

    /// Inspects the active selected path (`DIRECT` vs `RELAY` + RTT) on this `iroh` connection.
    pub fn route_status(&self) -> RouteStatus {
        let paths = self.conn.paths();
        if let Some(selected) = paths.iter().find(|p| p.is_selected()).or_else(|| paths.iter().next()) {
            let kind = if selected.is_ip() {
                RouteKind::Direct
            } else if selected.is_relay() {
                RouteKind::Relay
            } else {
                RouteKind::Unknown
            };
            let rtt_ms = Some(selected.rtt().as_secs_f64() * 1000.0);
            RouteStatus {
                kind,
                remote_addr: selected.remote_addr().to_string(),
                rtt_ms,
            }
        } else {
            RouteStatus {
                kind: RouteKind::Unknown,
                remote_addr: "none".to_string(),
                rtt_ms: None,
            }
        }
    }

    /// Returns the remote peer's `EndpointId`.
    pub fn remote_id(&self) -> EndpointId {
        self.conn.remote_id()
    }

    /// Opens a reliable bidirectional control stream.
    pub async fn open_control_stream(&self) -> Result<QuicBiStream, TransportError> {
        let (send, recv) = self
            .conn
            .open_bi()
            .await
            .map_err(|e| TransportError::Stream(e.to_string()))?;
        Ok(QuicBiStream { send, recv })
    }

    /// Accepts an incoming reliable bidirectional control stream.
    pub async fn accept_control_stream(&self) -> Result<QuicBiStream, TransportError> {
        let (send, recv) = self
            .conn
            .accept_bi()
            .await
            .map_err(|e| TransportError::Stream(e.to_string()))?;
        Ok(QuicBiStream { send, recv })
    }

    /// Reports the maximum datagram payload size negotiated on this QUIC connection, if supported.
    pub fn max_datagram_size(&self) -> Option<usize> {
        self.conn.max_datagram_size()
    }

    /// Sends one QUIC Unreliable Datagram (RFC 9221) carrying an encrypted voice frame.
    pub fn send_voice_datagram(&self, datagram: Bytes) -> Result<(), TransportError> {
        self.conn
            .send_datagram(datagram)
            .map_err(|e| TransportError::Datagram(e.to_string()))
    }

    /// Receives one QUIC Unreliable Datagram (RFC 9221) from the remote peer.
    pub async fn recv_voice_datagram(&self) -> Result<Bytes, TransportError> {
        self.conn
            .read_datagram()
            .await
            .map_err(|e| TransportError::Datagram(e.to_string()))
    }

    /// Executes the Initiator side of the PQ-Hybrid Handshake over `stream`.
    pub async fn handshake_initiator(
        &self,
        stream: &mut QuicBiStream,
        identity: IdentityKeypair,
        expected_peer_fingerprint: [u8; 32],
        psk: [u8; 32],
    ) -> Result<SessionCipher, TransportError> {
        let hs = PqHandshakeInitiator::new(identity, expected_peer_fingerprint, psk)?;
        let init_bytes = hs.init_message().encode();
        write_frame(stream, FrameType::HsInit, &init_bytes).await?;

        let frame = read_frame(stream).await?;
        if frame.frame_type != FrameType::HsResp {
            return Err(TransportError::UnexpectedFrame {
                expected: FrameType::HsResp,
                got: frame.frame_type,
            });
        }
        let resp_msg = HsRespMessage::decode(&frame.payload)?;
        let cipher = hs.finish(&resp_msg)?;
        Ok(cipher)
    }

    /// Executes the Responder side of the PQ-Hybrid Handshake over `stream`.
    pub async fn handshake_responder(
        &self,
        stream: &mut QuicBiStream,
        identity: IdentityKeypair,
        expected_peer_fingerprint: [u8; 32],
        psk: [u8; 32],
    ) -> Result<SessionCipher, TransportError> {
        let frame = read_frame(stream).await?;
        if frame.frame_type != FrameType::HsInit {
            return Err(TransportError::UnexpectedFrame {
                expected: FrameType::HsInit,
                got: frame.frame_type,
            });
        }
        let init_msg = HsInitMessage::decode(&frame.payload)?;
        let responder = PqHandshakeResponder::new(identity, expected_peer_fingerprint, psk);
        let (resp_msg, cipher) = responder.respond(&init_msg)?;
        write_frame(stream, FrameType::HsResp, &resp_msg.encode()).await?;
        Ok(cipher)
    }
}
