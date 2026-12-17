//! Client config (schema v2), migration, atomic persistence and secret-free export.
//!
//! `settings.json` holds *client preferences only*. The hub token lives in Windows Credential
//! Manager (see `token.rs`) and is never serialised here. Loading tolerates every failure: an
//! unreadable/corrupt file is quarantined next to the original and the app boots on defaults, so a
//! bad config can never stop the desktop shell from starting.
//!
//! Persistence is atomic: write `<file>.tmp`, fsync it, then rename over `<file>`. A crash never
//! leaves a half-written settings file.

use serde::{Deserialize, Serialize};
use std::io::Write;
use std::path::{Path, PathBuf};

/// Current schema. v1 is a pre-schema file without `schemaVersion`.
pub const CURRENT_SCHEMA_VERSION: u32 = 2;
pub const LEGACY_SCHEMA_VERSION: u32 = 1;
pub const DEFAULT_HOTKEY: &str = "Ctrl+Shift+J";
pub const DEFAULT_HUB_URL: &str = "http://127.0.0.1:8099";

/// Keys that would mean a secret leaked into an export/import document. Matched exactly and
/// case-insensitively.
const SECRET_KEYS: &[&str] = &[
    "token",
    "hub.token",
    "hub_token",
    "hubtoken",
    "tokenhash",
    "token_hash",
    "password",
    "passwd",
    "secret",
    "api_key",
    "apikey",
    "bearer",
];

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct WindowPlacement {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
    pub maximized: bool,
}

/// Client settings only. Persona, models, budgets, watches and skills stay on the hub.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Settings {
    /// Bumped by migrations; a file without it is treated as a pre-schema file.
    #[serde(rename = "schemaVersion", default = "legacy_schema_version")]
    pub schema_version: u32,
    pub hub_url: String,
    #[serde(default = "default_true")]
    pub auto_sign_in: bool,
    /// X button: true = hide to tray (default), false = quit the app.
    #[serde(default = "default_true")]
    pub close_to_tray: bool,
    /// Start with Windows. Opt-in: false unless the user enables it in Settings.
    #[serde(default)]
    pub start_with_windows: bool,
    /// Global hotkey preset, e.g. "Ctrl+Shift+J" (see `parse_hotkey`).
    #[serde(default = "default_hotkey")]
    pub hotkey: String,
    /// Last window bounds/maximised state; absent in older settings files and on first run.
    #[serde(default)]
    pub window: Option<WindowPlacement>,
}

fn legacy_schema_version() -> u32 {
    LEGACY_SCHEMA_VERSION
}

pub fn default_true() -> bool {
    true
}

pub fn default_hotkey() -> String {
    DEFAULT_HOTKEY.to_string()
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            schema_version: CURRENT_SCHEMA_VERSION,
            hub_url: DEFAULT_HUB_URL.to_string(),
            auto_sign_in: true,
            close_to_tray: true,
            start_with_windows: false,
            hotkey: default_hotkey(),
            window: None,
        }
    }
}

/// Environment reads are injected so the loader (and its provenance flags) can be unit-tested.
pub trait EnvProvider {
    fn get(&self, key: &str) -> Option<String>;
}

pub struct ProcessEnv;

impl EnvProvider for ProcessEnv {
    fn get(&self, key: &str) -> Option<String> {
        std::env::var(key).ok()
    }
}

/// Outcome of one config load, including everything the settings window needs for provenance.
#[derive(Debug, Clone)]
pub struct LoadReport {
    pub settings: Settings,
    /// Config file that was consulted (None when the platform gave us no config dir).
    pub file: Option<PathBuf>,
    /// Schema found on disk before migration (CURRENT for a fresh/default config).
    pub from_schema: u32,
    /// True when a pre-schema file was upgraded (and rewritten) during this load.
    pub migrated: bool,
    /// True when the file existed but could not be parsed; defaults are in effect.
    pub corrupt: bool,
    /// Where the corrupt file was moved (quarantined) before booting defaults.
    pub quarantined_to: Option<PathBuf>,
    /// True when the file declared a schema newer than this build understands.
    pub future_schema: bool,
    /// A migrated file could not be rewritten (read-only location); defaults still apply.
    pub write_error: Option<String>,
    /// `JARVIS_HUB_URL` overrode the saved hub URL.
    pub env_hub_url: bool,
}

