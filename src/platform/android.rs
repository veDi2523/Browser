//! Android platform hooks: Keystore-backed vault key sealing and runtime
//! battery / memory pressure state.

use std::sync::{OnceLock, RwLock};

/// Seals and unseals the 32-byte AES-256-GCM vault master key using Android
/// Keystore (implemented in Kotlin `KeystoreVault.kt` and registered via JNI).
pub trait KeySealer: Send + Sync {
    fn seal(&self, plaintext: &[u8]) -> Result<Vec<u8>, String>;
    fn unseal(&self, ciphertext: &[u8]) -> Result<Vec<u8>, String>;
}

static KEY_SEALER: OnceLock<Box<dyn KeySealer>> = OnceLock::new();

/// Register the Android Keystore sealer once during `nativeInit`.
pub fn register_key_sealer(sealer: Box<dyn KeySealer>) {
    let _ = KEY_SEALER.set(sealer);
}

/// Magic header written in front of Android-Keystore-sealed `vault.key` files.
const KEYSTORE_MAGIC: &[u8] = b"GWKS1\0";

/// Seal the vault master key. On Android this MUST go through the registered
/// Keystore sealer; on host tests (when no sealer is registered) it stores the
/// key verbatim in a `0600` file (matching upstream Unix fallback).
pub fn seal_vault_key(key: &[u8]) -> Result<Vec<u8>, String> {
    if let Some(sealer) = KEY_SEALER.get() {
        let sealed = sealer.seal(key)?;
        if sealed.is_empty() {
            return Err("Android Keystore sealer returned empty ciphertext".to_string());
        }
        let mut out = Vec::with_capacity(KEYSTORE_MAGIC.len() + sealed.len());
        out.extend_from_slice(KEYSTORE_MAGIC);
        out.extend_from_slice(&sealed);
        return Ok(out);
    }
    #[cfg(target_os = "android")]
    {
        return Err("Android Keystore sealer is not registered".to_string());
    }
    #[cfg(not(target_os = "android"))]
    Ok(key.to_vec())
}

/// Unseal a previously sealed vault master key.
pub fn unseal_vault_key(stored: &[u8]) -> Result<Vec<u8>, String> {
    if let Some(rest) = stored.strip_prefix(KEYSTORE_MAGIC) {
        let sealer = KEY_SEALER
            .get()
            .ok_or_else(|| "Android Keystore sealer is not registered".to_string())?;
        return sealer.unseal(rest);
    }
    #[cfg(target_os = "android")]
    {
        return Err("vault key is not sealed by Android Keystore".to_string());
    }
    #[cfg(not(target_os = "android"))]
    Ok(stored.to_vec())
}

/// Latest battery/power-save state pushed from Android `BatteryManager` / `PowerManager`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BatteryState {
    /// 0..=100, or negative if unknown.
    pub level: i32,
    pub charging: bool,
    pub power_save: bool,
}

impl Default for BatteryState {
    fn default() -> Self {
        Self { level: -1, charging: false, power_save: false }
    }
}

static BATTERY_STATE: RwLock<BatteryState> = RwLock::new(BatteryState {
    level: -1,
    charging: false,
    power_save: false,
});

pub fn set_battery_state(state: BatteryState) {
    if let Ok(mut guard) = BATTERY_STATE.write() {
        *guard = state;
    }
}

pub fn battery_state() -> BatteryState {
    BATTERY_STATE.read().map(|g| *g).unwrap_or_default()
}
