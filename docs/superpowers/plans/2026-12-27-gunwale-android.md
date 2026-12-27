# Gunwale for Android (`veDi2523/Browser`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a working, signed debug Android APK in `veDi2523/Browser` using a thin Kotlin Android shell over Gunwale's portable Rust core (`libgunwale_core.so` via JNI), preserving Gunwale's native-engine principle, Memory/Energy Saver, ad/tracker blocking, privacy shields, vault, multi-part downloader, SQLite storage, stats, i18n, and internal pages.

**Architecture:** Port Gunwale's portable Rust library modules (`adblock`, `privacy`, `navigation`, `tabs`, `memory`, `energy`, `config`, `storage`, `stats`, `favicons`, `downloads`, `downloader`, `vault`, `autofill`, `autocomplete`, `dialogs`, `loads`, `page_scripts`, `preload`, `private_mode`, `protocol`, `public_suffix`, `userscripts`, `zoom`, `i18n`, `ipc`, `branding`, `assets`, `owner_only`) into a `cdylib`+`rlib` crate with `ureq` TLS swapped from `native-tls` to `rustls`. Wrap the core in `android_jni` exposing JSON/byte JNI calls to a Kotlin shell (`MainActivity`, `TabWebViewManager`, `GunwaleWebViewClient`, `InternalIpcBridge`, `KeystoreVault`, `DownloadService`, `SystemSignals`, `ChromeBarView`, `NewTabView`, `TabSwitcherSheet`).

**Tech Stack:** Rust 1.100 (`edition = "2024"`), `jni` 0.21, `rusqlite` (bundled), `adblock` 0.13, `ureq` 3 (`rustls` + `webpki-roots`), `aes-gcm` 0.10, `serde`/`serde_json`, Android NDK `27.2.12479018`, `aarch64-linux-android` & `x86_64-linux-android`, Kotlin + Gradle (`compileSdk 35`, `targetSdk 35`, `minSdk 26`), `androidx.webkit`, `androidx.biometric`.

**Spec:** `docs/superpowers/specs/2026-12-27-gunwale-android-design.md`

## Global Constraints

- Package ID: `com.gunwale.browser`; App name: `Gunwale`; internal virtual origin: `https://gunwale.internal` mapped to/from `gunwale://<page>`.
- Target APIs: `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`; ABIs: `arm64-v8a` and `x86_64`.
- TLS on Android: `ureq` must use `rustls` (no `native-tls` / OpenSSL).
- SQLite: `rusqlite` with `bundled` feature and lean `LIBSQLITE3_FLAGS` from `.cargo/config.toml`.
- Zero desktop dependencies in Android build: no `tao`, `wry`, `muda`, `gtk`, `webkit2gtk`, `windows`, `objc2`.
- Memory Saver MUST call `WebView.destroy()` on sleeping tabs (keeping `saveState()` bundles in an in-memory LRU cache only, never on disk).
- Zero idle polling timers: sleep scheduling uses lifecycle events + at most one cancellable foreground `Handler.postDelayed` matching Rust's next due deadline (cancelled on `onStop`).
- Private Browsing: require `WebViewFeature.MULTI_PROFILE` (`ProfileStore`); gate behind an update prompt if unavailable; zero Gunwale SQLite/config/stats/vault disk writes; warn before downloads.
- Privileged IPC: never attach `@JavascriptInterface` globally to external web pages; use `WebViewCompat.addWebMessageListener` scoped to `https://gunwale.internal` (`isMainFrame == true`) when supported, or isolated internal-only WebViews on older WebViews.
- Vault: AES-256-GCM; master key sealed by Android Keystore (`setUserAuthenticationRequired(false)` for silent autofill), never store CVV; `BiometricPrompt` / device-PIN gate when viewing/copying plaintext passwords or exporting CSV if device has a lock screen.
- Downloads: run in `DownloadService` (`foregroundServiceType="dataSync"`), stage `.gwpart` in `filesDir/downloads_tmp` (not `cacheDir`), publish to `MediaStore.Downloads` on API 29+.
- `newtab` is a native zero-WebView view (`NewTabView.kt`), NOT an HTML page in `ui/pages/`.
- Preserve MIT license (`LICENSE`) and `THIRD-PARTY-NOTICES.md` attributing `Hansolox80/gunwale`.
- No KVM in this VM: verify via `cargo test`, NDK cross-compile (`arm64-v8a`, `x86_64`), Gradle `assembleDebug`, `aapt2 dump badging`, `unzip -l`, and `apksigner verify`.

