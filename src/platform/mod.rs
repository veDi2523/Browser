//! Platform abstraction for Android and host unit tests.
//!
//! Android wires a [`KeySealer`] backed by Android Keystore AES-256-GCM at
//! startup via JNI. Host tests fall back to raw `0600` file storage so vault
//! unit tests run identically without an Android runtime.

use std::fs::File;

pub mod android;
pub use android::*;

/// Database filenames pre-created with `0600` permissions before an engine opens them.
pub const ENGINE_DATABASES: &[&str] = &[];

/// Whether the native web engine provides its own declarative content blocker.
pub const CONTENT_BLOCKING: bool = false;

/// Switches read when the engine starts.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct EngineSwitches {
    pub hardware_acceleration: bool,
    pub smart_screen: bool,
    pub capture_videos: bool,
}

/// Hint the OS that a partially written download file may be sparse.
pub fn allow_holes(_file: &File) {}

/// Whether the OS engine process has exited (always true on Android where WebView is in-process).
pub fn engine_ended() -> bool {
    true
}

/// Desktop keyring is not used on Android; Android Keystore seals `vault.key` via [`KeySealer`].
pub fn keyring() -> Option<&'static dyn crate::vault::Keyring> {
    None
}
