# Gunwale for Android

Android port of [Hansolox80/gunwale](https://github.com/Hansolox80/gunwale) (MIT license) preserving Gunwale's core working principle and features:

- **Native OS web engine:** Android System `WebView` (zero bundled browser engine).
- **Real Memory Saver & Energy Saver:** hidden non-audio tabs call `onPause()` and inactive tabs are genuinely **destroyed** (`WebView.destroy()`), keeping `WebView.saveState()` in a bounded in-memory LRU cache only (never written to disk). Sleep evaluation runs on lifecycle transitions + a single cancellable foreground timer (`Handler.postDelayed`, cancelled on `onStop`).
- **Privacy & Ad/Tracker Blocker:** Gunwale's portable Rust `adblock` (`RuleEngine`), same-site guard, cosmetic CSS hiding, tracking-parameter stripping, HTTPS-Only upgrades (and non-replaying POST `https-warning` interstitial), GPC/DNT headers, and conditional JS shields (0 bytes JS when disabled).
- **Isolated Private Browsing:** requires `WebViewFeature.MULTI_PROFILE` (`ProfileStore`, Chromium 119+). Zero Gunwale SQLite, session, history, stats, or vault writes. On older WebViews without `MULTI_PROFILE`, Private Browsing shows an update prompt instead of leaking cookies.
- **Zero-WebView New Tab & Phone/Tablet Responsive UI:** lightweight native `NewTabView` (4-column quick links on phones, centered 6-column grid on tablets) with brand icons, greeting, gradient backgrounds, `+ Add shortcut`, proper `dp`/`sp` scaling (`85%`–`120%` **UI scale**), **Frosted Glass UI** option (translucent glass cards & blurred ambient backdrops on Android 12+), 1-tap **Refresh / Stop** button, **Desktop / Mobile site** toggle, and responsive 1/2/3-column tab switcher and media sniffer sheets.
- **Embedded internal pages:** Gunwale's own minified HTML/CSS/JS pages (`settings`, `history`, `bookmarks`, `downloads`, `passwords`, `stats`, `about`, `welcome`, `error`, `https-warning`) served from Rust via `shouldInterceptRequest` on `https://gunwale.internal` with origin-scoped `WebViewCompat.addWebMessageListener` IPC and phone/tablet responsive CSS (`ui/mobile/mobile.css`).
- **Encrypted Vault & Autofill:** lazy AES-256-GCM SQLite vault (`vault.sqlite3`); master key sealed by Android Keystore (`KeystoreVault.kt`); `BiometricPrompt` / device-PIN gate on `gunwale://passwords` when a lock screen is configured. Never stores CVV.
- **Foreground Downloads:** `DownloadService` (`foregroundServiceType="dataSync"`) staging temporary files in `filesDir/downloads_tmp` and publishing finished files to `MediaStore.Downloads` (API 29+), powered by Gunwale's multi-part Rust Range downloader.
- **Ghost Downloader 3 Companion Integration (optional):** clean-room MIT-licensed client speaking GD3's official loopback Browser Pairing WebSocket RPC (`protocol v2`, ports `14370`/`24370`/`34370`/`44370`/`38370`) plus Android Intent handoff (`ghostdownloader://wake`, `magnet:`, `ed2k:`, `thunder:`, `flashget:`, `qqdl:`, `ftp:`, `ftps:`), paired with a per-tab in-memory **Media Sniffer** (HLS `.m3u8`, DASH `.mpd`, video, audio) featuring **file size probing** (opt-in tap in Private Mode) and **"Send page to GD3 (yt-dlp)"**. Zero GPL-3.0 or Python code is bundled; falls back seamlessly to Gunwale's built-in Rust downloader if GD3 is disabled, not installed, or unreachable.
- **4-language i18n:** `en`, `pt-BR`, `fr`, `ru` with exact key parity tests.

## Download

Grab the latest stable **signed release APK** (`arm64-v8a` & `x86_64`, v2/v3 signed) and `SHA256SUMS.txt` directly from the [Releases](https://github.com/veDi2523/Browser/releases) page. Previous releases remain archived on the Releases page.

Verify the download checksum:
```sh
sha256sum -c SHA256SUMS.txt
```

## Building

Prerequisites:
- Rust (1.89+) with `aarch64-linux-android` and `x86_64-linux-android` targets
- `cargo-ndk`
- Android SDK (`platforms;android-35`, `build-tools;35.0.0`) & NDK (`27.2.12479018`)
- JDK 17 & Gradle 8.x

```bash
chmod +x scripts/build-apk.sh
./scripts/build-apk.sh
```

Output APK: `android/app/build/outputs/apk/debug/app-debug.apk`

Install on a connected device or emulator:
```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

## Running Rust Core Tests

```bash
cargo test --lib
```

## Known Android Platform Limitations

- **Private Browsing requires Android System WebView 119+** (`MULTI_PROFILE`). Older WebViews gate Private Mode with an update dialog.
- **Background audio detection is best-effort:** Android `WebView` has no native per-tab `isPlayingAudio()` API, so Gunwale injects a lightweight random-token-checked `<audio>`/`<video>` listener to exempt playing tabs from Memory Saver (cross-origin iframes/DRM/Web Audio may not report).
- **Subresource outbound headers:** Android's `shouldInterceptRequest` cannot inject arbitrary outbound request headers (`Sec-GPC`/`DNT`) or strip `Referer` on individual subresources; Gunwale attaches them on main-frame `loadUrl(url, extraHeaders)` and covers client-side APIs via JS shields.
- **Desktop-only features omitted:** frameless desktop window controls, `muda` menu bar, OS autostart, self-updater, in-app uninstaller, desktop browser migration, Split View, and system-wide Android `AutofillService` are not included in v1.
- **Build environment note:** Automated builds in headless Linux containers without `/dev/kvm` verify Rust unit tests, NDK cross-compilation, Gradle APK assembly, `aapt2`, `unzip -l`, and `apksigner`; live interactive UI testing should be run on a physical Android device or KVM-enabled emulator.

## License

MIT — see [LICENSE](LICENSE) and [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