impl LoadReport {
    pub fn defaults() -> Self {
        Self {
            settings: Settings::default(),
            file: None,
            from_schema: CURRENT_SCHEMA_VERSION,
            migrated: false,
            corrupt: false,
            quarantined_to: None,
            future_schema: false,
            write_error: None,
            env_hub_url: false,
        }
    }

    /// Short machine-readable state for the settings window.
    pub fn state(&self) -> &'static str {
        if self.corrupt {
            "corrupt-defaults"
        } else if self.future_schema {
            "future"
        } else if self.migrated {
            "migrated"
        } else {
            "ok"
        }
    }
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Upgrade older config in place. Returns true when the schema version changed.
pub fn migrate_settings(s: &mut Settings) -> bool {
    if s.schema_version >= CURRENT_SCHEMA_VERSION {
        return false;
    }
    let before = s.schema_version;
    s.schema_version = CURRENT_SCHEMA_VERSION;
    if s.hotkey.trim().is_empty() {
        s.hotkey = default_hotkey();
    }
    s.schema_version != before
}

/// Load config from `path`, apply environment override and migrations, and record provenance.
///
/// Never panics and never fails: any problem degrades to defaults (with the corrupt file
/// quarantined), which is what "corrupt config boots to defaults" means for this app.
pub fn load_at(path: Option<&Path>, env: &dyn EnvProvider) -> LoadReport {
    let mut report = LoadReport::defaults();
    report.file = path.map(|p| p.to_path_buf());
    let mut settings = Settings::default();
    let mut clean = true;

    if let Some(path) = path {
        match std::fs::read_to_string(path) {
            Ok(txt) => match serde_json::from_str::<Settings>(&txt) {
                Ok(mut parsed) => {
                    report.from_schema = parsed.schema_version;
                    if parsed.schema_version > CURRENT_SCHEMA_VERSION {
                        // A newer build wrote this file: keep its values, never downgrade.
                        report.future_schema = true;
                    } else if migrate_settings(&mut parsed) {
                        report.migrated = true;
                    }
                    settings = parsed;
                }
                Err(_) => {
                    // Corrupt: quarantine it (never delete user data silently), then default.
                    clean = false;
                    report.corrupt = true;
                    let quarantine = path.with_file_name(format!(
                        "{}.corrupt-{}",
                        path.file_name().and_then(|n| n.to_str()).unwrap_or("settings.json"),
                        now_secs()
                    ));
                    match std::fs::rename(path, &quarantine) {
                        Ok(()) => report.quarantined_to = Some(quarantine),
                        Err(_) => {
                            // Could not move it: still boot on defaults.
                        }
                    }
                }
            },
            Err(_) => {
                // Missing/unreadable file is not corruption: first run boots on defaults.
            }
        }
    }

    // Environment override (handy for a second instance or a test run).
    if let Some(v) = env.get("JARVIS_HUB_URL").filter(|v| !v.trim().is_empty()) {
        settings.hub_url = v.trim().to_string();
        report.env_hub_url = true;
    }

    // A successful migration is persisted immediately so the next launch never repeats it.
    if report.migrated && clean {
        if let Some(path) = path {
            if let Err(e) = save_at(path, &settings) {
                report.write_error = Some(e);
            }
        }
    }

    report.settings = settings;
    report
}

/// Atomically replace `path` with `txt`: write a sibling temp file, fsync, rename over the target.
/// A crash mid-write leaves the previous file intact and at most a stray `.tmp` file.
pub fn write_text_atomic(path: &Path, txt: &str) -> Result<(), String> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| "path has no file name".to_string())?;
    let tmp = path.with_file_name(format!("{file_name}.tmp"));
    let write = || -> Result<(), String> {
        let mut f = std::fs::File::create(&tmp).map_err(|e| e.to_string())?;
        f.write_all(txt.as_bytes()).map_err(|e| e.to_string())?;
        f.sync_all().map_err(|e| e.to_string())
    };
    if let Err(e) = write() {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    if let Err(e) = std::fs::rename(&tmp, path) {
        let _ = std::fs::remove_file(&tmp);
        return Err(e.to_string());
    }
    Ok(())
}