## Review Focus

1. **Private Browsing tab restoration / leak on process death:** A user opens a private tab, then Android kills the process; restarting must restore only normal tabs from `session.json` and leave zero private URLs, cookies, downloads, or stats. (Test in Task 3: `session_excludes_private_tabs` and `private_mode_rejects_storage_and_vault_writes`.)
2. **Cross-origin iframe or redirected internal IPC spoofing:** A page loaded inside `https://gunwale.internal` embeds an iframe or navigates away and attempts to invoke `window.ipc.postMessage`; IPC must be rejected whenever `!isMainFrame` or the actual reported URL is not `https://gunwale.internal/<page>/`. (Test in Task 3: `ipc_rejects_non_internal_and_subframe_sources`.)
3. **Plain-HTTP `POST` under HTTPS-Only:** Submitting a form over `http://` when HTTPS-Only is enabled must route to `gunwale://https-warning` without silently replaying the `POST` body or downgrading. (Test in Task 3: `https_only_blocks_http_post_without_replay`.)
4. **Malformed/unknown `Sec-Fetch-Dest` in `shouldInterceptRequest`:** A subresource request with missing or unrecognized `Sec-Fetch-Dest` / `Accept` headers must default to `ResourceType::Other` (permissive) rather than crashing or falsely blocking a page load. (Test in Task 3: `resource_type_inference_defaults_to_other`.)
5. **Memory Saver deadline with audio-playing tab:** A background tab actively reporting audio playback must NEVER be selected for sleep or included as the next foreground deadline, even when past its idle timeout; stopping audio makes it eligible again. (Test in Task 3: `memory_saver_exempts_audio_tab_and_schedules_next_non_audio`.)

---

### Task 1: Import Portable Gunwale Rust Core & Assets

**Files:**
- Create: `Cargo.toml`, `.cargo/config.toml`, `.gitignore`, `LICENSE`, `THIRD-PARTY-NOTICES.md`, `build.rs`, `build/minify.rs`, `build/suffix_hash.rs`, `filters/*`, `assets/icons/*`, `ui/shared/*`, `ui/pages/*`, `ui/locales/*`
- Create: `src/` portable modules copied from `/home/antigravity/gunwale/src/`: `adblock.rs`, `assets.rs`, `autocomplete.rs`, `autofill.rs`, `branding.rs`, `config.rs`, `dialogs.rs`, `downloader.rs`, `downloads.rs`, `energy.rs`, `favicons.rs`, `i18n.rs`, `ipc.rs`, `loads.rs`, `memory.rs`, `navigation.rs`, `owner_only.rs`, `page_scripts.rs`, `preload.rs`, `privacy.rs`, `private_mode.rs`, `protocol.rs`, `public_suffix.rs`, `stats.rs`, `storage.rs`, `tabs.rs`, `userscripts.rs`, `vault.rs`, `zoom.rs`, `lib.rs`
- Create: `src/platform/mod.rs`, `src/platform/android.rs`

**Interfaces:**
- Produces: Clean `gunwale_core` library (`crate-type = ["cdylib", "rlib"]`) compiling and passing tests on host without `tao`, `wry`, `muda`, `gtk`, `webkit2gtk`, `windows`, or `objc2`.
- Produces: `platform::android` implementing: `EngineSwitches`, `ENGINE_DATABASES`, `allow_holes(&File)`, `seal_vault_key(&[u8]) -> Result<Vec<u8>, String>`, `unseal_vault_key(&[u8]) -> Result<Vec<u8>, String>`, `register_key_sealer(Box<dyn KeySealer>)`, `BatteryState` / `MemoryPressure` types.

