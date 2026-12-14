//! `p2ptalk` CLI entrypoint (`--version` / `-v`, `verify`, `init`, `whoami`, `pair-add`, `contacts`, `listen`, `call`).

use p2ptalk::{
    default_state_dir, render_terminal_qr, run_interactive_cli_session, CallConfig, CallSession,
    ContactRecord, ContactStore, CryptoError, FrameType, IdentityKeypair, PairingBundle,
    PqHandshakeInitiator, PqHandshakeResponder, SessionCipher, StorageError, StoredIdentity,
    TalkEndpoint,
};
use std::env;
use std::io::{self, BufRead, Write};
use std::net::SocketAddr;
use std::path::PathBuf;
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

fn parse_flag_value(args: &[String], flag: &str) -> Option<String> {
    let mut i = 0;
    while i < args.len() {
        if args[i] == flag {
            return args.get(i + 1).cloned();
        }
        if let Some(val) = args[i].strip_prefix(&format!("{}=", flag)) {
            return Some(val.to_string());
        }
        i += 1;
    }
    None
}

fn has_flag(args: &[String], flag: &str) -> bool {
    args.iter().any(|a| a == flag)
}

fn resolve_state_dir(args: &[String]) -> PathBuf {
    parse_flag_value(args, "--state-dir")
        .map(PathBuf::from)
        .unwrap_or_else(default_state_dir)
}

fn prompt_passphrase(prompt: &str) -> Result<String, String> {
    if let Ok(env_pw) = env::var("P2PTALK_PASSPHRASE") {
        if !env_pw.is_empty() {
            return Ok(env_pw);
        }
    }
    print!("{}", prompt);
    io::stdout().flush().map_err(|e| e.to_string())?;
    let mut line = String::new();
    io::stdin()
        .lock()
        .read_line(&mut line)
        .map_err(|e| e.to_string())?;
    Ok(line.trim_end_matches(&['\r', '\n'][..]).to_string())
}

fn load_identity_interactive(state_dir: &PathBuf) -> Result<StoredIdentity, String> {
    match StoredIdentity::load_from_state_dir(state_dir, None) {
        Ok(id) => Ok(id),
        Err(StorageError::PassphraseRequired) => {
            let pw = prompt_passphrase("Enter passphrase to unlock identity.enc: ")?;
            StoredIdentity::load_from_state_dir(state_dir, Some(&pw)).map_err(|e| e.to_string())
        }
        Err(e) => Err(e.to_string()),
    }
}

fn extract_direct_addr(ep_addr: &iroh::EndpointAddr) -> Option<String> {
    let addrs: Vec<SocketAddr> = ep_addr.ip_addrs().copied().collect();
    addrs
        .iter()
        .find(|a| a.is_ipv4() && !a.ip().is_loopback() && !a.ip().is_unspecified())
        .or_else(|| addrs.iter().find(|a| a.is_ipv4() && !a.ip().is_unspecified()))
        .or_else(|| addrs.first())
        .map(|s| s.to_string())
}

fn cmd_init(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let name = parse_flag_value(args, "--name").unwrap_or_else(|| "p2ptalk-peer".to_string());
    let no_passphrase = has_flag(args, "--no-passphrase");

    let passphrase = if no_passphrase {
        None
    } else {
        let pw = prompt_passphrase("Set passphrase for identity.enc (or use --no-passphrase): ")?;
        if pw.is_empty() {
            return Err("empty passphrase rejected; pass --no-passphrase for unencrypted dev mode".to_string());
        }
        Some(pw)
    };

    let identity = StoredIdentity::generate(&name).map_err(|e| e.to_string())?;
    let id_path = identity
        .save_to_state_dir(&state_dir, passphrase.as_deref())
        .map_err(|e| e.to_string())?;

    println!("Initialized p2ptalk identity:");
    println!("  Name:        {}", identity.display_name);
    println!("  Fingerprint: {}", hex::encode(identity.fingerprint()));
    println!("  EndpointId:  {}", hex::encode(identity.endpoint_id()));
    println!("  State Dir:   {}", state_dir.display());
    println!("  Identity:    {}", id_path.display());
    Ok(())
}

