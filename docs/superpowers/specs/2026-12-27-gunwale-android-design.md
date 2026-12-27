# Gunwale for Android (`veDi2523/Browser`) — Design Document

**Date:** 2026-12-27  
**Target repo:** `https://github.com/veDi2523/Browser` (currently empty)  
**Upstream reference:** `https://github.com/Hansolox80/gunwale` (`v1.0.0-beta.7.1`, MIT license)

---

## 1. Intent & Why

Port **Gunwale** to a working, installable **Android APK** in `veDi2523/Browser` that preserves Gunwale's exact working principle and feature set on mobile:

- **Native OS web engine:** Android System `WebView` (zero bundled browser engine, tiny APK, low RAM).
- **Real Memory Saver & Energy Saver:** hidden non-audio tabs call `onPause()` and inactive tabs are genuinely **destroyed** (`WebView.destroy()`) per Gunwale's Rust `memory.rs` + `energy.rs` policy, preserving URL, title, favicon, group, pinned state, and (in-memory during process lifetime) `WebView.saveState()` back/forward history & scroll position to restore seamlessly on wake.
- **Near-zero idle CPU & GPU:** event-driven Rust core + Android lifecycle callbacks + one cancellable foreground `Handler.postDelayed` matching Rust's next due sleep deadline (cancelled on `onStop`, identical to upstream's `ControlFlow::WaitUntil`); zero repeating polling timers.
- **Same core browser functions:** ad & tracker blocking (`adblock`), privacy shields & HTTPS-Only & tracking-parameter stripping, isolated Private Browsing, tabs & Tab Groups & Tab Search, bookmarks/history/downloads/zoom, multi-part HTTP Range downloader, AES-256-GCM encrypted vault & in-app autofill, local statistics, themes & customization, 4-language i18n (`en`, `pt-BR`, `fr`, `ru`), native zero-WebView New Tab, and Gunwale's internal pages (`settings`, `history`, `bookmarks`, `downloads`, `passwords`, `stats`, `about`, `welcome`, `error`, `https-warning`).

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Produce a **working, signed debug Android APK** built from `veDi2523/Browser` containing a real cross-compiled Rust core (`libgunwale_core.so` for `arm64-v8a` and `x86_64`).
- Reuse Gunwale's portable Rust modules directly rather than rewriting core browser logic in Kotlin.
- Serve Gunwale's existing minified HTML/CSS/JS internal pages (`ui/pages/*`, `ui/shared/*`, `ui/locales/*`) from Rust via `shouldInterceptRequest`, adapted for mobile touch viewports.
- Support Android-native fundamentals: hardware/gesture back & forward, edge-to-edge system bar insets, soft keyboard handling, touch controls, file upload chooser, Android share sheet, external intent links (`tel:`, `mailto:`, `geo:`, app links), foreground-service downloads published to `MediaStore.Downloads`, and dark/light system bars synced to active Gunwale theme.
- Include unit tests for the Rust core (`cargo test` on host), a reproducible build script (`scripts/build-apk.sh`), and a GitHub Actions workflow (`.github/workflows/android.yml`) that builds & uploads the APK artifact.
- Preserve MIT license attribution & `THIRD-PARTY-NOTICES.md` from upstream `Hansolox80/gunwale`.

### Non-Goals
- Desktop-only features with no sensible Android equivalent: frameless desktop titlebar/window controls (`− □ ×`), `muda` menu bar, OS autostart (`startup.rs`), in-app self-updater/rollback (`updater.rs`/`update_install.rs`), in-app uninstaller (`uninstaller.rs`), desktop browser profile migration (`migration.rs`), single-instance Unix socket (`instance.rs`), hover cards, desktop right-click menus, and Windows/Linux/macOS platform backends.
- Desktop Split View (`Ctrl+Alt+S`) in v1.
- Android system-wide `AutofillService` / Autofill Framework integration in v1 (autofill is in-page JS + in-app prompt, matching desktop Gunwale).
- Google Play Store signing/publishing automation or release keystore secrets in the repo.
- Bundling an alternative web engine (Servo/GeckoView/Chromium).

