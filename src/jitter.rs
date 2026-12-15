//! Adaptive jitter buffer for 20 ms voice frames and pluggable `VoiceCodec` trait.

use std::collections::BTreeMap;
use std::fmt;

/// Default target playout delay in 20 ms frames (`3 * 20 ms = 60 ms`).
pub const DEFAULT_TARGET_DELAY_FRAMES: usize = 3;

/// Default maximum frame capacity in the jitter buffer (`64 * 20 ms = 1.28 s`).
pub const DEFAULT_MAX_CAPACITY: usize = 64;

/// Default sample rate in Hz for narrow/wideband PCM16 (`16 kHz`).
pub const DEFAULT_SAMPLE_RATE_HZ: u32 = 16_000;

/// Default samples per 20 ms frame at 16 kHz (`320` samples = `640` bytes PCM16 LE).
pub const DEFAULT_FRAME_SAMPLES: usize = 320;

/// Default Opus target voice bitrate in bits per second (`24 kbps`).
pub const DEFAULT_OPUS_BITRATE_BPS: i32 = 24_000;

/// Result of attempting to pop the next 20 ms playout frame from [`JitterBuffer`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum JitterPop {
    /// Next sequential encoded voice frame is ready for decoding/playback.
    Frame(Vec<u8>),
    /// Buffer is still filling to `target_delay_frames` (or drained at stream boundary).
    Buffering,
    /// Expected sequence number was lost while newer frames are buffered; trigger PLC.
    Missing,
}

/// Cumulative packet ordering, drop, and PLC counters tracked by [`JitterBuffer`].
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct JitterStats {
    pub received: u64,
    pub reordered: u64,
    pub dropped_late: u64,
    pub dropped_dup: u64,
    pub plc_frames: u64,
}

/// Sequence-ordered adaptive jitter buffer for 20 ms voice frames.
#[derive(Clone, Debug)]
pub struct JitterBuffer {
    target_delay_frames: usize,
    max_capacity: usize,
    frames: BTreeMap<u64, Vec<u8>>,
    next_play_seq: Option<u64>,
    highest_received_seq: Option<u64>,
    primed: bool,
    stats: JitterStats,
}

impl Default for JitterBuffer {
    fn default() -> Self {
        Self::new(DEFAULT_TARGET_DELAY_FRAMES, DEFAULT_MAX_CAPACITY)
    }
}

impl JitterBuffer {
    /// Creates a new `JitterBuffer` with `target_delay_frames` (e.g. `2..=6`, default `3`)
    /// and `max_capacity` (default `64`).
    pub fn new(target_delay_frames: usize, max_capacity: usize) -> Self {
        let target = target_delay_frames.max(1);
        let cap = max_capacity.max(target);
        Self {
            target_delay_frames: target,
            max_capacity: cap,
            frames: BTreeMap::new(),
            next_play_seq: None,
            highest_received_seq: None,
            primed: false,
            stats: JitterStats::default(),
        }
    }

    /// Returns the configured target playout delay in frames.
    pub fn target_delay_frames(&self) -> usize {
        self.target_delay_frames
    }

    /// Returns the configured maximum frame capacity.
    pub fn max_capacity(&self) -> usize {
        self.max_capacity
    }

    /// Returns the number of frames currently queued in the buffer.
    pub fn len(&self) -> usize {
        self.frames.len()
    }

    /// Returns `true` if no frames are currently queued.
    pub fn is_empty(&self) -> bool {
        self.frames.is_empty()
    }

    /// Returns the next expected playback sequence number, if initialized.
    pub fn next_play_seq(&self) -> Option<u64> {
        self.next_play_seq
    }

    /// Returns a snapshot of jitter buffer metrics.
    pub fn stats(&self) -> JitterStats {
        self.stats
    }

    /// Resets queued frames and playback cursor while preserving configuration.
    pub fn reset(&mut self) {
        self.frames.clear();
        self.next_play_seq = None;
        self.highest_received_seq = None;
        self.primed = false;
        self.stats = JitterStats::default();
    }

    /// Pushes an incoming voice frame with sequence number `seq` into the jitter buffer.
    pub fn push(&mut self, seq: u64, payload: Vec<u8>) {
        self.stats.received += 1;

        match self.highest_received_seq {
            Some(highest) if seq < highest => {
                self.stats.reordered += 1;
            }
            Some(highest) if seq > highest => {
                self.highest_received_seq = Some(seq);
            }
            Some(_) => {}
            None => {
                self.highest_received_seq = Some(seq);
            }
        }

        if self.primed {
            if let Some(next_seq) = self.next_play_seq {
                if seq < next_seq {
                    self.stats.dropped_late += 1;
                    return;
                }
            }
        }

        if self.frames.contains_key(&seq) {
            self.stats.dropped_dup += 1;
            return;
        }

        self.frames.insert(seq, payload);

        while self.frames.len() > self.max_capacity {
            if let Some((evicted_seq, _)) = self.frames.pop_first() {
                if let Some(next_seq) = self.next_play_seq {
                    if next_seq <= evicted_seq {
                        self.next_play_seq = Some(evicted_seq.saturating_add(1));
                    }
                }
            }
        }

        if !self.primed {
            self.next_play_seq = self.frames.keys().next().copied();
        }
    }