- [ ] **Step 1: Copy portable files, license, filters, icons, UI assets, and build scripts from `/home/antigravity/gunwale` into `/home/antigravity/Browser`**
  Preserve directory layout; omit desktop-only `src/app/`, `src/main.rs`, `src/webview.rs`, `src/uninstaller.rs`, `src/updater.rs`, `src/update_install.rs`, `src/startup.rs`, `src/migration.rs`, `src/launch.rs`, `src/release_notes.rs`, `src/platform/{windows,linux,macos,instance,keyring,elevation,package,update}*`, `ui/chrome/`, `ui/overlay/`, `packaging/`, `benchmarks/`, `docs/screenshots/`.
- [ ] **Step 2: Create lean `Cargo.toml` for `gunwale_core`**
  - `name = "gunwale_core"`, `edition = "2024"`, `rust-version = "1.89"`, `crate-type = ["cdylib", "rlib"]`.
  - Swap `ureq` to `features = ["rustls", "gzip"]` (no `native-tls-no-default`); keep `adblock`, `rusqlite` (`bundled`), `aes-gcm`, `sha2`, `base64`, `miniz_oxide`, `url`, `percent-encoding`, `serde`, `serde_json`, `image`, `tracing`.
  - Remove `wry`, `tao`, `muda`, `directories`, desktop OS crates.
  - Add `jni = "0.21"` under `[target.'cfg(target_os = "android")'.dependencies]`.
  - Keep `[dev-dependencies]` (`addr`, `tempfile`) and `[profile.release]` tuning from upstream.
- [ ] **Step 3: Implement `src/platform/mod.rs` and `src/platform/android.rs`**
  - Remove the `compile_error!` blocking Android; provide clean host/Android portable stubs for `allow_holes`, `ENGINE_DATABASES`, `EngineSwitches`, `ResourceType` (matching `adblock.rs`), `KeySealer` trait (`Send + Sync`, default unix `0600` fallback only in host tests; Android registers `KeystoreVault` JNI sealer at startup).
- [ ] **Step 4: Decouple the ~6 desktop references in copied modules**
  - `src/branding.rs`: update `APP_ID` / package metadata to `com.gunwale.browser`, scheme `gunwale`, keep `PROTOCOL_SCHEME`.
  - `src/config.rs`: remove `UpdatePrefs` dependency on `updater.rs`, replace `startup::sanitize_startup_pages` with inline helper, replace `Paths::default()` `directories::ProjectDirs` with `Paths::from_dirs(config_dir, data_dir, cache_dir, downloads_dir)`.
  - `src/downloads.rs`: remove `directories::UserDirs`, accept explicit downloads dir parameter with safe fallback.
  - `src/ipc.rs`: inline minimal `HistoryRange`/`DuplicatePolicy` or remove unused desktop migration/updater IPC variants so `ipc.rs` compiles cleanly with zero desktop modules.
  - `src/vault.rs`: call `platform::seal_vault_key` / `platform::unseal_vault_key` (with Android Keystore sealer hook and `0600` host test fallback).
  - `src/protocol.rs`: replace `wry::http::{Request, Response, StatusCode, header}` with an engine-agnostic `pub struct InternalResponse { pub status: u16, pub content_type: String, pub headers: Vec<(String, String)>, pub body: Vec<u8> }`, mapping `https://gunwale.internal/<host>/` ↔ `gunwale://<host>`.
  - `src/lib.rs`: export all portable modules + `#[cfg(target_os = "android")] pub mod android_jni;`.
- [ ] **Step 5: Run `cargo test` on host to verify zero errors and all upstream unit tests pass**
  Run: `cargo test --lib`
  Expected: `test result: ok.` including `i18n` locale key parity across `en`, `pt-BR`, `fr`, `ru`, `adblock`, `privacy`, `vault`, `storage`, `navigation`, `tabs`, `memory`, `energy`, `downloader`, `public_suffix`.
- [ ] **Step 6: Commit**
  ```bash
  git add -A && git commit -m "feat: import portable Gunwale Rust core and assets"
  ```

---

### Task 2: Add `ui/mobile/` Bridge Shim, Responsive CSS & Mobile `protocol.rs` Wiring

**Files:**
- Create: `ui/mobile/ipc_shim.js`, `ui/mobile/mobile.css`
- Modify: `build.rs`, `src/protocol.rs`, `src/assets.rs`
- Test: inline `#[cfg(test)]` in `src/protocol.rs`