### Anti-Goals (failures even if it compiles)
- Stubbing out the Rust core with Kotlin reimplementations (e.g., fake adblocker, fake SQLite, fake vault).
- Keeping every tab's `WebView` alive in RAM instead of actually calling `destroy()` when Memory Saver sleeps it.
- Running a periodic busy-loop timer while the app is idle or backgrounded.
- Silently storing Private Browsing cookies/history/form data/stats in the normal profile or on disk.
- Storing payment card CVV codes in the vault.
- Storing the vault's AES-256 master key unencrypted in a world-readable file or committing any secrets.
- Exposing privileged IPC (`@JavascriptInterface`) to arbitrary external websites or cross-origin iframes.

## 3. Constraints & Environment

- **Build environment:** Linux x86_64 VM with `rustc 1.100.0`, `cargo`, `rustup`, Java, Gradle, Android SDK at `/opt/android-sdk` (`platforms;android-34/35/36`, `build-tools;33.0.2/34.0.0/35.0.0`, `platform-tools`, `cmdline-tools`).
- **Tools to install at build time:** Android NDK (`ndk;27.2.12479018` via `sdkmanager`), Rust targets (`aarch64-linux-android`, `x86_64-linux-android`), and `cargo-ndk` (or NDK linker config).
- **No `/dev/kvm` in VM:** Verification here covers:
  1. `cargo test` on host (portable Rust core + locale parity + adblock + privacy + vault + storage + JNI contract tests).
  2. Cross-compilation of `libgunwale_core.so` for `arm64-v8a` and `x86_64`.
  3. Full Gradle APK build (`assembleDebug`), APK inspection (`aapt2 dump badging`, `unzip -l` verifying `.so` ABIs & assets, `apksigner verify`).
  4. Kotlin compilation / unit tests.
  Live visual testing happens on a physical Android device or KVM-enabled emulator.