async fn cmd_whoami(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let identity = load_identity_interactive(&state_dir)?;

    let direct_addr = match TalkEndpoint::bind_with_secret_key(identity.iroh_secret_key()).await {
        Ok(ep) => {
            let addr = ep.addr().await;
            let hint = extract_direct_addr(&addr);
            ep.close().await;
            hint
        }
        Err(_) => None,
    };

    let bundle = identity.pairing_bundle(direct_addr);
    let talk1 = bundle.encode().map_err(|e| e.to_string())?;
    let qr = render_terminal_qr(&talk1).map_err(|e| e.to_string())?;

    println!("Name:        {}", identity.display_name);
    println!("Fingerprint: {}", hex::encode(identity.fingerprint()));
    println!("EndpointId:  {}", hex::encode(identity.endpoint_id()));
    if let Some(ref addr) = bundle.direct_addr {
        println!("Direct Addr: {}", addr);
    }
    println!("\nPairing Code:\n{}\n", talk1);
    println!("Scan QR to pair:\n{}", qr);
    Ok(())
}

fn cmd_pair_add(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let alias = parse_flag_value(args, "--alias");
    let code = args
        .iter()
        .find(|a| a.starts_with("TALK1."))
        .ok_or_else(|| "missing TALK1.<payload> argument".to_string())?;

    let bundle = PairingBundle::decode(code).map_err(|e| e.to_string())?;
    let record = ContactRecord::from_pairing_bundle(&bundle, alias.as_deref());
    let store = ContactStore::from_state_dir(&state_dir);
    store.add_or_update(record.clone()).map_err(|e| e.to_string())?;

    println!("Paired contact saved:");
    println!("  Name:        {}", record.name);
    println!("  Fingerprint: {}", record.peer_fingerprint);
    println!("  EndpointId:  {}", record.endpoint_id);
    if let Some(ref addr) = record.direct_addr {
        println!("  Direct Addr: {}", addr);
    }
    Ok(())
}

fn cmd_contacts(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let store = ContactStore::from_state_dir(&state_dir);
    let contacts = store.list().map_err(|e| e.to_string())?;
    if contacts.is_empty() {
        println!("No paired contacts in {}", store.path().display());
        return Ok(());
    }
    println!("Paired contacts ({}):", contacts.len());
    for c in contacts {
        println!(
            "- {} | fp={}... | ep={}... | addr={}",
            c.name,
            &c.peer_fingerprint[..16.min(c.peer_fingerprint.len())],
            &c.endpoint_id[..16.min(c.endpoint_id.len())],
            c.direct_addr.as_deref().unwrap_or("relay-only")
        );
    }
    Ok(())
}

async fn cmd_listen(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let auto_accept = has_flag(args, "--auto-accept");
    let identity = load_identity_interactive(&state_dir)?;
    let contacts = ContactStore::from_state_dir(&state_dir);

    let endpoint = TalkEndpoint::bind_with_secret_key(identity.iroh_secret_key())
        .await
        .map_err(|e| e.to_string())?;
    let ep_addr = endpoint.addr().await;
    let direct_addr = extract_direct_addr(&ep_addr);
    let bundle = identity.pairing_bundle(direct_addr);
    let talk1 = bundle.encode().map_err(|e| e.to_string())?;

    println!(
        "[listen] Ready as '{}' (EndpointId={})",
        identity.display_name,
        hex::encode(identity.endpoint_id())
    );
    println!("[listen] Live Pairing Code: {}", talk1);
    println!("[listen] Waiting for incoming call...");

    let session = CallSession::accept_incoming(
        &endpoint,
        &identity,
        &contacts,
        CallConfig::default(),
        |caller_name| {
            if auto_accept {
                println!("[listen] Auto-accepting incoming call from '{}'", caller_name);
                return true;
            }
            print!("[listen] Incoming call from '{}'. Accept? [y/N]: ", caller_name);
            let _ = io::stdout().flush();
            let mut ans = String::new();
            if io::stdin().lock().read_line(&mut ans).is_ok() {
                matches!(ans.trim().to_ascii_lowercase().as_str(), "y" | "yes")
            } else {
                false
            }
        },
    )
    .await
    .map_err(|e| e.to_string())?;

    let res = run_interactive_cli_session(session)
        .await
        .map_err(|e| e.to_string());
    endpoint.close().await;
    res
}