**Interfaces:**
- Consumes: `protocol::InternalPage`, `protocol::InternalResponse`, packed `ui/pages/*`, `ui/shared/*`, `ui/locales/*`
- Produces: `protocol::serve_path(url: &str, locale: &str, theme_hint: &str) -> Option<InternalResponse>` (injects `mobile.css` and `ipc_shim.js` into internal HTML pages; serves `/i18n.js`, `/assets/ql/*.svg`, favicons placeholder route, CSP header).
- Produces: `protocol::display_url_of(load_url: &str) -> String` and `protocol::load_url_of(display_url: &str) -> Option<String>`.

- [ ] **Step 1: Write failing tests in `src/protocol.rs`**
  - `maps_gunwale_scheme_to_internal_origin`: verifies `gunwale://settings` ↔ `https://gunwale.internal/settings/`.
  - `serves_settings_page_with_mobile_shim_and_csp`: asserts HTTP `200`, `text/html; charset=utf-8`, body contains `mobile.css`, `ipc_shim.js`, and response includes `Content-Security-Policy` header.
  - `rejects_unknown_internal_host`: asserts `serve_path("https://gunwale.internal/chrome/", ...)` and `newtab` return `None` (not tab-loadable on Android).
  - `serves_locale_js_and_quicklink_svgs`: asserts `/i18n.js` returns JS and `/assets/ql/github.svg` returns `image/svg+xml`.
- [ ] **Step 2: Run tests to verify failure**
  Run: `cargo test --lib protocol::tests`
  Expected: FAIL (missing `serve_path` / `mobile.css` / `ipc_shim.js`).
- [ ] **Step 3: Create `ui/mobile/ipc_shim.js` and `ui/mobile/mobile.css`**
  - `ipc_shim.js`: bridges `window.ipc = { postMessage(msg) { ... } }` to `window.__gunwaleIpc.postMessage(msg)` (set by `WebViewCompat.addWebMessageListener` or isolated internal bridge), queuing nothing globally and exposing no secrets.
  - `mobile.css`: responsive overrides at `max-width: 720px` for `settings`, `passwords`, `bookmarks`, `history`, `downloads`, `stats`, `welcome`, `about`, `error`, `https_warning` — single-column cards, 44px minimum touch targets, safe-area inset padding, hidden desktop-only controls (window controls, autostart, uninstaller, updater, desktop migration, split view).
- [ ] **Step 4: Register `ui/mobile/` in `build.rs` and implement `serve_path` / `display_url_of` / `load_url_of` in `src/protocol.rs`**
  - Serve `ui/mobile/ipc_shim.js` at `/mobile/ipc_shim.js` and `ui/mobile/mobile.css` at `/mobile/mobile.css`, and inject `<link>` / `<script>` tags into every tab-loadable internal HTML page.
- [ ] **Step 5: Run tests to verify pass**
  Run: `cargo test --lib protocol::tests`
  Expected: PASS.
- [ ] **Step 6: Commit**
  ```bash
  git add build.rs src/protocol.rs src/assets.rs ui/mobile/
  git commit -m "feat: add engine-agnostic internal protocol and mobile UI shim"
  ```

---

### Task 3: Engine-Agnostic `BrowserCore` Controller (`src/core.rs`)

**Files:**
- Create: `src/core.rs`
- Test: `src/core.rs` (`#[cfg(test)] mod tests`)

