//! Unit tests for adaptive `JitterBuffer` and `VoiceCodec` / `PassthroughCodec`.

use p2ptalk::{
    CodecError, JitterBuffer, JitterPop, PassthroughCodec, VoiceCodec,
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
