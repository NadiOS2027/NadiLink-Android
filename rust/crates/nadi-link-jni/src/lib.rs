//! JNI bridge exposing `AndroidLinkEngine` to Kotlin `org.nadios.link.nativebridge.NadiLinkNative`.

pub mod engine;

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::{Arc, OnceLock, RwLock};

use jni::JNIEnv;
use jni::JavaVM;
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jstring};
use nadi_link_core::protocol::{DeviceTier, RootExecResponse};
use serde::Serialize;
use serde_json::json;
use tokio::runtime::{Builder as RuntimeBuilder, Runtime};

use crate::engine::{AndroidLinkEngine, EngineCallbacks, StartedAndroidEngine};

struct EngineHolder {
    runtime: Runtime,
    engine: AndroidLinkEngine,
    _server_guard: StartedAndroidEngine,
}

static ENGINE_SLOT: OnceLock<RwLock<Option<EngineHolder>>> = OnceLock::new();

fn engine_lock() -> &'static RwLock<Option<EngineHolder>> {
    ENGINE_SLOT.get_or_init(|| RwLock::new(None))
}

fn init_android_logger() {
    #[cfg(target_os = "android")]
    {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("NadiLinkNative"),
        );
    }
}

fn ok_json() -> String {
    json!({ "ok": true }).to_string()
}

fn err_json(msg: impl std::fmt::Display) -> String {
    json!({ "ok": false, "error": msg.to_string() }).to_string()
}

fn to_jstring(env: &mut JNIEnv, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn read_jstring(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    if s.is_null() {
        return Ok(String::new());
    }
    env.get_string(s)
        .map(|js| js.into())
        .map_err(|e| format!("JNI get_string failed: {e}"))
}

fn read_jstring_array(env: &mut JNIEnv, arr: &JObjectArray) -> Result<Vec<String>, String> {
    if arr.is_null() {
        return Ok(Vec::new());
    }
    let len = env
        .get_array_length(arr)
        .map_err(|e| format!("JNI get_array_length failed: {e}"))?;
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        let obj = env
            .get_object_array_element(arr, i)
            .map_err(|e| format!("JNI array element {i} failed: {e}"))?;
        let jstr = JString::from(obj);
        let text = read_jstring(env, &jstr)?;
        if !text.is_empty() {
            out.push(text);
        }
    }
    Ok(out)
}

fn parse_tier(raw: &str) -> DeviceTier {
    match raw.trim().to_ascii_lowercase().as_str() {
        "color_os" | "coloros" => DeviceTier::ColorOs,
        "root" => DeviceTier::Root,
        "desktop" => DeviceTier::Desktop,
        _ => DeviceTier::Standard,
    }
}

fn with_engine<F>(f: F) -> String
where
    F: FnOnce(&EngineHolder) -> Result<String, String>,
{
    let guard = match engine_lock().read() {
        Ok(g) => g,
        Err(_) => return err_json("Engine lock poisoned"),
    };
    let Some(holder) = guard.as_ref() else {
        return err_json("Nadi Link engine is not started");
    };
    match f(holder) {
        Ok(s) => s,
        Err(e) => err_json(e),
    }
}

fn guarded_jstring<'a, F>(env: &mut JNIEnv<'a>, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv<'a>) -> String,
{
    let out = match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(s) => s,
        Err(_) => err_json("Unexpected panic inside NadiLinkNative"),
    };
    to_jstring(env, &out)
}

fn serialized_ok<T: Serialize>(key: &str, val: &T) -> String {
    json!({ "ok": true, key: val }).to_string()
}

struct JniEngineCallbacks {
    jvm: JavaVM,
    callback_ref: GlobalRef,
}

impl JniEngineCallbacks {
    fn invoke_void_json(&self, method_name: &str, json_payload: &str) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let Ok(jpayload) = env.new_string(json_payload) else {
            return;
        };
        let obj: JObject = jpayload.into();
        let _ = env.call_method(
            self.callback_ref.as_obj(),
            method_name,
            "(Ljava/lang/String;)V",
            &[JValue::Object(&obj)],
        );
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }
}

impl EngineCallbacks for JniEngineCallbacks {
    fn on_state_changed(&self, snapshot_json: &str) {
        self.invoke_void_json("onStateChanged", snapshot_json);
    }

    fn on_pairing_requested(&self, pair_json: &str) {
        self.invoke_void_json("onPairingRequested", pair_json);
    }

    fn on_clipboard_received(&self, clip_json: &str) {
        self.invoke_void_json("onClipboardReceived", clip_json);
    }

    fn on_file_received(&self, file_json: &str) {
        self.invoke_void_json("onFileReceived", file_json);
    }

    fn on_transfer_updated(&self, transfer_json: &str) {
        self.invoke_void_json("onTransferUpdated", transfer_json);
    }

