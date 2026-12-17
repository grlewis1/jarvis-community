//! Hub token storage in Windows Credential Manager, write-only to the app.
//!
//! The token is the one secret the desktop shell owns. It is stored as a *generic credential*
//! under the community-edition target name `JarvisCommunity/hub-token`, which Windows encrypts at
//! rest with DPAPI under the current user. From the app's point of view the store is
//! **write-only**: no code path logs, displays, exports or persists the value; the settings window
//! only ever sees "present (N chars)" plus the store's name.
//!
//! There is no legacy secrets-file import. Tokens come only from the settings window or the
//! `JARVIS_HUB_TOKEN` environment override for the current process.

use std::fmt;

/// Credential Manager target name. Kept distinct from other JARVIS installs so a token stored by
/// one client is never read or overwritten by another.
pub const CM_TARGET: &str = "JarvisCommunity/hub-token";
/// keyring-style user/account name for the same entry.
pub const CM_USER: &str = "hub-token";
/// Testing/automation override. When set it wins for the current process only and is never stored.
pub const ENV_TOKEN: &str = "JARVIS_HUB_TOKEN";

/// Where the effective token came from. Only the *source* is ever shown or logged.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TokenSource {
    /// `JARVIS_HUB_TOKEN` in the environment (highest precedence, never persisted).
    EnvOverride,
    /// Read from Windows Credential Manager.
    CredentialManager,
    /// No token anywhere.
    Missing,
}

impl TokenSource {
    /// Human-readable provenance for the settings window.
    pub fn label(self) -> &'static str {
        match self {
            TokenSource::EnvOverride => {
                "JARVIS_HUB_TOKEN environment variable (overrides the stored token)"
            }
            TokenSource::CredentialManager => {
                "Windows Credential Manager · JarvisCommunity/hub-token (DPAPI)"
            }
            TokenSource::Missing => "not found",
        }
    }

    /// True when the token is held by the OS-protected store (or an explicit per-run override).
    pub fn secure(self) -> bool {
        matches!(self, TokenSource::EnvOverride | TokenSource::CredentialManager)
    }

    pub fn code(self) -> &'static str {
        match self {
            TokenSource::EnvOverride => "env",
            TokenSource::CredentialManager => "credential-manager",
            TokenSource::Missing => "missing",
        }
    }
}

/// Result of resolving the effective token: the value plus non-secret provenance.
#[derive(Clone)]
pub struct ResolvedToken {
    pub token: Option<String>,
    pub source: TokenSource,
    /// Last Credential Manager error, if any. Never contains the token.
    pub store_error: Option<String>,
}

impl ResolvedToken {
    pub fn present(&self) -> bool {
        self.token.is_some()
    }

    /// Character count only — the settings window shows this, never the value.
    pub fn length(&self) -> usize {
        self.token.as_ref().map(|t| t.chars().count()).unwrap_or(0)
    }
}

impl fmt::Debug for ResolvedToken {
    /// Redacted on purpose: a stray `dbg!`/log line must not leak the token.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ResolvedToken")
            .field("present", &self.present())
            .field("length", &self.length())
            .field("source", &self.source)
            .field("store_error", &self.store_error)
            .finish()
    }
}

/// Writable secret store. Abstracted so resolution logic is unit-testable without touching the
/// real Credential Manager.
pub trait TokenStore {
    /// Name shown in the settings window ("where it came from").
    fn backend(&self) -> &'static str;
    fn get(&self) -> Result<Option<String>, String>;
    fn set(&self, token: &str) -> Result<(), String>;
    fn delete(&self) -> Result<(), String>;
}

/// The real store: Windows Credential Manager, DPAPI-protected generic credential.
pub struct CredentialManagerStore;

impl TokenStore for CredentialManagerStore {
    fn backend(&self) -> &'static str {
        "Windows Credential Manager (DPAPI)"
    }

    fn get(&self) -> Result<Option<String>, String> {
        imp::read()
    }

    fn set(&self, token: &str) -> Result<(), String> {
        imp::write(token)
    }

    fn delete(&self) -> Result<(), String> {
        imp::delete()
    }
}

#[cfg(windows)]
mod imp {
    use super::CM_TARGET;
    use windows_sys::Win32::Foundation::ERROR_NOT_FOUND;
    use windows_sys::Win32::Security::Credentials::{
        CredDeleteW, CredFree, CredReadW, CredWriteW, CREDENTIALW, CRED_PERSIST_LOCAL_MACHINE,
        CRED_TYPE_GENERIC,
    };

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    pub fn read() -> Result<Option<String>, String> {
        read_target(CM_TARGET)
    }