    /// Pops the next frame in sequence order, returning [`JitterPop::Buffering`] while priming
    /// or [`JitterPop::Missing`] when a sequence gap is detected ahead of buffered frames.
    pub fn pop_next(&mut self) -> JitterPop {
        if !self.primed {
            let span_ready = match (self.frames.keys().next(), self.frames.keys().next_back()) {
                (Some(&first), Some(&last)) => {
                    last.saturating_sub(first).saturating_add(1) >= self.target_delay_frames as u64
                }
                _ => false,
            };
            if self.frames.len() < self.target_delay_frames && !span_ready {
                return JitterPop::Buffering;
            }
            self.primed = true;
            if self.next_play_seq.is_none() {
                self.next_play_seq = self.frames.keys().next().copied();
            }
        }

        let Some(expected_seq) = self.next_play_seq else {
            self.primed = false;
            return JitterPop::Buffering;
        };

        if let Some(payload) = self.frames.remove(&expected_seq) {
            self.next_play_seq = Some(expected_seq.saturating_add(1));
            return JitterPop::Frame(payload);
        }

        if self.frames.is_empty() {
            self.primed = false;
            return JitterPop::Buffering;
        }

        // Newer frames exist beyond `expected_seq`: declare packet loss so caller can run PLC.
        self.stats.plc_frames += 1;
        self.next_play_seq = Some(expected_seq.saturating_add(1));
        JitterPop::Missing
    }
}

/// Errors produced by [`VoiceCodec`] implementations.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CodecError {
    InvalidByteLength(usize),
    EncodeFailed(String),
    DecodeFailed(String),
}

impl fmt::Display for CodecError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidByteLength(len) => {
                write!(f, "invalid PCM16 byte length (must be even): {}", len)
            }
            Self::EncodeFailed(e) => write!(f, "voice encode failed: {}", e),
            Self::DecodeFailed(e) => write!(f, "voice decode failed: {}", e),
        }
    }
}

impl std::error::Error for CodecError {}

/// Pluggable 20 ms voice frame codec interface (Phase 1a `PassthroughCodec`, Phase 1b Opus).
pub trait VoiceCodec: Send {
    fn name(&self) -> &'static str;
    fn sample_rate(&self) -> u32;
    fn frame_samples(&self) -> usize;
    fn encode_frame(&mut self, pcm: &[i16]) -> Result<Vec<u8>, CodecError>;
    fn decode_frame(&mut self, encoded: &[u8]) -> Result<Vec<i16>, CodecError>;
    fn decode_plc(&mut self) -> Result<Vec<i16>, CodecError> {
        Ok(vec![0i16; self.frame_samples()])
    }
}

/// Uncompressed little-endian PCM16 codec used in Phase 1a before native Opus integration.
#[derive(Clone, Debug)]
pub struct PassthroughCodec {
    sample_rate: u32,
    frame_samples: usize,
}

impl Default for PassthroughCodec {
    fn default() -> Self {
        Self::new(DEFAULT_SAMPLE_RATE_HZ, DEFAULT_FRAME_SAMPLES)
    }
}

impl PassthroughCodec {
    /// Creates a `PassthroughCodec` with explicit `sample_rate` and `frame_samples`.
    pub fn new(sample_rate: u32, frame_samples: usize) -> Self {
        Self {
            sample_rate,
            frame_samples,
        }
    }
}

impl VoiceCodec for PassthroughCodec {
    fn name(&self) -> &'static str {
        "pcm16-passthrough"
    }

    fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    fn frame_samples(&self) -> usize {
        self.frame_samples
    }

    fn encode_frame(&mut self, pcm: &[i16]) -> Result<Vec<u8>, CodecError> {
        let mut out = Vec::with_capacity(pcm.len() * 2);
        for sample in pcm {
            out.extend_from_slice(&sample.to_le_bytes());
        }
        Ok(out)
    }

    fn decode_frame(&mut self, encoded: &[u8]) -> Result<Vec<i16>, CodecError> {
        if encoded.len() % 2 != 0 {
            return Err(CodecError::InvalidByteLength(encoded.len()));
        }
        let mut out = Vec::with_capacity(encoded.len() / 2);
        for chunk in encoded.chunks_exact(2) {
            out.push(i16::from_le_bytes([chunk[0], chunk[1]]));
        }
        Ok(out)
    }
}

