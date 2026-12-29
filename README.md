# rustyBrowser for Android

Fast, privacy-first Android browser built with a portable Rust core and native Android System `WebView` (MIT license; originally forked from [Hansolox80/gunwale](https://github.com/Hansolox80/gunwale)).

- **Native OS web engine:** Android System `WebView` (zero bundled browser engine).
- **Real Memory Saver & Energy Saver:** hidden non-audio tabs call `onPause()` and inactive tabs are genuinely **destroyed** (`WebView.destroy()`), keeping `WebView.saveState()` in a bounded in-memory LRU cache only (never written to disk).
- **Privacy & Ad/Tracker Blocker:** Rust `adblock` (`RuleEngine`), same-site guard, cosmetic CSS hiding, tracking-parameter stripping, HTTPS-Only upgrades, GPC/DNT headers, and conditional JS shields.
- **Isolated Private Browsing:** requires `WebViewFeature.MULTI_PROFILE` (`ProfileStore`, Chromium 119+). Zero SQLite, session, history, stats, or vault writes.
- **Zero-WebView New Tab & Phone/Tablet UI:** native `NewTabView` with compass branding, brand icons, greeting, gradient backgrounds, `+ Add shortcut`, `85%`–`120%` **UI scale**, **Frosted Glass UI**, 1-tap **Refresh / Stop**, **Desktop / Mobile site** toggle, and responsive 1/2/3-column sheets.
- **GitHub Releases Updater:** checks `https://api.github.com/repos/veDi2523/Browser/releases/latest` on demand via **Menu → Check for updates** or **Settings → About**.
- **Embedded internal pages:** `rustybrowser://` (`settings`, `history`, `bookmarks`, `downloads`, `passwords`, `stats`, `about`, `welcome`, `error`, `https-warning`) served from Rust on `https://rustybrowser.internal`.
- **Encrypted Vault & Autofill:** AES-256-GCM SQLite vault (`vault.sqlite3`); master key sealed by Android Keystore (`KeystoreVault.kt`); `BiometricPrompt` / device-PIN gate on `rustybrowser://passwords`.
- **Ghost Downloader 3 Companion (optional):** clean-room MIT-licensed client speaking GD3's loopback WebSocket RPC (`protocol v2`) + Android Intents + Media Sniffer with file-size probing. Falls back seamlessly to the built-in multi-part Rust downloader.
- **4-language i18n:** `en`, `pt-BR`, `fr`, `ru`.

## Download

Grab the latest signed release APK (`arm64-v8a` & `x86_64`, v2/v3 signed) and `SHA256SUMS.txt` from [Releases](https://github.com/veDi2523/Browser/releases).

```sh
sha256sum -c SHA256SUMS.txt
```

## Building

```bash
chmod +x scripts/build-apk.sh
./scripts/build-apk.sh
```

Output APK: `android/app/build/outputs/apk/debug/app-debug.apk` (or set `BUILD_TYPE=release`).

## Running Rust Core Tests

```bash
cargo test --lib
```

## License

MIT — see [LICENSE](LICENSE) and [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
