//! JNI bridge exposing [`BrowserCore`] to `com.gunwale.browser.NativeBridge`.
//!
//! All calls are panic-guarded with `catch_unwind`, never log secrets or
//! private URLs, and delegate vault key sealing directly to Android Keystore
//! via [`AndroidKeySealer`].

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Mutex, OnceLock};

use jni::JNIEnv;
use jni::JavaVM;
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jlong, jobjectArray, jstring};
use serde_json::{Value, json};

use crate::core::{BrowserCore, CoreInit};
use crate::platform::android::{self, KeySealer};

mod protocol_ffi;

static CORE: OnceLock<Mutex<BrowserCore>> = OnceLock::new();

struct AndroidKeySealer {
    vm: JavaVM,
    sealer: GlobalRef,
}

impl KeySealer for AndroidKeySealer {
    fn seal(&self, plaintext: &[u8]) -> Result<Vec<u8>, String> {
        call_sealer(&self.vm, &self.sealer, "seal", plaintext)
    }

    fn unseal(&self, ciphertext: &[u8]) -> Result<Vec<u8>, String> {
        call_sealer(&self.vm, &self.sealer, "unseal", ciphertext)
    }
}

fn call_sealer(vm: &JavaVM, obj: &GlobalRef, method: &str, input: &[u8]) -> Result<Vec<u8>, String> {
    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("failed to attach JNI thread: {e}"))?;
    let j_in: JByteArray = env
        .byte_array_from_slice(input)
        .map_err(|e| format!("failed to allocate byte array: {e}"))?;
    let ret = env
        .call_method(obj.as_obj(), method, "([B)[B", &[JValue::Object(&j_in)])
        .map_err(|e| {
            let _ = env.exception_clear();
            format!("KeystoreVault.{method} failed: {e}")
        })?;
    let out_obj = ret
        .l()
        .map_err(|e| format!("KeystoreVault.{method} returned non-object: {e}"))?;
    if out_obj.is_null() {
        return Err(format!("KeystoreVault.{method} returned null"));
    }
    let out_arr = JByteArray::from(out_obj);
    env.convert_byte_array(out_arr)
        .map_err(|e| format!("failed to convert KeystoreVault.{method} bytes: {e}"))
}

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn make_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn with_core<F: FnOnce(&mut BrowserCore) -> String>(f: F) -> String {
    let Some(mutex) = CORE.get() else {
        return json!({"ok": false, "error": "core not initialized"}).to_string();
    };
    let mut guard = match mutex.lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    f(&mut guard)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_gunwale_browser_NativeBridge_nativeInit(
    mut env: JNIEnv,
    _cls: JClass,
    init_json: JString,
    key_sealer: JObject,
) -> jstring {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("GunwaleCore"),
    );
    let raw = get_string(&mut env, &init_json);
    let out = catch_unwind(AssertUnwindSafe(|| {
        if !key_sealer.is_null()
            && let (Ok(vm), Ok(gref)) = (env.get_java_vm(), env.new_global_ref(&key_sealer))
        {
            android::register_key_sealer(Box::new(AndroidKeySealer { vm, sealer: gref }));
        }
        let init: CoreInit = match serde_json::from_str(&raw) {
            Ok(i) => i,
            Err(e) => return json!({"ok": false, "error": format!("bad init json: {e}")}).to_string(),
        };
        let core = BrowserCore::new(init);
        let snap = json!({
            "ok": true,
            "tabs": serde_json::from_str::<Value>(&core.list_tabs_json()).unwrap_or(Value::Null),
            "theme": serde_json::from_str::<Value>(&core.theme_tokens_json()).unwrap_or(Value::Null),
            "newTab": serde_json::from_str::<Value>(&core.new_tab_state_json()).unwrap_or(Value::Null),
            "onboardingCompleted": core.config.onboarding_completed,
            "language": &core.config.language,
            "httpsOnly": core.config.privacy.https_only,
            "adBlockEnabled": core.config.privacy.ad_blocker && core.config.adblock.enabled,
        })
        .to_string();
        if let Some(existing) = CORE.get() {
            if let Ok(mut guard) = existing.lock() {
                *guard = core;
            }
        } else {
            let _ = CORE.set(Mutex::new(core));
        }
        snap
    }))
    .unwrap_or_else(|_| json!({"ok": false, "error": "panic during nativeInit"}).to_string());
    make_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_gunwale_browser_NativeBridge_nativeCall(
    mut env: JNIEnv,
    _cls: JClass,
    action: JString,
    payload_json: JString,
) -> jstring {
    let act = get_string(&mut env, &action);
    let payload_str = get_string(&mut env, &payload_json);
    let out = catch_unwind(AssertUnwindSafe(|| {
        let p: Value = serde_json::from_str(&payload_str).unwrap_or(Value::Null);
        with_core(|core| dispatch_action(core, &act, &p))
    }))
    .unwrap_or_else(|_| json!({"ok": false, "error": "panic during nativeCall"}).to_string());
    make_jstring(&mut env, &out)
}

fn dispatch_action(core: &mut BrowserCore, action: &str, p: &Value) -> String {
    match action {
        "newTab" => {
            let url = p.get("url").and_then(Value::as_str);
            let private = p.get("private").and_then(Value::as_bool).unwrap_or(false);
            let id = core.new_tab(url, private);
            json!({"ok": true, "id": id, "tabs": serde_json::from_str::<Value>(&core.list_tabs_json()).unwrap_or(Value::Null)}).to_string()
        }
        "closeTab" => {
            let id = p.get("id").and_then(Value::as_u64).unwrap_or(0);
            core.close_tab(id)
        }
        "closePrivateTabs" => core.close_private_tabs(),
        "activateTab" => {
            let id = p.get("id").and_then(Value::as_u64).unwrap_or(0);
            core.activate_tab(id)
        }
        "listTabs" => core.list_tabs_json(),
        "navigateInput" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let input = p.get("input").and_then(Value::as_str).unwrap_or("");
            core.navigate_input(tab_id, input)
        }
        "onPageStarted" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let url = p.get("url").and_then(Value::as_str).unwrap_or("");
            core.on_page_started(tab_id, url);
            json!({"ok": true}).to_string()
        }
        "onPageFinished" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let url = p.get("url").and_then(Value::as_str).unwrap_or("");
            let title = p.get("title").and_then(Value::as_str).unwrap_or("");
            core.on_page_finished(tab_id, url, title)
        }
        "onAudioChanged" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let playing = p.get("playing").and_then(Value::as_bool).unwrap_or(false);
            let plan = core.on_audio_changed(tab_id, playing);
            serde_json::to_string(&plan).unwrap_or_else(|_| "{}".to_string())
        }
        "onBatteryChanged" => {
            let level = p.get("level").and_then(Value::as_i64).unwrap_or(-1) as i32;
            let charging = p.get("charging").and_then(Value::as_bool).unwrap_or(false);
            let power_save = p.get("powerSave").and_then(Value::as_bool).unwrap_or(false);
            let plan = core.on_battery_changed(level, charging, power_save);
            serde_json::to_string(&plan).unwrap_or_else(|_| "{}".to_string())
        }
        "evaluateSleep" => {
            let now_ms = p.get("nowMs").and_then(Value::as_i64).unwrap_or(0);
            let low_memory = p.get("lowMemory").and_then(Value::as_bool).unwrap_or(false);
            let plan = core.evaluate_sleep(now_ms, low_memory);
            serde_json::to_string(&plan).unwrap_or_else(|_| "{}".to_string())
        }
        "pageScripts" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let url = p.get("url").and_then(Value::as_str).unwrap_or("");
            core.page_scripts_for(tab_id, url)
        }
        "ipc" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let actual_url = p.get("actualUrl").and_then(Value::as_str).unwrap_or("");
            let is_main_frame = p.get("isMainFrame").and_then(Value::as_bool).unwrap_or(false);
            let body = p.get("body").and_then(Value::as_str).unwrap_or("");
            core.handle_ipc(tab_id, actual_url, is_main_frame, body)
        }
        "themeTokens" => core.theme_tokens_json(),
        "newTabState" => core.new_tab_state_json(),
        "suggestions" => {
            let query = p.get("query").and_then(Value::as_str).unwrap_or("");
            core.omnibox_suggestions_json(query)
        }
        "toggleBookmark" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let url = p.get("url").and_then(Value::as_str).unwrap_or("");
            let title = p.get("title").and_then(Value::as_str).unwrap_or("");
            let saved = core.toggle_bookmark(tab_id, url, title);
            json!({"ok": true, "bookmarked": saved}).to_string()
        }
        "setZoom" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let delta = p.get("delta").and_then(Value::as_i64).unwrap_or(0) as i8;
            let level = core.set_tab_zoom(tab_id, delta);
            json!({"ok": true, "zoom": level}).to_string()
        }
        "dialogPolicy" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            json!({"policy": core.dialog_policy(tab_id)}).to_string()
        }
        "dialogClosed" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let refuse = p.get("refuseMore").and_then(Value::as_bool).unwrap_or(false);
            core.dialog_closed(tab_id, refuse);
            json!({"ok": true}).to_string()
        }
        "recordDownload" => {
            let tab_id = p.get("tabId").and_then(Value::as_u64).unwrap_or(0);
            let url = p.get("url").and_then(Value::as_str).unwrap_or("");
            let path = p.get("path").and_then(Value::as_str).unwrap_or("");
            let file_name = p.get("fileName").and_then(Value::as_str).unwrap_or("");
            let id = core.record_download(tab_id, url, path, file_name);
            json!({"ok": true, "id": id}).to_string()
        }
        "finishDownload" => {
            let id = p.get("id").and_then(Value::as_i64).unwrap_or(-1);
            let ok = p.get("ok").and_then(Value::as_bool).unwrap_or(false);
            let received = p.get("received").and_then(Value::as_u64).unwrap_or(0);
            let total = p.get("total").and_then(Value::as_u64).unwrap_or(0);
            let final_path = p.get("finalPath").and_then(Value::as_str);
            core.finish_download(id, ok, received, total, final_path);
            json!({"ok": true}).to_string()
        }
        "internalUrl" => {
            let page = p.get("page").and_then(Value::as_str).unwrap_or("");
            json!({"url": BrowserCore::internal_url_for(page)}).to_string()
        }
        "saveSession" => {
            core.save_session();
            core.flush_stats();
            json!({"ok": true}).to_string()
        }
        "stats" => core.stats_json(),
        _ => json!({"ok": false, "error": format!("unknown action: {action}")}).to_string(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_gunwale_browser_NativeBridge_nativeCheckRequest(
    mut env: JNIEnv,
    _cls: JClass,
    tab_id: jlong,
    is_main_frame: jboolean,
    method: JString,
    url: JString,
    first_party: JString,
    sec_fetch_dest: JString,
    accept: JString,
) -> jstring {
    let m = get_string(&mut env, &method);
    let u = get_string(&mut env, &url);
    let fp = get_string(&mut env, &first_party);
    let dest = get_string(&mut env, &sec_fetch_dest);
    let acc = get_string(&mut env, &accept);
    let out = catch_unwind(AssertUnwindSafe(|| {
        with_core(|core| {
            let decision = core.check_request(
                tab_id as u64,
                is_main_frame != 0,
                &m,
                &u,
                &fp,
                &dest,
                &acc,
            );
            serde_json::to_string(&decision)
                .unwrap_or_else(|_| r#"{"action":"allow","redirectUrl":null,"resourceType":"other"}"#.to_string())
        })
    }))
    .unwrap_or_else(|_| r#"{"action":"allow","redirectUrl":null,"resourceType":"other"}"#.to_string());
    make_jstring(&mut env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_gunwale_browser_NativeBridge_nativeServeInternal(
    mut env: JNIEnv,
    _cls: JClass,
    url: JString,
) -> jobjectArray {
    let u = get_string(&mut env, &url);
    let res = catch_unwind(AssertUnwindSafe(|| {
        let mutex = CORE.get()?;
        let guard = mutex.lock().ok()?;
        guard.serve_internal(&u)
    }))
    .ok()
    .flatten();
    let Some(internal_res) = res else {
        return std::ptr::null_mut();
    };
    protocol_ffi::into_jni_array(&mut env, internal_res).unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_gunwale_browser_NativeBridge_nativeShutdown(
    _env: JNIEnv,
    _cls: JClass,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(mutex) = CORE.get()
            && let Ok(mut guard) = mutex.lock()
        {
            guard.save_session();
            guard.flush_stats();
        }
    }));
}
