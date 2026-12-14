//! `p2ptalk` CLI entrypoint (`--version` / `-v` and `verify`).

use p2ptalk::{
    CryptoError, FrameType, IdentityKeypair, PqHandshakeInitiator, PqHandshakeResponder,
    SessionCipher,
};
use std::env;
use std::process::ExitCode;

fn run_self_verify() -> Result<String, CryptoError> {
    let alice_id = IdentityKeypair::generate()?;
    let bob_id = IdentityKeypair::generate()?;
    let alice_fp = alice_id.fingerprint();
    let bob_fp = bob_id.fingerprint();

    let mut psk = [0u8; 32];
    getrandom::fill(&mut psk).map_err(|_| CryptoError::RngFailure)?;

    let initiator = PqHandshakeInitiator::new(alice_id, bob_fp, psk)?;
    let init_wire = initiator.init_message().encode();
    let init_decoded = p2ptalk::pq_crypto::HsInitMessage::decode(&init_wire)?;

    let responder = PqHandshakeResponder::new(bob_id, alice_fp, psk);
    let (resp_msg, mut bob_cipher) = responder.respond(&init_decoded)?;
    let resp_wire = resp_msg.encode();
    let resp_decoded = p2ptalk::pq_crypto::HsRespMessage::decode(&resp_wire)?;

    let mut alice_cipher = initiator.finish(&resp_decoded)?;

    // 1. UTF-8 Thai chat message round-trip
    let thai_msg = "สวัสดีครับ ทดสอบโทรส่วนตัวกันควอนตัม 🔐";
    let ct_chat =
        alice_cipher.encrypt_stream_payload(FrameType::ChatMsg.as_u8(), thai_msg.as_bytes())?;
    let pt_chat = bob_cipher.decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct_chat)?;
    if pt_chat != thai_msg.as_bytes() {
        return Err(CryptoError::DecryptionFailed);
    }

    // 2. Voice datagram round-trip + replay rejection
    let dummy_opus = [0xAAu8; 64];
    let dgram = alice_cipher.encrypt_voice_datagram(&dummy_opus)?;
    let pt_opus = bob_cipher.decrypt_voice_datagram(&dgram)?;
    if pt_opus != dummy_opus {
        return Err(CryptoError::DecryptionFailed);
    }
    if bob_cipher.decrypt_voice_datagram(&dgram).is_ok() {
        return Err(CryptoError::ReplayDuplicate { epoch: 0, seq: 1 });
    }

    // 3. Forward-secure mid-call rekey (epoch 0 -> 1)
    let alice_rekey_id = IdentityKeypair::from_seeds([0x11; 32], [0x22; 32]);
    let bob_rekey_id = IdentityKeypair::from_seeds([0x33; 32], [0x44; 32]);
    SessionCipher::rekey_pair(
        &mut alice_cipher,
        &alice_rekey_id,
        &mut bob_cipher,
        &bob_rekey_id,
    )?;

    let post_rekey_msg = "ข้อความหลัง Rekey epoch 1";
    let ct_post = alice_cipher
        .encrypt_stream_payload(FrameType::ChatMsg.as_u8(), post_rekey_msg.as_bytes())?;
    let pt_post = bob_cipher.decrypt_stream_payload(FrameType::ChatMsg.as_u8(), &ct_post)?;
    if pt_post != post_rekey_msg.as_bytes() {
        return Err(CryptoError::DecryptionFailed);
    }

    Ok(format!(
        "{{\"status\":\"ok\",\"version\":\"{}\",\"kex\":\"X25519+ML-KEM-768+PSK\",\"sig\":\"Ed25519+ML-DSA-65\",\"aead\":\"AES-256-GCM\",\"epoch_after_rekey\":{},\"utf8_roundtrip\":true,\"replay_guard\":true}}",
        env!("CARGO_PKG_VERSION"),
        alice_cipher.epoch()
    ))
}

fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        Some("--version") | Some("-v") | Some("-V") => {
            println!("p2ptalk {}", env!("CARGO_PKG_VERSION"));
            ExitCode::SUCCESS
        }
        Some("verify") => match run_self_verify() {
            Ok(summary) => {
                println!("{}", summary);
                ExitCode::SUCCESS
            }
            Err(err) => {
                eprintln!("{{\"status\":\"error\",\"error\":\"{}\"}}", err);
                ExitCode::FAILURE
            }
        },
        Some("--help") | Some("-h") | None => {
            println!("p2ptalk {} — Post-Quantum Hybrid 1:1 Private Voice & Chat Core", env!("CARGO_PKG_VERSION"));
            println!("Usage:");
            println!("  p2ptalk --version | -v   Print version");
            println!("  p2ptalk verify           Run in-memory PQ-Hybrid handshake, cipher, replay, and rekey self-check");
            ExitCode::SUCCESS
        }
        Some(other) => {
            eprintln!("Unknown subcommand or flag: {}", other);
            ExitCode::FAILURE
        }
    }
}