    fn read_target(target_name: &str) -> Result<Option<String>, String> {
        let target = wide(target_name);
        let mut credential: *mut CREDENTIALW = std::ptr::null_mut();
        let ok = unsafe { CredReadW(target.as_ptr(), CRED_TYPE_GENERIC, 0, &mut credential) };
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            if err.raw_os_error() == Some(ERROR_NOT_FOUND as i32) {
                return Ok(None);
            }
            return Err(format!("Credential Manager read failed: {err}"));
        }
        if credential.is_null() {
            return Ok(None);
        }
        let entry = unsafe { &*credential };
        let size = entry.CredentialBlobSize as usize;
        let token = if size > 0 && !entry.CredentialBlob.is_null() {
            let blob = unsafe { std::slice::from_raw_parts(entry.CredentialBlob, size) };
            String::from_utf8(blob.to_vec())
                .map_err(|_| "stored credential is not valid UTF-8".to_string())
        } else {
            Ok(String::new())
        };
        unsafe { CredFree(credential as *const core::ffi::c_void) };
        token.map(|t| {
            let trimmed = t.trim();
            if trimmed.is_empty() {
                None
            } else {
                Some(trimmed.to_string())
            }
        })
    }

    pub fn write(token: &str) -> Result<(), String> {
        write_target(CM_TARGET, token)
    }

    fn write_target(target_name: &str, token: &str) -> Result<(), String> {
        let mut target = wide(target_name);
        let mut user = wide(super::CM_USER);
        let mut blob = token.as_bytes().to_vec();
        let mut credential = CREDENTIALW::default();
        credential.Type = CRED_TYPE_GENERIC;
        credential.TargetName = target.as_mut_ptr();
        credential.UserName = user.as_mut_ptr();
        credential.CredentialBlobSize = blob.len() as u32;
        credential.CredentialBlob = blob.as_mut_ptr();
        credential.Persist = CRED_PERSIST_LOCAL_MACHINE;
        let ok = unsafe { CredWriteW(&credential, 0) };
        // Best effort: do not leave the plaintext token in a heap buffer longer than needed.
        blob.iter_mut().for_each(|b| *b = 0);
        if ok == 0 {
            return Err(format!(
                "Credential Manager write failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        Ok(())
    }

    pub fn delete() -> Result<(), String> {
        delete_target(CM_TARGET)
    }

    fn delete_target(target_name: &str) -> Result<(), String> {
        let target = wide(target_name);
        let ok = unsafe { CredDeleteW(target.as_ptr(), CRED_TYPE_GENERIC, 0) };
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            // Not being there is the desired end state.
            if err.raw_os_error() == Some(ERROR_NOT_FOUND as i32) {
                return Ok(());
            }
            return Err(format!("Credential Manager delete failed: {err}"));
        }
        Ok(())
    }

    /// Test-only probe against a throwaway entry (never the real credential), proving the Win32
    /// Credential Manager path this module relies on actually works on this machine.
    #[cfg(test)]
    pub fn probe_roundtrip(tag: &str) -> Result<(), String> {
        let target = format!("{CM_TARGET}/probe-{tag}");
        let value = "credential-manager-probe";
        write_target(&target, value)?;
        let read_back = read_target(&target)?;
        let deleted = delete_target(&target);
        deleted?;
        match read_back.as_deref() {
            Some(v) if v == value => Ok(()),
            other => Err(format!("roundtrip mismatch: {other:?}")),
        }
    }
}

#[cfg(not(windows))]
mod imp {
    pub fn read() -> Result<Option<String>, String> {
        Err("Windows Credential Manager is only available on Windows".to_string())
    }

    pub fn write(_token: &str) -> Result<(), String> {
        Err("Windows Credential Manager is only available on Windows".to_string())
    }

    pub fn delete() -> Result<(), String> {
        Err("Windows Credential Manager is only available on Windows".to_string())
    }
}

/// Trim and validate a token pasted by the user. A hub may issue tokens of any length, so the
/// desktop does not impose a format; it only rejects empty values and control characters.
pub fn normalize_token(raw: &str) -> Result<String, String> {
    let token = raw.trim();
    if token.is_empty() {
        return Err("the hub token is empty".to_string());
    }
    if token.chars().any(char::is_control) {
        return Err("the hub token contains control characters".to_string());
    }
    if token.len() > 4096 {
        return Err("the hub token is too long (max 4096 bytes)".to_string());
    }
    Ok(token.to_string())
}

/// Resolve the effective token: `JARVIS_HUB_TOKEN` for this run, else Credential Manager.
pub fn resolve(store: &dyn TokenStore, env_token: Option<&str>) -> ResolvedToken {
    if let Some(token) = env_token.and_then(|t| normalize_token(t).ok()) {
        return ResolvedToken {
            token: Some(token),
            source: TokenSource::EnvOverride,
            store_error: None,
        };
    }

    let mut store_error = None;
    match store.get() {
        Ok(Some(t)) if !t.trim().is_empty() => {
            return ResolvedToken {
                token: Some(t.trim().to_string()),
                source: TokenSource::CredentialManager,
                store_error: None,
            };
        }
        Ok(_) => {}
        Err(e) => {
            store_error = Some(e);
        }
    }

    ResolvedToken {
        token: None,
        source: TokenSource::Missing,
        store_error,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    #[derive(Default)]
    struct FakeStore {
        value: Mutex<Option<String>>,
        fail_get: bool,
        fail_set: bool,
        writes: Mutex<u32>,
    }

    impl FakeStore {
        fn with_token(t: &str) -> Self {
            let s = Self::default();
            *s.value.lock().unwrap() = Some(t.to_string());
            s
        }
        fn failing() -> Self {
            Self {
                fail_get: true,
                fail_set: true,
                ..Default::default()
            }
        }
        fn stored(&self) -> Option<String> {
            self.value.lock().unwrap().clone()
        }
        fn write_count(&self) -> u32 {
            *self.writes.lock().unwrap()
        }
    }

    impl TokenStore for FakeStore {
        fn backend(&self) -> &'static str {
            "fake store"
        }
        fn get(&self) -> Result<Option<String>, String> {
            if self.fail_get {
                return Err("get failed".to_string());
            }
            Ok(self.value.lock().unwrap().clone())
        }
        fn set(&self, token: &str) -> Result<(), String> {
            if self.fail_set {
                return Err("set failed".to_string());
            }
            *self.writes.lock().unwrap() += 1;
            *self.value.lock().unwrap() = Some(token.to_string());
            Ok(())
        }
        fn delete(&self) -> Result<(), String> {
            *self.value.lock().unwrap() = None;
            Ok(())
        }
    }

    const TOKEN_A: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const TOKEN_B: &str = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    #[test]
    fn reads_from_credential_manager() {
        let store = FakeStore::with_token(TOKEN_A);
        let r = resolve(&store, None);
        assert_eq!(r.source, TokenSource::CredentialManager);
        assert_eq!(r.token.as_deref(), Some(TOKEN_A));
        assert_eq!(store.write_count(), 0);
    }

    #[test]
    fn env_override_wins_and_is_not_persisted() {
        let store = FakeStore::default();
        let r = resolve(&store, Some(TOKEN_B));
        assert_eq!(r.source, TokenSource::EnvOverride);
        assert_eq!(r.token.as_deref(), Some(TOKEN_B));
        assert_eq!(store.write_count(), 0);
        assert!(store.stored().is_none());
    }

    #[test]
    fn missing_and_failed_store_are_reported_honestly() {
        let r = resolve(&FakeStore::default(), None);
        assert_eq!(r.source, TokenSource::Missing);
        assert!(r.token.is_none());
        assert_eq!(r.length(), 0);

        let r = resolve(&FakeStore::failing(), None);
        assert_eq!(r.source, TokenSource::Missing);
        assert!(r.store_error.is_some());
    }

    #[test]
    fn debug_never_contains_the_token() {
        let store = FakeStore::with_token(TOKEN_A);
        let r = resolve(&store, None);
        let text = format!("{r:?}");
        assert!(!text.contains(TOKEN_A), "Debug must redact the token: {text}");
    }

    #[test]
    fn accepts_generic_tokens_and_trims_whitespace() {
        assert_eq!(normalize_token("short").unwrap(), "short");
        assert_eq!(normalize_token("  token with spaces  ").unwrap(), "token with spaces");
        assert_eq!(normalize_token(TOKEN_A).unwrap(), TOKEN_A);
        assert!(normalize_token("").is_err());
        assert!(normalize_token("   ").is_err());
        assert!(normalize_token("bad\nline").is_err());
        assert_eq!(CM_TARGET, "JarvisCommunity/hub-token");
        assert_eq!(CM_USER, "hub-token");
    }

    /// Opt-in proof that the real Win32 Credential Manager path works on this machine. It uses a
    /// throwaway target under the community name and deletes it again.
    /// Run with: `cargo test -- --ignored`
    #[test]
    #[cfg(windows)]
    #[ignore = "writes a temporary entry to the real Windows Credential Manager"]
    fn credential_manager_roundtrip_on_this_machine() {
        super::imp::probe_roundtrip(&std::process::id().to_string())
            .expect("Windows Credential Manager write/read/delete roundtrip");
    }
}