    fn on_root_exec(&self, command: &str, timeout_secs: u64) -> Result<RootExecResponse, String> {
        let mut env = self
            .jvm
            .attach_current_thread()
            .map_err(|e| format!("Failed attaching thread for root exec: {e}"))?;
        let jcmd = env
            .new_string(command)
            .map_err(|e| format!("Failed allocating command jstring: {e}"))?;
        let jcmd_obj: JObject = jcmd.into();
        let res = env
            .call_method(
                self.callback_ref.as_obj(),
                "onRootExec",
                "(Ljava/lang/String;J)Ljava/lang/String;",
                &[JValue::Object(&jcmd_obj), JValue::Long(timeout_secs as i64)],
            )
            .map_err(|e| {
                let _ = env.exception_clear();
                format!("JNI onRootExec invocation failed: {e}")
            })?;

        let raw_obj = res
            .l()
            .map_err(|e| format!("Unexpected non-object return from onRootExec: {e}"))?;
        let jresp = JString::from(raw_obj);
        let raw_json = read_jstring(&mut env, &jresp)?;
        if raw_json.trim().is_empty() {
            return Err("Empty response from Android RootShellExecutor".to_string());
        }
        serde_json::from_str::<RootExecResponse>(&raw_json)
            .map_err(|e| format!("Invalid RootExecResponse JSON: {e}"))
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    state_dir: JString,
    staging_dir: JString,
    device_name: JString,
    tier: JString,
    capabilities: JObjectArray,
    callbacks: JObject,
) -> jstring {
    init_android_logger();
    guarded_jstring(&mut env, |env| {
        let state_dir = match read_jstring(env, &state_dir) {
            Ok(s) => PathBuf::from(s),
            Err(e) => return err_json(e),
        };
        let staging_dir = match read_jstring(env, &staging_dir) {
            Ok(s) => PathBuf::from(s),
            Err(e) => return err_json(e),
        };
        let device_name = match read_jstring(env, &device_name) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let tier_str = match read_jstring(env, &tier) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let caps = match read_jstring_array(env, &capabilities) {
            Ok(v) => v,
            Err(e) => return err_json(e),
        };
        let jvm = match env.get_java_vm() {
            Ok(vm) => vm,
            Err(e) => return err_json(format!("get_java_vm failed: {e}")),
        };
        let callback_ref = match env.new_global_ref(callbacks) {
            Ok(r) => r,
            Err(e) => return err_json(format!("new_global_ref failed: {e}")),
        };

        let mut lock = match engine_lock().write() {
            Ok(g) => g,
            Err(_) => return err_json("Engine lock poisoned"),
        };
        if let Some(existing) = lock.as_ref() {
            return serialized_ok("snapshot", &existing.engine.snapshot());
        }

        let runtime = match RuntimeBuilder::new_multi_thread()
            .worker_threads(4)
            .enable_all()
            .thread_name("nadi-link-rt")
            .build()
        {
            Ok(rt) => rt,
            Err(e) => return err_json(format!("Failed building Tokio runtime: {e}")),
        };

        let cb_arc: Arc<dyn EngineCallbacks> = Arc::new(JniEngineCallbacks { jvm, callback_ref });
        let parsed_tier = parse_tier(&tier_str);

        let started = match runtime.block_on(StartedAndroidEngine::start(
            state_dir,
            staging_dir,
            &device_name,
            parsed_tier,
            caps,
            cb_arc,
        )) {
            Ok(s) => s,
            Err(e) => return err_json(format!("Failed starting engine: {e}")),
        };

        let snap = started.engine.snapshot();
        *lock = Some(EngineHolder {
            engine: started.engine.clone(),
            runtime,
            _server_guard: started,
        });
        serialized_ok("snapshot", &snap)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeStop(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        let mut lock = match engine_lock().write() {
            Ok(g) => g,
            Err(_) => return err_json("Engine lock poisoned"),
        };
        if let Some(holder) = lock.take() {
            holder.engine.shutdown();
            holder
                .runtime
                .block_on(holder._server_guard.wait_until_shutdown());
        }
        ok_json()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeGetSnapshotJson(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| with_engine(|h| Ok(h.engine.snapshot_json())))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeGetPendingRemoteClipboardJson(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| Ok(h.engine.pending_remote_clipboard_json()))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeClearPendingRemoteClipboard(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| {
            h.engine.clear_pending_remote_clipboard();
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSetEnabled(
    mut env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| {
            h.engine.set_enabled(enabled != 0)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSetDeviceName(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let name = match read_jstring(env, &name) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.engine.set_device_name(&name)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSetSyncPaused(
    mut env: JNIEnv,
    _class: JClass,
    paused: jboolean,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| {
            h.engine.set_sync_paused(paused != 0)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSetTierAndCapabilities(
    mut env: JNIEnv,
    _class: JClass,
    tier: JString,
    capabilities: JObjectArray,
    allow_root_shell: jboolean,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let tier_str = match read_jstring(env, &tier) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let caps = match read_jstring_array(env, &capabilities) {
            Ok(v) => v,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.engine
                .set_tier_and_capabilities(parse_tier(&tier_str), caps, allow_root_shell != 0)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSetPeerClipboardEnabled(
    mut env: JNIEnv,
    _class: JClass,
    device_id: JString,
    enabled: jboolean,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let device_id = match read_jstring(env, &device_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.engine.set_peer_clipboard_enabled(&device_id, enabled != 0)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeTriggerRescan(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| {
            h.runtime.block_on(h.engine.trigger_rescan());
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeStartPair(
    mut env: JNIEnv,
    _class: JClass,
    device_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let device_id = match read_jstring(env, &device_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let session = h.runtime.block_on(h.engine.start_pair(&device_id))?;
            Ok(serialized_ok("session", &session))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeStartPairDirect(
    mut env: JNIEnv,
    _class: JClass,
    ip: JString,
    port: i32,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let ip = match read_jstring(env, &ip) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let clamped_port = if port <= 0 || port > 65535 {
            0
        } else {
            port as u16
        };
        with_engine(|h| {
            let session = h
                .runtime
                .block_on(h.engine.start_pair_direct(&ip, clamped_port))?;
            Ok(serialized_ok("session", &session))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeStartPairFromQrUri(
    mut env: JNIEnv,
    _class: JClass,
    uri: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let uri = match read_jstring(env, &uri) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let session = h.runtime.block_on(h.engine.start_pair_from_qr_uri(&uri))?;
            Ok(serialized_ok("session", &session))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeApprovePair(
    mut env: JNIEnv,
    _class: JClass,
    session_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let session_id = match read_jstring(env, &session_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let session = h.runtime.block_on(h.engine.approve_pair(&session_id))?;
            Ok(serialized_ok("session", &session))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeRejectPair(
    mut env: JNIEnv,
    _class: JClass,
    session_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let session_id = match read_jstring(env, &session_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.runtime.block_on(h.engine.reject_pair(&session_id))?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeUnpair(
    mut env: JNIEnv,
    _class: JClass,
    device_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let device_id = match read_jstring(env, &device_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.engine.unpair_peer(&device_id)?;
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativePushClipboardText(
    mut env: JNIEnv,
    _class: JClass,
    peer_id: JString,
    text: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let peer_id = match read_jstring(env, &peer_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let text = match read_jstring(env, &text) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let peer_opt = if peer_id.trim().is_empty() {
                None
            } else {
                Some(peer_id.as_str())
            };
            let count = h
                .runtime
                .block_on(h.engine.push_clipboard_text(peer_opt, &text))?;
            Ok(json!({ "ok": true, "sent_count": count }).to_string())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativePushClipboardImage(
    mut env: JNIEnv,
    _class: JClass,
    peer_id: JString,
    bytes: JByteArray,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let peer_id = match read_jstring(env, &peer_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let raw = match env.convert_byte_array(&bytes) {
            Ok(b) => b,
            Err(e) => return err_json(format!("Failed reading byte array: {e}")),
        };
        with_engine(|h| {
            let peer_opt = if peer_id.trim().is_empty() {
                None
            } else {
                Some(peer_id.as_str())
            };
            let count = h
                .runtime
                .block_on(h.engine.push_clipboard_image(peer_opt, &raw))?;
            Ok(json!({ "ok": true, "sent_count": count }).to_string())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativePullClipboard(
    mut env: JNIEnv,
    _class: JClass,
    peer_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let peer_id = match read_jstring(env, &peer_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let peer_opt = if peer_id.trim().is_empty() {
                None
            } else {
                Some(peer_id.as_str())
            };
            let clip = h.runtime.block_on(h.engine.pull_clipboard(peer_opt))?;
            Ok(serialized_ok("clipboard", &clip))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeSendFiles(
    mut env: JNIEnv,
    _class: JClass,
    peer_id: JString,
    paths: JObjectArray,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let peer_id = match read_jstring(env, &peer_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        let file_paths: Vec<PathBuf> = match read_jstring_array(env, &paths) {
            Ok(v) => v.into_iter().map(PathBuf::from).collect(),
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            let rec = h
                .runtime
                .block_on(h.engine.send_files_to_peer(&peer_id, file_paths))?;
            Ok(serialized_ok("transfer", &rec))
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeCancelTransfer(
    mut env: JNIEnv,
    _class: JClass,
    batch_id: JString,
) -> jstring {
    guarded_jstring(&mut env, |env| {
        let batch_id = match read_jstring(env, &batch_id) {
            Ok(s) => s,
            Err(e) => return err_json(e),
        };
        with_engine(|h| {
            h.engine.cancel_transfer(&batch_id);
            Ok(ok_json())
        })
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_nadios_link_nativebridge_NadiLinkNative_nativeClearTransfers(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    guarded_jstring(&mut env, |_| {
        with_engine(|h| {
            h.engine.clear_transfers();
            Ok(ok_json())
        })
    })
}
