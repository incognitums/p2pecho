//! Thin panic-safe Android JNI bridge for `com.incognitums.p2pecho.NativeTalkBridge`.

use crate::engine::TalkEngine;
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;
use serde_json::Value;
use std::ffi::c_void;
use std::panic::{self, AssertUnwindSafe};
use std::path::PathBuf;
use std::ptr;
use std::sync::{Mutex, OnceLock};

static ANDROID_APP_CONTEXT: OnceLock<GlobalRef> = OnceLock::new();
static ANDROID_INIT_LOCK: Mutex<()> = Mutex::new(());

#[derive(Serialize)]
struct JniOkEnvelope<T: Serialize> {
    ok: bool,
    data: T,
}

#[derive(Serialize)]
struct JniErrEnvelope<'a> {
    ok: bool,
    error: &'a str,
}

fn json_ok<T: Serialize>(data: T) -> String {
    serde_json::to_string(&JniOkEnvelope { ok: true, data })
        .unwrap_or_else(|_| r#"{"ok":false,"error":"json serialization failed"}"#.to_string())
}

fn json_ok_raw(raw_json: &str) -> String {
    match serde_json::from_str::<Value>(raw_json) {
        Ok(val) => json_ok(val),
        Err(_) => json_ok(raw_json),
    }
}

fn json_err(err: &str) -> String {
    serde_json::to_string(&JniErrEnvelope {
        ok: false,
        error: err,
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"internal error"}"#.to_string())
}

fn make_jstring(env: &mut JNIEnv<'_>, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

fn read_jstring_opt(env: &mut JNIEnv<'_>, input: &JString<'_>) -> Result<Option<String>, String> {
    if input.is_null() {
        return Ok(None);
    }
    let java_str = env
        .get_string(input)
        .map_err(|e| format!("JNI get_string failed: {}", e))?;
    let s: String = java_str.into();
    if s.is_empty() {
        Ok(None)
    } else {
        Ok(Some(s))
    }
}

fn read_jstring_req(
    env: &mut JNIEnv<'_>,
    input: &JString<'_>,
    field: &str,
) -> Result<String, String> {
    if input.is_null() {
        return Err(format!("{} must not be null", field));
    }
    let java_str = env
        .get_string(input)
        .map_err(|e| format!("JNI get_string({}) failed: {}", field, e))?;
    Ok(java_str.into())
}

unsafe fn engine_ref<'a>(handle: jlong) -> Result<&'a TalkEngine, String> {
    if handle == 0 {
        return Err("null TalkEngine handle".to_string());
    }
    Ok(&*(handle as *const TalkEngine))
}

fn guard_string_call<F>(env: &mut JNIEnv<'_>, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv<'_>) -> Result<String, String>,
{
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| match f(env) {
        Ok(payload) => payload,
        Err(err) => json_err(&err),
    }));
    match outcome {
        Ok(text) => make_jstring(env, &text),
        Err(_) => make_jstring(env, &json_err("rust panic caught at JNI boundary")),
    }
}

/// Initializes `ndk-context` once with the Android `Application` context and retains a `GlobalRef`.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeInitAndroidContext(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app_context: JObject<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        if app_context.is_null() {
            return Err("appContext must not be null".to_string());
        }
        let _init_guard = ANDROID_INIT_LOCK
            .lock()
            .map_err(|_| "android context init lock poisoned".to_string())?;

        if ANDROID_APP_CONTEXT.get().is_none() {
            let vm = env
                .get_java_vm()
                .map_err(|e| format!("get_java_vm failed: {}", e))?;
            let global_ctx = env
                .new_global_ref(&app_context)
                .map_err(|e| format!("new_global_ref failed: {}", e))?;
            let vm_ptr = vm.get_java_vm_pointer() as *mut c_void;
            let ctx_ptr = global_ctx.as_obj().as_raw() as *mut c_void;
            let _ = ANDROID_APP_CONTEXT.set(global_ctx);
            unsafe {
                ndk_context::initialize_android_context(vm_ptr, ctx_ptr);
            }
        }

        Ok(json_ok(serde_json::json!({ "initialized": true })))
    })
}