async fn cmd_call(args: &[String]) -> Result<(), String> {
    let state_dir = resolve_state_dir(args);
    let contact_name = args
        .get(1)
        .filter(|a| !a.starts_with('-'))
        .ok_or_else(|| "usage: p2ptalk call <contact> [--state-dir <dir>]".to_string())?;

    let identity = load_identity_interactive(&state_dir)?;
    let contacts = ContactStore::from_state_dir(&state_dir);
    let contact = contacts
        .get_by_name(contact_name)
        .map_err(|e| e.to_string())?
        .ok_or_else(|| format!("contact '{}' not found", contact_name))?;

    let endpoint = TalkEndpoint::bind_with_secret_key(identity.iroh_secret_key())
        .await
        .map_err(|e| e.to_string())?;

    println!("[call] Dialing '{}'...", contact.name);
    let session = CallSession::dial(&endpoint, &identity, &contact, CallConfig::default())
        .await
        .map_err(|e| e.to_string())?;

    let res = run_interactive_cli_session(session)
        .await
        .map_err(|e| e.to_string());
    endpoint.close().await;
    res
}

fn print_help() {
    println!(
        "p2ptalk {} — Post-Quantum Hybrid 1:1 Private Voice & Chat Core",
        env!("CARGO_PKG_VERSION")
    );
    println!("Usage:");
    println!("  p2ptalk --version | -v                                     Print version");
    println!("  p2ptalk verify                                             Run PQ-Hybrid self-check");
    println!("  p2ptalk init [--name <name>] [--state-dir <dir>] [--no-passphrase]");
    println!("  p2ptalk whoami [--state-dir <dir>]                         Show TALK1. bundle & QR");
    println!("  p2ptalk pair-add <TALK1...> [--alias <name>] [--state-dir <dir>]");
    println!("  p2ptalk contacts [--state-dir <dir>]                       List paired contacts");
    println!("  p2ptalk listen [--state-dir <dir>] [--auto-accept]         Listen for incoming calls");
    println!("  p2ptalk call <contact> [--state-dir <dir>]                 Call a paired contact");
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
        Some("init") => match cmd_init(&args) {
            Ok(()) => ExitCode::SUCCESS,
            Err(e) => {
                eprintln!("Error: {}", e);
                ExitCode::FAILURE
            }
        },
        Some("whoami") => {
            let rt = tokio::runtime::Runtime::new().expect("tokio runtime");
            match rt.block_on(cmd_whoami(&args)) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("Error: {}", e);
                    ExitCode::FAILURE
                }
            }
        }
        Some("pair-add") => match cmd_pair_add(&args) {
            Ok(()) => ExitCode::SUCCESS,
            Err(e) => {
                eprintln!("Error: {}", e);
                ExitCode::FAILURE
            }
        },
        Some("contacts") => match cmd_contacts(&args) {
            Ok(()) => ExitCode::SUCCESS,
            Err(e) => {
                eprintln!("Error: {}", e);
                ExitCode::FAILURE
            }
        },
        Some("listen") => {
            let rt = tokio::runtime::Runtime::new().expect("tokio runtime");
            match rt.block_on(cmd_listen(&args)) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("Error: {}", e);
                    ExitCode::FAILURE
                }
            }
        }
        Some("call") => {
            let rt = tokio::runtime::Runtime::new().expect("tokio runtime");
            match rt.block_on(cmd_call(&args)) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("Error: {}", e);
                    ExitCode::FAILURE
                }
            }
        }
        Some("--help") | Some("-h") | None => {
            print_help();
            ExitCode::SUCCESS
        }
        Some(other) => {
            eprintln!("Unknown subcommand or flag: {}", other);
            ExitCode::FAILURE
        }
    }
}