/// Atomically persist `s` to `path`.
pub fn save_at(path: &Path, s: &Settings) -> Result<(), String> {
    let txt = serde_json::to_string_pretty(s).map_err(|e| e.to_string())?;
    write_text_atomic(path, &txt)
}

/// Portable, secret-free export document.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExportDoc {
    pub app: String,
    #[serde(rename = "schemaVersion")]
    pub schema_version: u32,
    pub exported_at: u64,
    pub settings: Settings,
}

/// Build the export JSON. Guarantees: no token value, no token field, no inlined secrets; only the
/// client preferences.
pub fn export_json(s: &Settings, exported_at: u64) -> Result<String, String> {
    let mut clean = s.clone();
    clean.schema_version = CURRENT_SCHEMA_VERSION;
    // Window bounds are machine-specific; leaving them out keeps an export portable.
    clean.window = None;
    let doc = ExportDoc {
        app: format!("jarvis-community-desktop/{}", env!("CARGO_PKG_VERSION")),
        schema_version: CURRENT_SCHEMA_VERSION,
        exported_at,
        settings: clean,
    };
    serde_json::to_string_pretty(&doc).map_err(|e| e.to_string())
}

/// Find a secret-looking key anywhere in a JSON document (defensive import check).
pub fn secret_key_in(value: &serde_json::Value) -> Option<String> {
    match value {
        serde_json::Value::Object(map) => {
            for (k, v) in map {
                let lower = k.to_ascii_lowercase();
                if SECRET_KEYS.contains(&lower.as_str()) {
                    return Some(k.clone());
                }
                if let Some(found) = secret_key_in(v) {
                    return Some(found);
                }
            }
            None
        }
        serde_json::Value::Array(items) => items.iter().find_map(secret_key_in),
        _ => None,
    }
}

/// Import a previously exported document. Rejects anything carrying a secret; drops
/// machine-specific window bounds.
pub fn import_json(text: &str) -> Result<Settings, String> {
    let value: serde_json::Value =
        serde_json::from_str(text).map_err(|e| format!("not valid JSON: {e}"))?;
    if let Some(key) = secret_key_in(&value) {
        return Err(format!(
            "refusing to import: the document contains a secret field ({key}); \
             the hub token belongs in Credential Manager, not in a config file"
        ));
    }
    let raw = value.get("settings").cloned().unwrap_or(value);
    let mut settings: Settings =
        serde_json::from_value(raw).map_err(|e| format!("not a JARVIS Community settings document: {e}"))?;
    if !(settings.hub_url.trim().starts_with("http://")
        || settings.hub_url.trim().starts_with("https://"))
    {
        return Err("imported hub URL must start with http:// or https://".to_string());
    }
    settings.hub_url = settings.hub_url.trim().trim_end_matches('/').to_string();
    settings.window = None;
    settings.schema_version = CURRENT_SCHEMA_VERSION;
    if settings.hotkey.trim().is_empty() {
        settings.hotkey = default_hotkey();
    }
    Ok(settings)
}

/// Export file location used by the settings window: `<local app data>/<identifier>/settings-export.json`.
pub fn default_export_path() -> Option<PathBuf> {
    crate::local_app_dir().map(|d| d.join("settings-export.json"))
}

/// Scratch directories for tests that touch the filesystem (under the OS temp area).
#[cfg(test)]
pub mod test_support {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    static NEXT: AtomicU64 = AtomicU64::new(1);

    /// Unique per-call scratch dir. Tests remove it when done.
    pub fn scratch(tag: &str) -> PathBuf {
        let n = NEXT.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!("jarvis-community-{tag}-{}-{n}", std::process::id()));
        std::fs::create_dir_all(&dir).expect("scratch dir");
        dir
    }
}

#[cfg(test)]
mod tests {
    use super::test_support::scratch;
    use super::*;
    use std::collections::HashMap;