/// Creates a native `TalkEngine` instance rooted at `stateDir` and returns an opaque `jlong` handle (`0` on error).
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeCreateEngine(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    state_dir: JString<'_>,
) -> jlong {
    panic::catch_unwind(AssertUnwindSafe(|| {
        let dir_str = match read_jstring_req(&mut env, &state_dir, "stateDir") {
            Ok(s) => s,
            Err(_) => return 0,
        };
        match TalkEngine::new(PathBuf::from(dir_str)) {
            Ok(engine) => Box::into_raw(Box::new(engine)) as jlong,
            Err(_) => 0,
        }
    }))
    .unwrap_or(0)
}

/// Destroys a native `TalkEngine` instance created by `nativeCreateEngine`.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeDestroyEngine(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            unsafe {
                drop(Box::from_raw(handle as *mut TalkEngine));
            }
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeInitIdentity(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    display_name: JString<'_>,
    passphrase: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let name = read_jstring_req(env, &display_name, "displayName")?;
        let pw = read_jstring_opt(env, &passphrase)?;
        let raw = engine.init_identity(&name, pw.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeUnlockIdentity(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    passphrase: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let pw = read_jstring_opt(env, &passphrase)?;
        let raw = engine.unlock_identity(pw.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeWhoamiJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.whoami_json()?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativePairAdd(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    echo1_code: JString<'_>,
    alias_override: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let code = read_jstring_req(env, &echo1_code, "echo1Code")?;
        let alias = read_jstring_opt(env, &alias_override)?;
        let raw = engine.pair_add(&code, alias.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeListContactsJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.list_contacts_json()?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeRemoveContact(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    name_or_fp: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let query = read_jstring_req(env, &name_or_fp, "nameOrFp")?;
        let removed = engine.remove_contact(&query)?;
        Ok(json_ok(serde_json::json!({ "removed": removed })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeStartListen(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        engine.start_listen()?;
        Ok(json_ok(serde_json::json!({ "listening": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeStopListen(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        engine.stop_listen();
        Ok(json_ok(serde_json::json!({ "listening": false })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeDialContact(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    contact_name: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let name = read_jstring_req(env, &contact_name, "contactName")?;
        engine.dial_contact(&name)?;
        Ok(json_ok(serde_json::json!({ "connected": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeAcceptIncoming(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        engine.accept_incoming()?;
        Ok(json_ok(serde_json::json!({ "accepted": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeRejectIncoming(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    reason: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let why = read_jstring_opt(env, &reason)?.unwrap_or_else(|| "declined".to_string());
        engine.reject_incoming(&why)?;
        Ok(json_ok(serde_json::json!({ "rejected": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendChat(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    text: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let msg = read_jstring_req(env, &text, "text")?;
        engine.send_chat(&msg)?;
        Ok(json_ok(serde_json::json!({ "sent": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendDirectText(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    contact_name: JString<'_>,
    text: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let contact = read_jstring_req(env, &contact_name, "contactName")?;
        let msg = read_jstring_req(env, &text, "text")?;
        let raw = engine.send_direct_text(&contact, &msg)?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendDirectFile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    contact_name: JString<'_>,
    file_path: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let contact = read_jstring_req(env, &contact_name, "contactName")?;
        let path = read_jstring_req(env, &file_path, "filePath")?;
        let raw = engine.send_direct_file(&contact, &path)?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeGetChatHistoryJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
    limit: jint,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let peer_fp = read_jstring_req(env, &peer_fingerprint, "peerFingerprint")?;
        let max_items = if limit <= 0 { 0 } else { limit as usize };
        let raw = engine.get_chat_history_json(&peer_fp, max_items)?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeFlushOutbox(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    contact_name: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let contact = read_jstring_req(env, &contact_name, "contactName")?;
        let sent_count = engine.flush_outbox(&contact)?;
        Ok(json_ok(serde_json::json!({ "sentCount": sent_count })))
    })
}

/// Sends one encoded 20 ms voice frame. Returns `0` on success, `< 0` on error.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendVoiceFrame(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    frame: JByteArray<'_>,
) -> jint {
    panic::catch_unwind(AssertUnwindSafe(|| {
        let engine = match unsafe { engine_ref(handle) } {
            Ok(e) => e,
            Err(_) => return -1,
        };
        if frame.is_null() {
            return -2;
        }
        let bytes = match env.convert_byte_array(&frame) {
            Ok(b) => b,
            Err(_) => return -2,
        };
        match engine.send_voice_frame(&bytes) {
            Ok(()) => 0,
            Err(_) => -3,
        }
    }))
    .unwrap_or(-99)
}

/// Pops the next sequence-ordered voice frame from `JitterBuffer`, or returns `null` if buffering.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativePopVoiceFrame(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jbyteArray {
    panic::catch_unwind(AssertUnwindSafe(|| {
        let engine = match unsafe { engine_ref(handle) } {
            Ok(e) => e,
            Err(_) => return ptr::null_mut(),
        };
        let Some(frame) = engine.pop_voice_frame() else {
            return ptr::null_mut();
        };
        match env.byte_array_from_slice(&frame) {
            Ok(arr) => arr.into_raw(),
            Err(_) => ptr::null_mut(),
        }
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeTriggerRekey(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let epoch = engine.trigger_rekey()?;
        Ok(json_ok(serde_json::json!({ "epoch": epoch })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSetMuted(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    muted: jboolean,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let is_muted = muted == JNI_TRUE;
        engine.set_muted(is_muted)?;
        Ok(json_ok(serde_json::json!({ "muted": is_muted })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeHangup(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        engine.hangup()?;
        Ok(json_ok(serde_json::json!({ "hungUp": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativePollEventsJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.poll_events_json();
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeNetworkChange(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        engine.notify_network_change()?;
        Ok(json_ok(serde_json::json!({ "refreshed": true })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeGetNetworkStatusJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.network_status_json();
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeExportBackup(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    out_path: JString<'_>,
    passphrase: JString<'_>,
    include_chats: jboolean,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let path_str = read_jstring_req(env, &out_path, "outPath")?;
        let pw = zeroize::Zeroizing::new(read_jstring_req(env, &passphrase, "passphrase")?);
        let raw = engine.export_backup_to_file(
            std::path::Path::new(&path_str),
            &pw,
            include_chats == JNI_TRUE,
        )?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeImportBackup(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    in_path: JString<'_>,
    passphrase: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let path_str = read_jstring_req(env, &in_path, "inPath")?;
        let pw = zeroize::Zeroizing::new(read_jstring_req(env, &passphrase, "passphrase")?);
        let raw = engine.import_backup_from_file(std::path::Path::new(&path_str), &pw)?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeClearChatHistory(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let peer_fp = read_jstring_req(env, &peer_fingerprint, "peerFingerprint")?;
        let removed_count = engine.clear_chat_history(&peer_fp)?;
        Ok(json_ok(serde_json::json!({ "removedCount": removed_count })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativePruneChatHistory(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
    max_age_secs: jlong,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let peer_fp = read_jstring_req(env, &peer_fingerprint, "peerFingerprint")?;
        let ttl = if max_age_secs <= 0 {
            0u64
        } else {
            max_age_secs as u64
        };
        let pruned_count = engine.prune_chat_history(&peer_fp, ttl)?;
        Ok(json_ok(serde_json::json!({ "prunedCount": pruned_count })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSetCustomRelayUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url_or_null: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let url_opt = read_jstring_opt(env, &url_or_null)?;
        let active_url = engine.set_custom_relay_url(url_opt.as_deref())?;
        Ok(json_ok(serde_json::json!({ "customRelayUrl": active_url })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeGetCustomRelayUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let active_url = engine.get_custom_relay_url();
        Ok(json_ok(serde_json::json!({ "customRelayUrl": active_url })))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendDirectTextReply(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    contact_name: JString<'_>,
    text: JString<'_>,
    reply_to_id: JString<'_>,
    reply_to_preview: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let contact = read_jstring_req(env, &contact_name, "contactName")?;
        let msg = read_jstring_req(env, &text, "text")?;
        let rep_id = read_jstring_opt(env, &reply_to_id)?;
        let rep_preview = read_jstring_opt(env, &reply_to_preview)?;
        let raw = engine.send_direct_text_with_reply(
            &contact,
            &msg,
            rep_id.as_deref(),
            rep_preview.as_deref(),
        )?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeDeleteChatMessage(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
    message_id: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let peer_fp = read_jstring_req(env, &peer_fingerprint, "peerFingerprint")?;
        let msg_id = read_jstring_req(env, &message_id, "messageId")?;
        let deleted = engine.delete_chat_message(&peer_fp, &msg_id)?;
        Ok(json_ok(deleted))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeRenameContact(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fp_or_name: JString<'_>,
    new_alias: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let query = read_jstring_req(env, &peer_fp_or_name, "peerFpOrName")?;
        let alias = read_jstring_opt(env, &new_alias)?;
        let raw = engine.rename_contact(&query, alias.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

/// Starts streaming a local 16 kHz mono PCM16 LE caller-tune file to the ringing caller.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeStartIncomingCallerTune(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    pcm_path: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let path = read_jstring_req(env, &pcm_path, "pcmPath")?;
        let started = engine.start_incoming_caller_tune_file(&path)?;
        Ok(json_ok(serde_json::json!({ "started": started })))
    })
}

/// Pops the next decoded 20 ms (`640`-byte) early-media caller-tune frame, or returns `null`.
#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativePopEarlyMediaFrame(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jbyteArray {
    panic::catch_unwind(AssertUnwindSafe(|| {
        let engine = match unsafe { engine_ref(handle) } {
            Ok(e) => e,
            Err(_) => return ptr::null_mut(),
        };
        let Some(frame) = engine.pop_early_media_frame() else {
            return ptr::null_mut();
        };
        match env.byte_array_from_slice(&frame) {
            Ok(arr) => arr.into_raw(),
            Err(_) => ptr::null_mut(),
        }
    }))
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSetPairRequestMode(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    mode: JString<'_>,
    duration_secs: jlong,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let mode_str = read_jstring_req(env, &mode, "mode")?;
        let dur = if duration_secs <= 0 {
            0u64
        } else {
            duration_secs as u64
        };
        let raw = engine.set_pair_request_mode(&mode_str, dur)?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeGetPairRequestStatusJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.get_pair_request_status_json()?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeSendPairRequest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_echo1: JString<'_>,
    alias: JString<'_>,
    note: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let echo1 = read_jstring_req(env, &peer_echo1, "peerEcho1")?;
        let alias_opt = read_jstring_opt(env, &alias)?;
        let note_opt = read_jstring_opt(env, &note)?;
        let raw = engine.send_pair_request(&echo1, alias_opt.as_deref(), note_opt.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeListPairRequestsJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    guard_string_call(&mut env, |_env| {
        let engine = unsafe { engine_ref(handle)? };
        let raw = engine.list_pair_requests_json()?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeAcceptPairRequest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
    alias: JString<'_>,
) -> jstring {
    guard_string_call(&mut env, |env| {
        let engine = unsafe { engine_ref(handle)? };
        let fp = read_jstring_req(env, &peer_fingerprint, "peerFingerprint")?;
        let alias_opt = read_jstring_opt(env, &alias)?;
        let raw = engine.accept_pair_request(&fp, alias_opt.as_deref())?;
        Ok(json_ok_raw(&raw))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_incognitums_p2pecho_NativeTalkBridge_nativeRejectPairRequest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    peer_fingerprint: JString<'_>,
) -> jboolean {
    panic::catch_unwind(AssertUnwindSafe(|| {
        let engine = match unsafe { engine_ref(handle) } {
            Ok(e) => e,
            Err(_) => return 0,
        };
        let mut env_mut = env;
        let fp = match read_jstring_req(&mut env_mut, &peer_fingerprint, "peerFingerprint") {
            Ok(s) => s,
            Err(_) => return 0,
        };
        match engine.reject_pair_request(&fp) {
            Ok(true) => JNI_TRUE,
            _ => 0,
        }
    }))
    .unwrap_or(0)
}