- **Network/TLS on Android:** `ureq` switches from `native-tls` to `rustls` with `webpki-roots` (pure Rust TLS, zero OpenSSL cross-compile).
- **SQLite on Android:** `rusqlite` with `bundled` compiles SQLite via NDK clang using `.cargo/config.toml` lean flags.
- **Target API:** `minSdk = 26` (Android 8.0), `compileSdk = 35`, `targetSdk = 35`.
- **App identity:** Package ID `com.gunwale.browser`, app name `Gunwale`, internal virtual origin `https://gunwale.internal` (mapped to/from display URL `gunwale://<page>` in Rust & Kotlin — matching WebView2's `https://gunwale.<host>/` design).

## 4. Approaches Considered

| Approach | How it works | Trade-offs | Decision |
|----------|-------------|------------|----------|
| **1. Thin Kotlin Android shell + Gunwale Rust core via JNI** | Port Gunwale's portable Rust modules into `libgunwale_core.so` (`cdylib`), expose a typed JSON JNI API (`jni` crate), and drive Android's native `WebView`, lifecycle, Keystore, foreground downloads, and touch chrome from a minimal Kotlin app. Serve Gunwale's own `ui/pages/` & `ui/locales/` through `shouldInterceptRequest`. | Small Kotlin/JNI glue layer (~1,500–2,000 lines) rather than 100% pure Rust, but gets full `shouldInterceptRequest` ad/tracker blocking, real `WebView.destroy()` Memory Saver, `ProfileStore` private mode, Android Keystore, back gesture, keyboard, file chooser, foreground downloads, and clean Gradle APK packaging. | **Selected** |
| **2. Direct `tao` + `wry` Android port (`android-activity`)** | Keep upstream `tao` + `wry` shell and add `src/platform/android.rs`. | Closer to upstream layout, but `wry` on Android exposes limited WebView hooks — request interception, multi-tab destroy/wake, private profiles, Keystore, file chooser, and touch navigation still require custom JNI/Kotlin shims anyway, and desktop chrome CSS doesn't fit mobile. | Rejected |
| **3. Pure-Rust browser engine (e.g. Servo)** | Embed Servo instead of Android WebView. | Contradicts Gunwale's core principle (OS native web engine), huge APK size, high RAM, and poor compatibility. | Rejected |

## 5. Key Engineering Decisions (Builder Calls)

The following calls resolve Android platform constraints while keeping Gunwale's principles intact:

1. **Private Browsing isolation (`MULTI_PROFILE` required):** Use `androidx.webkit.ProfileStore` (`WebViewFeature.MULTI_PROFILE`, System WebView Chromium 119+) to give Private Browsing a dedicated isolated profile wiped when the last private tab closes, plus zero Gunwale SQLite/config/stats/vault disk writes. On older WebViews lacking `MULTI_PROFILE`, **gate Private Browsing behind an explicit dialog prompting to update Android System WebView** rather than silently leaking private cookies into the normal profile or wiping the user's normal logins.
2. **Scoped IPC bridge (no global `@JavascriptInterface` on web pages):** Keep `minSdk = 26`, and **never** attach privileged IPC to external web `WebView` instances. When `WebViewFeature.WEB_MESSAGE_LISTENER` is available (WebView 81+), attach `WebViewCompat.addWebMessageListener` exclusively to origin `https://gunwale.internal` and enforce `isMainFrame == true` in the listener. For older WebViews, keep internal pages in dedicated internal-only `WebView`s that block navigation off `https://gunwale.internal` (creating a fresh web `WebView` when navigating out to the web). Rust's `ipc.rs` double-checks capability against the actual URL reported on the main thread. External web tabs only receive an unprivileged, per-tab random-token-checked message hook for best-effort audio state & login/autofill form detection (never in Private Mode for vault writes).
3. **New Tab source of truth (native zero-WebView view):** Upstream Gunwale draws New Tab inside the top bar web view (`ui/chrome/ntp.js`) so opening a New Tab costs **zero extra WebViews**. On Android, `NewTabView.kt` mirrors this directly: a lightweight native Android view rendered from Rust's `NewTabPrefs`, theme tokens, `i18n` strings, quicklinks (embedded SVGs/monograms), and SQLite favicon cache. `newtab` is therefore **not** an HTML page in `ui/pages/` and opens instantaneously with zero WebView overhead.
4. **Memory Saver `saveState` & foreground scheduling:** Keep `WebView.saveState()` `Bundle`s in a bounded **in-memory** LRU cache for the current process lifetime (never written to disk, so private/stale bundles never leak or crash after WebView updates); persist only `session.json` (URL, title, favicon key, group, pinned, active tab) for process-death restoration (excluding private tabs). Trigger sleep checks on `tabSwitch`, `onStop`, `onTrimMemory`/`onLowMemory`, and page finish, **plus** a single cancellable foreground `Handler.postDelayed` set to the next due tab's `memory.rs` deadline (cancelled immediately on `onStop` and never repeating when idle).
5. **Per-tab audio detection & `WebView.onPause()`:** Android `WebView` has no per-tab `isPlayingAudio()` API, and `WebView.pauseTimers()` is process-global. Never call `pauseTimers()` while foregrounded (only on `onStop` when no active audio tab exists). Hidden non-audio tabs call `webView.onPause()`. Use best-effort injected JS (`<audio>`/`<video>` `play`/`pause`/`ended` listeners) reported via the token-checked web hook to exempt playing tabs from Memory Saver sleeping; note cross-origin iframes/DRM/Web Audio limitations transparently in docs/`about`.
6. **Foreground-service downloads (`targetSdk = 35`) & Private Mode downloads:** Run active Rust `downloader.rs` transfers inside a Kotlin `DownloadService` (`foregroundServiceType="dataSync"`) with progress/pause/cancel notification (`POST_NOTIFICATIONS` requested on API 33+; degrades gracefully if denied), handling API 35 `onTimeout` cleanly by pausing resumable transfers. Stage temp `.gwpart` files in `filesDir/downloads_tmp` (never `cacheDir` where the OS can evict active downloads), then publish finished files into `MediaStore.Downloads` (API 29+) and delete the staged copy. Private Mode downloads display a brief warning ("file will remain on device"), omit all SQLite `downloads` / `stats` records, and read cookies only from the isolated private `ProfileStore`.
7. **Autofill & `gunwale://passwords` lock:** Autofill uses in-page JS detection + an in-app bottom-sheet prompt (no system `AutofillService` in v1). `KeystoreVault.kt` seals the 32-byte random master key in `vault.key` (`0600`) with an Android Keystore AES-256-GCM key (`setUserAuthenticationRequired(false)` so lazy unlock and autofill work seamlessly). Viewing/copying plaintext passwords or exporting CSV on `gunwale://passwords` gates behind `BiometricPrompt` (with device-PIN/pattern fallback) whenever the device has a secure lock screen configured.
8. **Navigation & `shouldInterceptRequest` split:**
   - **Pre-load (`loadUrl`) & `shouldOverrideUrlLoading`:** Rust handles omnibox resolution (`navigation.rs`), tracking-parameter stripping, and HTTPS-Only upgrades for GET navigations and redirects.
   - **`shouldInterceptRequest`:** Serves `https://gunwale.internal/*` directly from Rust with strict CSP; runs `adblock` + privacy exception + same-site checks on subresources; hard-blocks non-GET/POST plain-HTTP requests under HTTPS-Only by routing to `https-warning` without replaying POST bodies; attaches `GPC`/`DNT` headers on main-frame `loadUrl(url, extraHeaders)` (and JS shields for client-side APIs).
   - **`resourceType` inference:** Parse `Sec-Fetch-Dest`, `Accept`, and URL extension heuristics into `Script`, `Stylesheet`, `Image`, `Font`, `Media`, `Xmlhttprequest`, `Subdocument`, or `Document`; default to `Other` (permissive) when unknown so fewer sites break.

## 6. Architecture & File Layout

```text
veDi2523/Browser/
├── Cargo.toml                  # Rust lib crate: gunwale_core [cdylib, rlib]
├── Cargo.lock
├── .cargo/config.toml          # Lean LIBSQLITE3_FLAGS
├── build.rs, build/            # Upstream minifier, compressor, public suffix table builder
├── filters/                    # Upstream builtin.txt, annoyances.txt, public_suffixes.txt
├── assets/icons/               # Upstream ship-mark SVG, quicklinks, launcher icons
├── ui/
│   ├── shared/                 # Upstream tokens.css, motion.css, common.js, shortcuts.js
│   ├── pages/                  # Upstream settings, history, bookmarks, downloads, passwords, stats, about, welcome, error, https_warning, notfound
│   ├── locales/                # Upstream en.json, pt-BR.json, fr.json, ru.json (100% key parity)
│   └── mobile/                 # mobile.css (touch sizing/responsive layout) + ipc_shim.js (bridges window.ipc.postMessage -> scoped WebMessageListener / internal WebView)
├── src/
│   ├── lib.rs                  # Portable modules + android_jni (on cfg(target_os = "android"))
│   ├── adblock.rs              # Brave adblock engine, snapshots, cosmetic CSS, same-site guard
│   ├── privacy.rs              # Privacy presets, exceptions, tracking stripper, HTTPS-Only, JS shields
│   ├── navigation.rs           # Omnibox URL vs search, normalization, security indicator
│   ├── tabs.rs                 # Tab model, pinning, sleeping, closed stack, groups, MRU, search
│   ├── memory.rs               # Memory Saver sleep policy & next-due-deadline calculation
│   ├── energy.rs               # Energy Saver policy (driven by Android BatteryManager/PowerManager)
│   ├── config.rs               # config.json + session.json (Android filesDir passed at init)
│   ├── storage.rs              # SQLite WAL worker thread (history, bookmarks, folders, zoom, favicons, downloads, stats)
│   ├── stats.rs                # Local SQLite statistics recorder (zero Private Mode tracking)
│   ├── favicons.rs             # Async favicon fetch (ureq + rustls), monogram fallback, LRU + TTL
│   ├── downloads.rs            # Download model, naming, Content-Disposition parsing
│   ├── downloader.rs           # Multi-part parallel HTTP Range download engine (ureq + rustls)
│   ├── vault.rs                # Lazy AES-256-GCM vault (key sealed via Android Keystore)
│   ├── autofill.rs             # Origin-matched login/autofill logic
│   ├── autocomplete.rs         # Omnibox suggestion ranking
│   ├── dialogs.rs              # Repeated alert/confirm/prompt suppression rule
│   ├── loads.rs                # LoadId tracking for stale failure suppression
│   ├── page_scripts.rs         # On-demand scripts (find, scroll, block probe) + reply parsers
│   ├── preload.rs              # Opt-in preconnect/prefetch policy
│   ├── private_mode.rs         # Ephemeral session guard & cleanup helpers
│   ├── protocol.rs             # Engine-agnostic InternalPage <-> https://gunwale.internal/<host> + packed asset serving
│   ├── public_suffix.rs        # Compact PSL table lookup
│   ├── userscripts.rs          # Per-site Custom CSS & isolated JS manager
│   ├── zoom.rs                 # Per-domain zoom levels
│   ├── i18n.rs                 # Partitioned compressed locale loader (en, pt-BR, fr, ru)
│   ├── ipc.rs                  # Typed IPC commands + capability authorization
│   ├── branding.rs             # App name, scheme, package IDs, repo URL
│   ├── assets.rs               # Packed asset reader
│   ├── owner_only.rs           # 0700 / 0600 file permissions
│   ├── platform/
│   │   ├── mod.rs              # Android target enabled
│   │   └── android.rs          # Android platform hooks (dirs, Keystore seal/unseal callback, battery/memory state)
│   └── android_jni/
│       ├── mod.rs              # Safe BrowserCore behind Mutex + JNI exports
│       ├── events.rs           # Typed JSON event payloads dispatched back to Kotlin
│       └── protocol_ffi.rs     # Internal page/asset bytes + MIME + headers for shouldInterceptRequest
├── android/
│   ├── settings.gradle.kts, build.gradle.kts, gradle.properties
│   └── app/
│       ├── build.gradle.kts    # AGP 8.x, Kotlin, androidx.webkit, androidx.biometric, compileSdk 35, minSdk 26
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── res/            # Adaptive launcher icons, themes, network_security_config, file_paths
│           └── java/com/gunwale/browser/
│               ├── GunwaleApp.kt
│               ├── MainActivity.kt
│               ├── NativeBridge.kt
│               ├── TabWebViewManager.kt
│               ├── GunwaleWebViewClient.kt
│               ├── GunwaleChromeClient.kt
│               ├── InternalIpcBridge.kt     # Scoped addWebMessageListener (81+) & internal-only fallback
│               ├── KeystoreVault.kt
│               ├── DownloadService.kt       # ForegroundService(dataSync) + MediaStore.Downloads publisher
│               ├── SystemSignals.kt         # Battery/power-save + ComponentCallbacks2 trim/low-memory
│               ├── ChromeBarView.kt         # Touch-first top/bottom omnibox, shield badge, tab pill, progress, find bar, suggestions
│               ├── NewTabView.kt            # Zero-WebView native New Tab (clock, greeting, search, quicklinks)
│               └── TabSwitcherSheet.kt      # Touch tab grid, Tab Groups, Private Tabs toggle, Tab Search
├── scripts/
│   └── build-apk.sh
└── .github/workflows/
    └── android.yml
```

## 7. What's Left to the Builder

- Exact crate versions when swapping `ureq` TLS (`rustls` + `webpki-roots`) and adding `jni`, keeping `Cargo.lock` minimal and compatible with `rustc 1.100.0` / `edition = "2024"`.
- Exact AGP / Gradle wrapper / Kotlin / `androidx.webkit` / `androidx.biometric` versions compatible with installed `platforms;android-35` and `build-tools;35.0.0`.
- Visual polish for `ui/mobile/mobile.css` at 360–430dp phone widths, adaptive launcher icons from `assets/icons/gunwale-256.png`, and `ACTION_VIEW` (`http`/`https`) browser intent filters.
- Optional bottom omnibox toggle using Gunwale's appearance settings.
- Phased build order:
  1. Clone upstream `gunwale` as reference, initialize `veDi2523/Browser`, bring in portable Rust core + strip desktop modules + swap `ureq` TLS + pass `cargo test` on host.
  2. Refactor `protocol.rs` to be `wry`-free, add `platform/android.rs` + `android_jni/`, install NDK + Rust Android targets, cross-compile `arm64-v8a` & `x86_64`.
  3. Scaffold `android/` Gradle project, implement native shell, scoped IPC, Memory/Energy Saver, `ProfileStore` private mode, `KeystoreVault` + `BiometricPrompt`, `DownloadService`, `NewTabView`, `ChromeBarView`, `TabSwitcherSheet`, and `ui/mobile/`.
  4. Build & verify signed debug APK (`assembleDebug`, `aapt2`, `apksigner`, `unzip -l`), add `scripts/build-apk.sh` & `.github/workflows/android.yml`, commit and push to `veDi2523/Browser`.

## 8. Open Risks

- **No KVM emulator in this VM:** APK runtime behavior cannot be interactively launched on-screen inside this sandbox; mitigated by Rust unit tests, JNI contract tests, Kotlin compilation, APK binary inspection, and clear on-device test instructions.
- **`shouldInterceptRequest` outbound headers:** Android WebView cannot inject `GPC`/`DNT` headers or strip `Referer` on individual subresources; covered on main-frame `loadUrl(url, extraHeaders)` and via conditional JS shields for client-side APIs.