    fn env_map(pairs: &[(&str, &str)]) -> HashMap<String, String> {
        pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect()
    }

    struct MapEnv(HashMap<String, String>);

    impl EnvProvider for MapEnv {
        fn get(&self, key: &str) -> Option<String> {
            self.0.get(key).cloned()
        }
    }

    fn base_settings() -> Settings {
        Settings {
            hub_url: "http://127.0.0.1:8099".to_string(),
            ..Default::default()
        }
    }

    #[test]
    fn defaults_are_local_private_and_have_no_token() {
        let s = Settings::default();
        assert_eq!(s.schema_version, CURRENT_SCHEMA_VERSION);
        assert_eq!(s.hub_url, "http://127.0.0.1:8099");
        assert!(!s.start_with_windows, "auto-start must be opt-in");
        let json = serde_json::to_string(&s).unwrap();
        let value: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(value["schemaVersion"], 2);
        assert!(value.get("token").is_none());
        assert!(value.get("hub_token").is_none());
        assert!(!json.to_ascii_lowercase().contains("hub.token"));
        assert!(!json.contains("secrets"));
    }

    #[test]
    fn legacy_file_without_schema_is_migrated_and_rewritten() {
        let dir = scratch("migrate");
        let path = dir.join("settings.json");
        std::fs::write(
            &path,
            r#"{"hub_url":"http://10.0.0.5:8099","auto_sign_in":true}"#,
        )
        .unwrap();
        let report = load_at(Some(&path), &MapEnv(HashMap::new()));
        assert!(report.migrated, "legacy file must be migrated");
        assert!(!report.corrupt);
        assert_eq!(report.from_schema, LEGACY_SCHEMA_VERSION);
        assert_eq!(report.settings.schema_version, CURRENT_SCHEMA_VERSION);
        assert_eq!(report.settings.hub_url, "http://10.0.0.5:8099");
        let on_disk: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
        assert_eq!(on_disk["schemaVersion"], 2);
        assert!(!dir.join("settings.json.tmp").exists());
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn corrupt_config_boots_to_defaults_and_is_quarantined() {
        let dir = scratch("corrupt");
        let path = dir.join("settings.json");
        std::fs::write(&path, "{ this is not json !!").unwrap();
        let report = load_at(Some(&path), &MapEnv(HashMap::new()));
        assert!(report.corrupt, "corrupt file must be detected");
        assert_eq!(report.state(), "corrupt-defaults");
        assert_eq!(report.settings.hub_url, Settings::default().hub_url);
        assert!(!path.exists(), "corrupt file is moved aside");
        let quarantined = report.quarantined_to.expect("quarantine path");
        assert!(quarantined.exists());
        assert!(quarantined
            .file_name()
            .unwrap()
            .to_string_lossy()
            .starts_with("settings.json.corrupt-"));
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn missing_file_is_first_run_not_corruption() {
        let dir = scratch("firstrun");
        let path = dir.join("settings.json");
        let report = load_at(Some(&path), &MapEnv(HashMap::new()));
        assert!(!report.corrupt);
        assert!(!report.migrated);
        assert_eq!(report.state(), "ok");
        assert_eq!(report.settings.schema_version, CURRENT_SCHEMA_VERSION);
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn future_schema_is_kept_not_downgraded() {
        let dir = scratch("future");
        let path = dir.join("settings.json");
        std::fs::write(
            &path,
            r#"{"schemaVersion":99,"hub_url":"http://10.0.0.9:8099"}"#,
        )
        .unwrap();
        let report = load_at(Some(&path), &MapEnv(HashMap::new()));
        assert!(report.future_schema);
        assert_eq!(report.state(), "future");
        assert_eq!(report.settings.schema_version, 99);
        assert_eq!(report.settings.hub_url, "http://10.0.0.9:8099");
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn save_is_atomic_and_roundtrips() {
        let dir = scratch("atomic");
        let path = dir.join("settings.json");
        let mut s = base_settings();
        s.window = Some(WindowPlacement {
            x: 10,
            y: 20,
            width: 1440,
            height: 900,
            maximized: false,
        });
        save_at(&path, &s).unwrap();
        assert!(path.exists());
        assert!(!dir.join("settings.json.tmp").exists(), "temp file must be renamed");
        let loaded: Settings = serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
        assert_eq!(loaded.hub_url, s.hub_url);
        assert_eq!(loaded.window.unwrap().width, 1440);
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn export_never_contains_secrets() {
        let s = base_settings();
        let text = export_json(&s, 1_800_000_000).unwrap();
        let value: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert!(secret_key_in(&value).is_none(), "export must not carry secret keys");
        assert!(!text.contains("hub.token"));
        assert!(!text.to_ascii_lowercase().contains("\"token\""));
        assert!(!text.to_ascii_lowercase().contains("secrets"));
        assert_eq!(value["schemaVersion"], CURRENT_SCHEMA_VERSION);
        assert_eq!(value["settings"]["schemaVersion"], CURRENT_SCHEMA_VERSION);
    }

    #[test]
    fn import_rejects_documents_with_secret_fields() {
        let bad = r#"{"settings":{"hub_url":"http://127.0.0.1:8099","token":"aabbccdd"}}"#;
        let err = import_json(bad).unwrap_err();
        assert!(err.contains("secret field"), "got: {err}");
        let bad2 = r#"{"hub_url":"http://127.0.0.1:8099","auto_sign_in":true,"hub.token":"zz"}"#;
        assert!(import_json(bad2).is_err());
    }

    #[test]
    fn import_accepts_a_clean_export_and_forces_current_schema() {
        let mut s = base_settings();
        s.auto_sign_in = false;
        s.window = Some(WindowPlacement::default());
        let text = export_json(&s, 1_800_000_000).unwrap();
        let imported = import_json(&text).unwrap();
        assert_eq!(imported.schema_version, CURRENT_SCHEMA_VERSION);
        assert_eq!(imported.hub_url, s.hub_url);
        assert!(!imported.auto_sign_in);
        assert!(imported.window.is_none(), "bounds do not travel between machines");
    }

    #[test]
    fn import_rejects_bad_hub_urls_and_noise() {
        assert!(import_json("not json").is_err());
        assert!(import_json(r#"{"hub_url":"file:///etc/passwd"}"#).is_err());
    }

    #[test]
    fn env_overrides_are_reported_for_provenance_and_legacy_env_is_ignored() {
        let legacy_path = "C:\\old\\ignored-legacy-path.txt";
        let env = MapEnv(env_map(&[
            ("JARVIS_HUB_URL", "http://10.9.9.9:8099"),
            ("JARVIS_SECRETS", legacy_path),
        ]));
        let report = load_at(None, &env);
        assert!(report.env_hub_url);
        assert_eq!(report.settings.hub_url, "http://10.9.9.9:8099");
        let json = serde_json::to_string(&report.settings).unwrap();
        assert!(!json.contains(legacy_path));
        assert!(!json.contains("secrets"));
    }

    #[test]
    fn reset_is_defaults_with_no_secret() {
        let s = Settings::default();
        assert_eq!(s.schema_version, CURRENT_SCHEMA_VERSION);
        let text = export_json(&s, 0).unwrap();
        let value: serde_json::Value = serde_json::from_str(&text).unwrap();
        assert!(secret_key_in(&value).is_none());
    }

    #[test]
    fn a_token_field_in_an_old_file_is_dropped_and_never_rewritten() {
        let dir = scratch("token-in-config");
        let path = dir.join("settings.json");
        std::fs::write(
            &path,
            r#"{"hub_url":"http://10.0.0.5:8099","auto_sign_in":true,
                "hub.token":"super-secret-value","token":"super-secret-value"}"#,
        )
        .unwrap();
        let report = load_at(Some(&path), &MapEnv(HashMap::new()));
        assert!(!report.corrupt);
        save_at(&path, &report.settings).unwrap();
        let written = std::fs::read_to_string(&path).unwrap();
        assert!(!written.contains("super-secret-value"));
        assert!(secret_key_in(&serde_json::from_str(&written).unwrap()).is_none());
        std::fs::remove_dir_all(dir).ok();
    }
}