**Interfaces:**
- Consumes: `config`, `tabs`, `memory`, `energy`, `adblock`, `privacy`, `navigation`, `storage`, `stats`, `favicons`, `downloads`, `downloader`, `vault`, `autofill`, `autocomplete`, `dialogs`, `loads`, `page_scripts`, `preload`, `private_mode`, `protocol`, `userscripts`, `zoom`, `i18n`, `ipc`
- Produces:
  - `pub struct CoreInit { pub files_dir: String, pub cache_dir: String, pub downloads_dir: String, pub system_locale: String, pub dark_mode: bool, pub battery_level: i32, pub charging: bool, pub power_save: bool }`
  - `pub struct RequestDecision { pub action: RequestAction, pub redirect_url: Option<String>, pub resource_type: String }` (`Allow` | `Block` | `Redirect` | `HttpsWarning`)
  - `pub struct SleepPlan { pub sleep_tab_ids: Vec<u64>, pub next_check_ms: Option<i64> }`
  - `pub struct BrowserCore` methods: `new(CoreInit)`, `snapshot_json() -> String`, `new_tab(url: Option<&str>, private: bool) -> u64`, `close_tab(id: u64) -> String`, `activate_tab(id: u64) -> String`, `navigate_input(tab_id: u64, input: &str) -> String`, `on_page_started(tab_id: u64, url: &str) -> String`, `on_page_finished(tab_id: u64, url: &str, title: &str) -> String`, `on_audio_changed(tab_id: u64, playing: bool) -> SleepPlan`, `check_request(tab_id: u64, is_main_frame: bool, method: &str, url: &str, first_party: &str, sec_fetch_dest: &str, accept: &str) -> RequestDecision`, `evaluate_sleep(now_ms: i64, low_memory: bool) -> SleepPlan`, `page_scripts_for(tab_id: u64, url: &str) -> String`, `handle_ipc(tab_id: u64, actual_url: &str, is_main_frame: bool, json: &str) -> String`, `serve_internal(url: &str) -> Option<InternalResponse>`, `on_battery_changed(level: i32, charging: bool, power_save: bool) -> SleepPlan`, `save_session()`, `close_private_tabs()`, `new_tab_state_json() -> String`, `theme_tokens_json() -> String`, `list_tabs_json() -> String`, `omnibox_suggestions_json(query: &str) -> String`, `record_download_started(...) -> String`, `set_tab_zoom(tab_id: u64, delta: i8) -> f64`, `should_suppress_dialog(tab_id: u64, origin: &str) -> bool`.

- [ ] **Step 1: Write failing tests in `src/core.rs`**
  - `session_excludes_private_tabs`: open normal + private tab, call `save_session()`, reload `BrowserCore` from same temp dir → only normal tab restored.
  - `private_mode_rejects_storage_and_vault_writes`: navigate & record blocked tracker on private tab, call `vault` save via `handle_ipc` → stats unchanged, history empty, vault error returned.
  - `memory_saver_exempts_audio_tab_and_schedules_next_non_audio`: create 3 tabs (active, bg-audio past timeout, bg-idle with remaining timeout) → `evaluate_sleep` never includes bg-audio, returns `next_check_ms` for bg-idle; after `on_audio_changed(audio_tab, false)`, bg-audio becomes eligible.
  - `ipc_rejects_non_internal_and_subframe_sources`: call `handle_ipc` with `is_main_frame = false` on `https://gunwale.internal/settings/` and with `actual_url = "https://example.com"` → both rejected with error JSON, config untouched.
  - `https_only_blocks_http_post_without_replay`: enable HTTPS-Only, call `check_request(id, true, "POST", "http://example.com/login", ...)` → returns `RequestAction::HttpsWarning`, never `Redirect`.
  - `resource_type_inference_defaults_to_other`: pass empty/unknown `sec_fetch_dest` and `accept` → `resource_type == "other"` and does not panic or block benign requests.
  - `tracking_params_stripped_on_main_frame_get`: `check_request(id, true, "GET", "https://example.com/?utm_source=x&ok=1", ...)` → `Redirect` to `https://example.com/?ok=1`.
- [ ] **Step 2: Run tests to verify failure**
  Run: `cargo test --lib core::tests`
  Expected: FAIL (module not defined).
- [ ] **Step 3: Implement `src/core.rs` (`BrowserCore` + JSON DTOs + `infer_resource_type`)**
  Wire every portable Gunwale module cleanly behind `BrowserCore`, with zero Android/JNI imports so it is 100% unit-testable on host.
  - `serve_internal` handles `/api/favicon?url=...` (serving cached bytes from SQLite/LRU) and `/assets/ql/*.svg` in addition to internal HTML/JS/CSS/locales.
  - `handle_ipc` strictly gates privileged commands by `is_main_frame == true` and `protocol::page_of(actual_url)` matching `Capability::of`.
  - `page_scripts_for` returns `{"css": "...", "js": "..."}` with 0 bytes of JS for disabled protections and omits autofill write hooks in private mode.
  - `save_session()` filters out all `is_private` tabs before persisting `session.json`.
  - `evaluate_sleep()` queries `memory.rs` + `energy.rs`, respects `playing_audio` and `pinned`, and computes `next_check_ms` for the single foreground one-shot timer.