/// Pure-Rust 16 kHz mono 20 ms VoIP Opus codec backed by `rusty-opus`.
pub struct OpusVoiceCodec {
    encoder: Box<rusty_opus::OpusEncoder>,
    decoder: Box<rusty_opus::OpusDecoder>,
}

impl Default for OpusVoiceCodec {
    fn default() -> Self {
        Self::new().expect("failed to initialize OpusVoiceCodec")
    }
}

impl OpusVoiceCodec {
    /// Creates a new `OpusVoiceCodec` configured for 16 kHz mono 20 ms VoIP with in-band FEC.
    pub fn new() -> Result<Self, CodecError> {
        let mut encoder = Box::new(
            rusty_opus::OpusEncoder::new(
                DEFAULT_SAMPLE_RATE_HZ as i32,
                1,
                rusty_opus::Application::Voip,
            )
            .map_err(|e| CodecError::EncodeFailed(e.to_string()))?,
        );
        encoder.bitrate_bps = DEFAULT_OPUS_BITRATE_BPS;
        encoder.use_inband_fec = true;
        encoder.packet_loss_perc = 10;
        encoder.complexity = 5;

        let decoder = Box::new(
            rusty_opus::OpusDecoder::new(DEFAULT_SAMPLE_RATE_HZ as i32, 1)
                .map_err(|e| CodecError::DecodeFailed(e.to_string()))?,
        );

        Ok(Self { encoder, decoder })
    }
}

impl VoiceCodec for OpusVoiceCodec {
    fn name(&self) -> &'static str {
        "opus-16k-20ms"
    }

    fn sample_rate(&self) -> u32 {
        DEFAULT_SAMPLE_RATE_HZ
    }

    fn frame_samples(&self) -> usize {
        DEFAULT_FRAME_SAMPLES
    }

    fn encode_frame(&mut self, pcm: &[i16]) -> Result<Vec<u8>, CodecError> {
        if pcm.len() != DEFAULT_FRAME_SAMPLES {
            return Err(CodecError::EncodeFailed(format!(
                "expected {} PCM samples, got {}",
                DEFAULT_FRAME_SAMPLES,
                pcm.len()
            )));
        }
        let mut pcm_f32 = [0.0f32; DEFAULT_FRAME_SAMPLES];
        for (dst, &sample) in pcm_f32.iter_mut().zip(pcm.iter()) {
            *dst = sample as f32 / 32768.0;
        }
        let mut out_buf = [0u8; 1500];
        let len = self
            .encoder
            .encode(&pcm_f32, DEFAULT_FRAME_SAMPLES, &mut out_buf)
            .map_err(|e| CodecError::EncodeFailed(e.to_string()))?;
        Ok(out_buf[..len].to_vec())
    }

    fn decode_frame(&mut self, encoded: &[u8]) -> Result<Vec<i16>, CodecError> {
        if encoded.is_empty() {
            return Err(CodecError::DecodeFailed(
                "cannot decode empty Opus packet".to_string(),
            ));
        }
        let mut out_f32 = [0.0f32; DEFAULT_FRAME_SAMPLES];
        let decoded = self
            .decoder
            .decode(encoded, DEFAULT_FRAME_SAMPLES, &mut out_f32)
            .map_err(|e| CodecError::DecodeFailed(e.to_string()))?;
        let mut out_pcm = Vec::with_capacity(decoded);
        for &s in &out_f32[..decoded] {
            out_pcm.push((s * 32768.0).round().clamp(-32768.0, 32767.0) as i16);
        }
        Ok(out_pcm)
    }

    fn decode_plc(&mut self) -> Result<Vec<i16>, CodecError> {
        let mut out_f32 = [0.0f32; DEFAULT_FRAME_SAMPLES];
        let decoded = self
            .decoder
            .decode(&[], DEFAULT_FRAME_SAMPLES, &mut out_f32)
            .map_err(|e| CodecError::DecodeFailed(e.to_string()))?;
        let mut out_pcm = Vec::with_capacity(decoded);
        for &s in &out_f32[..decoded] {
            out_pcm.push((s * 32768.0).round().clamp(-32768.0, 32767.0) as i16);
        }
        Ok(out_pcm)
    }
}

/// Active voice codec selected during call setup (`RING` / `ACCEPT` negotiation).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NegotiatedCodec {
    Opus,
    Pcm16,
}

impl NegotiatedCodec {
    /// Returns the wire identifier advertised in `CallControl::Ring` / `Accept`.
    pub fn as_wire_name(&self) -> &'static str {
        match self {
            Self::Opus => "opus",
            Self::Pcm16 => "pcm16",
        }
    }

    /// Instantiates the negotiated [`VoiceCodec`] implementation.
    pub fn build_codec(&self) -> Result<Box<dyn VoiceCodec>, CodecError> {
        match self {
            Self::Opus => Ok(Box::new(OpusVoiceCodec::new()?)),
            Self::Pcm16 => Ok(Box::new(PassthroughCodec::default())),
        }
    }
}
