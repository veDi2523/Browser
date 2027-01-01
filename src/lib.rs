//! Portable Rust core of rustyBrowser for Android.
//!
//! All browser logic (ad/tracker blocking, privacy shields, HTTPS-Only, tabs,
//! Memory Saver, Energy Saver, SQLite storage, stats, multi-part downloader,
//! encrypted vault, autofill, i18n, and embedded internal pages) lives here.
//! On Android, [`android_jni`] exposes [`core::BrowserCore`] to the thin Kotlin
//! shell via JNI.

pub mod adblock;
#[cfg(target_os = "android")]
pub mod android_jni;
pub mod assets;
pub mod autocomplete;
pub mod autofill;
pub mod branding;
pub mod config;
pub mod core;
pub mod dialogs;
pub mod downloader;
pub mod downloads;
pub mod energy;
pub mod favicons;
pub mod ghost_downloader;
pub mod i18n;
pub mod ipc;
pub mod loads;
pub mod memory;
pub mod navigation;
pub mod owner_only;
pub mod page_scripts;
pub mod platform;
pub mod preload;
pub mod privacy;
pub mod private_mode;
pub mod protocol;
mod public_suffix;
pub mod stats;
pub mod storage;
pub mod tabs;
pub mod userscripts;
pub mod video_ads;
pub mod vault;
pub mod zoom;
