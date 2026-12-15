//! Unit tests for adaptive `JitterBuffer` and `VoiceCodec` / `PassthroughCodec`.

use p2pecho::{
    CodecError, JitterBuffer, JitterPop, OpusVoiceCodec, PassthroughCodec, VoiceCodec,
};

#[test]
fn test_jitter_in_order_10_frames() {
    let mut jb = JitterBuffer::new(3, 64);

    // Push frames 0, 1, 2 -> Buffering until target_delay_frames (3) reached
    jb.push(0, vec![0]);
    assert_eq!(jb.pop_next(), JitterPop::Buffering);
    jb.push(1, vec![1]);
    assert_eq!(jb.pop_next(), JitterPop::Buffering);
    jb.push(2, vec![2]);

    for seq in 3u64..10 {
        jb.push(seq, vec![seq as u8]);
    }

    for expected in 0u8..10 {
        assert_eq!(jb.pop_next(), JitterPop::Frame(vec![expected]));
    }
    assert_eq!(jb.pop_next(), JitterPop::Buffering);

    let stats = jb.stats();
    assert_eq!(stats.received, 10);
    assert_eq!(stats.reordered, 0);
    assert_eq!(stats.dropped_late, 0);
    assert_eq!(stats.dropped_dup, 0);
    assert_eq!(stats.plc_frames, 0);
}

#[test]
fn test_jitter_out_of_order_reorder_0_2_1_3() {
    let mut jb = JitterBuffer::new(3, 64);

    jb.push(0, vec![10]);
    jb.push(2, vec![12]);
    jb.push(1, vec![11]); // arrives out-of-order (1 < highest 2)
    jb.push(3, vec![13]);

    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![10]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![11]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![12]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![13]));

    let stats = jb.stats();
    assert_eq!(stats.received, 4);
    assert_eq!(stats.reordered, 1);
    assert_eq!(stats.dropped_late, 0);
    assert_eq!(stats.dropped_dup, 0);
    assert_eq!(stats.plc_frames, 0);
}

#[test]
fn test_jitter_duplicate_and_late_drop() {
    let mut jb = JitterBuffer::new(3, 64);

    jb.push(0, vec![0]);
    jb.push(1, vec![1]);
    jb.push(1, vec![1]); // duplicate while still buffered
    jb.push(2, vec![2]);
    jb.push(3, vec![3]);

    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![0]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![1]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![2]));

    // Frame 1 arrives late after next_play_seq has advanced to 3
    jb.push(1, vec![1]);
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![3]));

    let stats = jb.stats();
    assert_eq!(stats.received, 6);
    assert_eq!(stats.dropped_dup, 1);
    assert_eq!(stats.dropped_late, 1);
}

#[test]
fn test_jitter_gap_missing_plc_and_stats() {
    let mut jb = JitterBuffer::new(3, 64);

    // Frame 2 is lost; frames 0, 1, 3, 4 arrive
    jb.push(0, vec![0]);
    jb.push(1, vec![1]);
    jb.push(3, vec![3]);
    jb.push(4, vec![4]);

    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![0]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![1]));
    assert_eq!(jb.pop_next(), JitterPop::Missing);
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![3]));
    assert_eq!(jb.pop_next(), JitterPop::Frame(vec![4]));

    let stats = jb.stats();
    assert_eq!(stats.received, 4);
    assert_eq!(stats.plc_frames, 1);
    assert_eq!(stats.dropped_late, 0);
    assert_eq!(stats.dropped_dup, 0);
}

#[test]
fn test_passthrough_codec_pcm16_roundtrip() {
    let mut codec = PassthroughCodec::default();
    assert_eq!(codec.name(), "pcm16-passthrough");
    assert_eq!(codec.sample_rate(), 16_000);
    assert_eq!(codec.frame_samples(), 320);

    let pcm_in: Vec<i16> = (0..320)
        .map(|i| (i as i32 * 137 - 16000) as i16)
        .collect();
    let encoded = codec.encode_frame(&pcm_in).expect("encode pcm16");
    assert_eq!(encoded.len(), 640);

    let pcm_out = codec.decode_frame(&encoded).expect("decode pcm16");
    assert_eq!(pcm_out, pcm_in);

    // Odd byte length must fail cleanly
    assert_eq!(
        codec.decode_frame(&[0x01, 0x02, 0x03]),
        Err(CodecError::InvalidByteLength(3))
    );
}

#[test]
fn test_opus_codec_20ms_roundtrip_and_compression_ratio() {
    let mut codec = OpusVoiceCodec::new().expect("create OpusVoiceCodec");
    assert_eq!(codec.name(), "opus-16k-20ms");
    assert_eq!(codec.sample_rate(), 16_000);
    assert_eq!(codec.frame_samples(), 320);

    let mut total_encoded_bytes = 0usize;
    let mut post_warmup_rms = Vec::new();

    for frame_idx in 0..20usize {
        let pcm_in: Vec<i16> = (0..320)
            .map(|i| {
                let sample_index = (frame_idx * 320 + i) as f32;
                let phase = 2.0 * std::f32::consts::PI * 440.0 * sample_index / 16_000.0;
                (phase.sin() * 14_000.0).round() as i16
            })
            .collect();

        let encoded = codec.encode_frame(&pcm_in).expect("encode opus 20ms frame");
        assert!(
            encoded.len() < 160,
            "encoded Opus frame {} must be < 160 bytes (got {})",
            frame_idx,
            encoded.len()
        );
        total_encoded_bytes += encoded.len();

        let pcm_out = codec.decode_frame(&encoded).expect("decode opus 20ms frame");
        assert_eq!(pcm_out.len(), 320);

        if frame_idx >= 3 {
            let sum_sq: f64 = pcm_out.iter().map(|&s| (s as f64) * (s as f64)).sum();
            let rms = (sum_sq / pcm_out.len() as f64).sqrt();
            post_warmup_rms.push(rms);
        }
    }

    let avg_bytes = total_encoded_bytes as f64 / 20.0;
    assert!(
        avg_bytes <= 100.0,
        "average Opus packet size must be <= 100 bytes/frame (got {:.1})",
        avg_bytes
    );
    for (idx, rms) in post_warmup_rms.iter().enumerate() {
        assert!(
            *rms > 1000.0,
            "post-warmup decoded Opus frame {} RMS too low: {:.1}",
            idx + 3,
            rms
        );
    }
}

#[test]
fn test_opus_codec_plc_and_malformed_packet_no_panic() {
    let mut codec = OpusVoiceCodec::new().expect("create OpusVoiceCodec");

    for frame_idx in 0..4usize {
        let pcm_in: Vec<i16> = (0..320)
            .map(|i| {
                let sample_index = (frame_idx * 320 + i) as f32;
                let phase = 2.0 * std::f32::consts::PI * 440.0 * sample_index / 16_000.0;
                (phase.sin() * 12_000.0).round() as i16
            })
            .collect();
        let encoded = codec.encode_frame(&pcm_in).expect("encode warmup frame");
        let decoded = codec.decode_frame(&encoded).expect("decode warmup frame");
        assert_eq!(decoded.len(), 320);
    }

    let plc = codec.decode_plc().expect("decode PLC frame");
    assert_eq!(plc.len(), 320);

    assert!(codec.decode_frame(&[]).is_err(), "empty packet must fail");
    assert!(
        codec.decode_frame(&[0xFF, 0x03]).is_err(),
        "malformed packet must return Err without panic"
    );
}