- [ ] **Step 4: Run tests to verify pass**
  Run: `cargo test --lib`
  Expected: ALL tests PASS (core + all upstream portable modules + i18n parity).
- [ ] **Step 5: Commit**
  ```bash
  git add src/core.rs src/lib.rs
  git commit -m "feat: add engine-agnostic BrowserCore orchestrator with tests"
  ```

---

### Task 4: Implement `src/android_jni/` & Cross-Compile for Android (`arm64-v8a`, `x86_64`)

**Files:**
- Create: `src/android_jni/mod.rs`, `src/android_jni/protocol_ffi.rs`
- Modify: `src/lib.rs`, `src/platform/android.rs`

**Interfaces:**
- Consumes: `BrowserCore` from `src/core.rs`, `platform::android::register_key_sealer`
- Produces JNI native functions bound to `com.gunwale.browser.NativeBridge`:
  - `nativeInit(env, cls, initJson: String, keySealerObj: jobject) -> String`
  - `nativeCall(env, cls, action: String, payloadJson: String) -> String` (dispatches tab/nav/sleep/battery/ipc/download/vault/autofill/stats/settings/newtab/theme actions cleanly to `BrowserCore`)
  - `nativeCheckRequest(env, cls, tabId: jlong, isMainFrame: jboolean, method: String, url: String, firstParty: String, secFetchDest: String, accept: String) -> String`
  - `nativeServeInternal(env, cls, url: String) -> jobjectArray` (returns `[status: String, mime: String, csp: String, body: ByteArray]` or `null`)
  - `nativeShutdown(env, cls)`

- [ ] **Step 1: Install Android NDK (`ndk;27.2.12479018`), Rust targets (`aarch64-linux-android`, `x86_64-linux-android`), and `cargo-ndk`**
  Run:
  ```bash
  yes | sdkmanager "ndk;27.2.12479018"
  rustup target add aarch64-linux-android x86_64-linux-android
  cargo install cargo-ndk --locked
  ```
- [ ] **Step 2: Implement `src/android_jni/mod.rs` and `src/android_jni/protocol_ffi.rs`**
  - Store `OnceLock<Mutex<BrowserCore>>` safely; store `JavaVM` + `GlobalRef` to `KeystoreVault` to implement `platform::android::KeySealer` (`seal(bytes)` / `unseal(bytes)` calling Kotlin `KeystoreVault.seal`/`unseal`).
  - Handle JNI errors cleanly without panicking across FFI (`catch_unwind` + error JSON).
  - Never log passwords, vault keys, cookies, or private tab URLs.
- [ ] **Step 3: Cross-compile `libgunwale_core.so` for `arm64-v8a` and `x86_64`**
  Run:
  ```bash
  ANDROID_NDK_HOME=/opt/android-sdk/ndk/27.2.12479018 cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build --release --lib
  ```
  Expected: `android/app/src/main/jniLibs/arm64-v8a/libgunwale_core.so` and `android/app/src/main/jniLibs/x86_64/libgunwale_core.so` created cleanly.
- [ ] **Step 4: Commit**
  ```bash
  git add src/android_jni/ src/lib.rs src/platform/android.rs
  git commit -m "feat: add JNI bridge and verify Android NDK cross-compile"
  ```

---

### Task 5: Scaffold Android Gradle Project & Native Runtime Infrastructure

**Files:**
- Create: `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, `android/gradlew` (or system `gradle` wrapper), `android/app/build.gradle.kts`, `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/res/values/themes.xml`, `android/app/src/main/res/values/strings.xml`, `android/app/src/main/res/xml/network_security_config.xml`, `android/app/src/main/res/xml/file_paths.xml`, launcher icons generated from `assets/icons/gunwale-256.png` (`mipmap-mdpi`..`mipmap-xxxhdpi` + adaptive `ic_launcher.xml`)
- Create: `android/app/src/main/java/com/gunwale/browser/GunwaleApp.kt`, `NativeBridge.kt`, `KeystoreVault.kt`, `SystemSignals.kt`, `InternalIpcBridge.kt`, `DownloadService.kt`

**Interfaces:**
- Consumes: `libgunwale_core.so` JNI methods from Task 4
- Produces:
  - `NativeBridge` Kotlin object wrapping `nativeInit`, `nativeCall`, `nativeCheckRequest`, `nativeServeInternal`, `nativeShutdown`
  - `KeystoreVault` (`@Keep` methods `seal(ByteArray): ByteArray` and `unseal(ByteArray): ByteArray` using Android Keystore AES-256-GCM with `setUserAuthenticationRequired(false)`)
  - `SystemSignals` reporting battery/charging/power-save & `ComponentCallbacks2` memory pressure
  - `InternalIpcBridge` attaching `WebViewCompat.addWebMessageListener` exclusively to `https://gunwale.internal` (`isMainFrame == true`) when `WEB_MESSAGE_LISTENER` is supported, with internal-only WebView isolation fallback
  - `DownloadService` (`foregroundServiceType="dataSync"`, `filesDir/downloads_tmp` staging, `MediaStore.Downloads` publishing on API 29+, `POST_NOTIFICATIONS` graceful degradation, API 35 `onTimeout` pause)

- [ ] **Step 1: Generate adaptive launcher icons from `assets/icons/gunwale-256.png` using Python/Pillow (or ImageMagick) into `res/mipmap-*`**
- [ ] **Step 2: Create Gradle build config, manifest, and XML resources**
  - `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, `applicationId = "com.gunwale.browser"`.
  - Dependencies: `androidx.core:core-ktx`, `androidx.appcompat:appcompat`, `androidx.webkit:webkit`, `androidx.biometric:biometric`, `com.google.android.material:material`.
  - Manifest permissions: `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion="28"`).
  - Intent filters: `MAIN`/`LAUNCHER` + `VIEW` for `http`/`https` (default browser support).
  - `DownloadService` with `android:foregroundServiceType="dataSync"`, `android:exported="false"`.
- [ ] **Step 3: Implement `GunwaleApp.kt`, `NativeBridge.kt`, `KeystoreVault.kt`, `SystemSignals.kt`, `InternalIpcBridge.kt`, `DownloadService.kt`**
  - Keep ProGuard/R8 `@Keep` annotations on `KeystoreVault.seal`/`unseal` and `NativeBridge`.
  - `KeystoreVault` uses `KeyGenParameterSpec` (`PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, `BLOCK_MODE_GCM`, `ENCRYPTION_PADDING_NONE`, 12-byte IV prepended to ciphertext).
- [ ] **Step 4: Commit**
  ```bash
  git add android/
  git commit -m "feat: scaffold Android app project, Keystore, IPC bridge, and download service"
  ```

---

### Task 6: Implement WebView Lifecycle, Memory Saver, Chrome UI & `MainActivity`

**Files:**
- Create: `android/app/src/main/java/com/gunwale/browser/TabWebViewManager.kt`, `GunwaleWebViewClient.kt`, `GunwaleChromeClient.kt`, `ChromeBarView.kt`, `NewTabView.kt`, `TabSwitcherSheet.kt`, `MainActivity.kt`

**Interfaces:**
- Consumes: `NativeBridge`, `InternalIpcBridge`, `SystemSignals`, `DownloadService`
- Produces: Complete working touch-first browser UI wired to Gunwale's Rust core:
  - `TabWebViewManager`: creates awake WebViews, enforces `ProfileStore` (`MULTI_PROFILE`) for private tabs (gated behind update prompt if unavailable), executes `Memory Saver` (`saveState()` in bounded LRU `LinkedHashMap` + `destroy()`), schedules one cancellable foreground `Handler.postDelayed` matching `SleepPlan.next_check_ms` (cancelled on `onStop`), calls `onPause()` on hidden non-audio tabs, calls `pauseTimers()` only on `onStop` when no audio tab plays, injects Rust-provided cosmetic CSS / JS shields / best-effort audio hook / autofill detector (never vault writes in private mode).
  - `GunwaleWebViewClient`: serves `https://gunwale.internal/*` from `NativeBridge.nativeServeInternal`, runs `NativeBridge.nativeCheckRequest` for HTTP/HTTPS, handles tracking-param redirects, HTTPS-Only upgrades & POST `https-warning`, navigation errors (`gunwale://error`), external app intents (`tel:`, `mailto:`, `geo:`, `intent:`).
  - `GunwaleChromeClient`: progress bar, title/favicon updates, JS `alert`/`confirm`/`prompt` gated by Rust `should_suppress_dialog`, file upload chooser (`ActivityResultContracts.StartActivityForResult`), fullscreen video container, permission requests.
  - `ChromeBarView`: compact touch-first omnibox bar (top or bottom via theme/prefs), security/shield badge with blocked count popover, tab counter pill, overflow menu (New Tab, Private Tab, Bookmarks, History, Downloads, Passwords, Stats, Find in Page, Desktop Site, Share, Settings, About), progress bar, live omnibox suggestions dropdown, inline find bar.
  - `NewTabView`: zero-WebView native New Tab driven by Rust `new_tab_state_json()` + `theme_tokens_json()` (clock, greeting, search box, quick links with icons/monograms).
  - `TabSwitcherSheet`: touch grid of normal & private tabs, Tab Groups headers/badges, Tab Search filter, sleeping-tab badge indicator, Close / New Tab / New Private Tab / Close All Private Tabs actions.
  - `MainActivity`: single Activity with edge-to-edge insets, synced status/nav bar colors, predictive/hardware back handling, `BiometricPrompt` gate helper for `gunwale://passwords` plaintext/export actions, `ACTION_VIEW` intent handling, `onStop` session save + timer cancel.

- [ ] **Step 1: Implement `TabWebViewManager.kt`, `GunwaleWebViewClient.kt`, and `GunwaleChromeClient.kt`**
- [ ] **Step 2: Implement `ChromeBarView.kt`, `NewTabView.kt`, and `TabSwitcherSheet.kt`**
- [ ] **Step 3: Implement `MainActivity.kt` wiring all views, lifecycle, `BiometricPrompt` password gate, share sheet, file chooser, and download warnings for Private Mode**
- [ ] **Step 4: Commit**
  ```bash
  git add android/app/src/main/java/com/gunwale/browser/
  git commit -m "feat: implement WebView manager, Memory Saver, touch chrome, and MainActivity"
  ```

---

### Task 7: Build Script, GitHub Actions CI, APK Verification & Docs

**Files:**
- Create: `scripts/build-apk.sh`, `.github/workflows/android.yml`, `README.md`

- [ ] **Step 1: Create `scripts/build-apk.sh`** (checks NDK & Rust targets, builds `arm64-v8a` & `x86_64` `.so` via `cargo-ndk`, copies into `android/app/src/main/jniLibs/`, runs Gradle `assembleDebug`, prints APK path and size).
- [ ] **Step 2: Create `.github/workflows/android.yml`** (on push/PR: runs `cargo test --lib`, builds `arm64-v8a` & `x86_64` `.so`, runs `assembleDebug`, uploads debug APK artifact).
- [ ] **Step 3: Run full build & verification**
  - `cargo test --lib` → PASS
  - `./scripts/build-apk.sh` → produces `android/app/build/outputs/apk/debug/app-debug.apk`
  - `aapt2 dump badging android/app/build/outputs/apk/debug/app-debug.apk` → verifies package `com.gunwale.browser`, `sdkVersion:'26'`, `targetSdkVersion:'35'`, launcher activity
  - `unzip -l android/app/build/outputs/apk/debug/app-debug.apk | grep libgunwale_core.so` → verifies both `arm64-v8a` and `x86_64` `.so` files are bundled
  - `apksigner verify --verbose android/app/build/outputs/apk/debug/app-debug.apk` → PASS
- [ ] **Step 4: Write concise `README.md`** covering architecture, Gunwale feature parity, Android WebView limitations (Private Browsing requires WebView 119+, best-effort background audio detection, `shouldInterceptRequest` header limits, no KVM test note), build steps, and on-device install/verification steps (`adb install -r ...`).
- [ ] **Step 5: Commit and push to `veDi2523/Browser`**
  ```bash
  git add scripts/build-apk.sh .github/workflows/android.yml README.md docs/
  git commit -m "build: add APK build script, CI workflow, and documentation"
  git push -u origin main
  ```
