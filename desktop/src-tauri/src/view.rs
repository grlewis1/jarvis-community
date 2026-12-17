//! Settings window view model: five tabs, every row an effective value plus its provenance.
//!
//! Connection and This App own editable fields (the `form` object); The House, Skills and
//! Notifications are deliberate **read-only summaries** — the hub does not expose those knobs to
//! the shell, so show effective values + provenance rather than fake toggles.

use crate::settings::{LoadReport, Settings, CURRENT_SCHEMA_VERSION};
use crate::token::{ResolvedToken, TokenSource, CM_TARGET};
use crate::AUTOSTART_VALUE;
use serde::Serialize;

#[derive(Debug, Clone, Serialize)]
pub struct Row {
    pub label: String,
    pub value: String,
    pub source: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hint: Option<String>,
}

impl Row {
    pub fn new(label: impl Into<String>, value: impl Into<String>, source: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            value: value.into(),
            source: source.into(),
            hint: None,
        }
    }

    pub fn with_hint(mut self, hint: impl Into<String>) -> Self {
        self.hint = Some(hint.into());
        self
    }
}

/// Non-secret facts gathered from the running shell and the OS.
#[derive(Debug, Clone, Default)]
pub struct AppFacts {
    pub config_file: String,
    pub app_version: String,
    pub tauri_version: String,
    pub autostart: bool,
    pub log_file: String,
    pub signin_file: String,
    pub signin_present: bool,
    pub export_file: String,
    /// e.g. "Windows Credential Manager (DPAPI)" — the concrete backend behind the token store.
    pub store_backend: String,
}

fn on_off(value: bool) -> &'static str {
    if value {
        "on"
    } else {
        "off"
    }
}

fn hub_url_source(report: &LoadReport) -> &'static str {
    if report.env_hub_url {
        "JARVIS_HUB_URL environment variable (overrides settings.json)"
    } else {
        "settings.json · this PC"
    }
}

fn config_state_text(report: &LoadReport) -> String {
    match report.state() {
        "corrupt-defaults" => match &report.quarantined_to {
            Some(p) => format!(
                "corrupt file quarantined to {} — running on defaults",
                p.display()
            ),
            None => "corrupt file could not be quarantined — running on defaults".to_string(),
        },
        "future" => format!(
            "newer schema v{} written by a newer build — left untouched",
            report.from_schema
        ),
        "migrated" => format!(
            "migrated v{} → v{CURRENT_SCHEMA_VERSION} and rewritten atomically",
            report.from_schema
        ),
        _ => format!("ok (v{CURRENT_SCHEMA_VERSION})"),
    }
}

fn config_file_source(report: &LoadReport) -> String {
    match &report.file {
        Some(p) => p
            .parent()
            .map(|d| format!("{} · JSON, secrets never written", d.display()))
            .unwrap_or_else(|| "settings.json · JSON, secrets never written".to_string()),
        None => "no config directory available — defaults in memory".to_string(),
    }
}

fn token_value(token: &ResolvedToken) -> String {
    if token.present() {
        format!("present · {} chars (value never shown)", token.length())
    } else {
        "missing".to_string()
    }
}

fn token_store_value(token: &ResolvedToken) -> String {
    match token.source {
        TokenSource::Missing => "no stored token".to_string(),
        TokenSource::EnvOverride => "environment only (this run; nothing stored)".to_string(),
        _ => format!("{} · target {CM_TARGET}", token.source.label()),
    }
}

fn token_store_backend(facts: &AppFacts) -> String {
    if facts.store_backend.is_empty() {
        "Windows Credential Manager · DPAPI".to_string()
    } else {
        facts.store_backend.clone()
    }
}

/// Build the JSON the settings page renders. Contains no secret: the token is reduced to
/// presence + length + source, and store errors never echo the value.
pub fn config_view(
    settings: &Settings,
    report: &LoadReport,
    token: &ResolvedToken,
    facts: &AppFacts,
) -> serde_json::Value {
    let hub_source = hub_url_source(report);

    let connection = vec![
        Row::new("Hub URL", settings.hub_url.clone(), hub_source),
        Row::new("Hub token", token_value(token), token.source.label())
            .with_hint(format!("Stored in Windows Credential Manager as {CM_TARGET} and never written to settings.json, logs or exports.")),
        Row::new("Token store", token_store_value(token), token_store_backend(facts))
            .with_hint(token.store_error.clone().unwrap_or_else(|| "The app can replace and delete the token, but never displays it.".to_string())),
        Row::new(
            "Auto sign-in at launch",
            on_off(settings.auto_sign_in),
            "settings.json",
        ),
        Row::new(
            "Saved session marker",
            if facts.signin_file.is_empty() {
                "—".to_string()
            } else if facts.signin_present {
                format!("present · {}", facts.signin_file)
            } else {
                format!("absent · {}", facts.signin_file)
            },
            "SHA-256 of the token + hub URL only — no token on disk",
        ),
    ];

    let house = vec![
        Row::new(
            "Persona, models, budgets, memory",
            "owned by the hub",
            "hub — not configurable from this shell",
        ),
        Row::new("Hub URL (effective)", settings.hub_url.clone(), hub_source),
        Row::new(
            "Connection honesty",
            "10 s /api/health probe · two failures → offline page with down-since time",
            "this shell",
        ),
        Row::new(
            "Session",
            "HttpOnly hub cookie in this app's private WebView2 profile",
            "this shell · token exchanged once, marker keyed by token hash",
        ),
    ];

    let skills = vec![
        Row::new(
            "Skill execution",
            "the hub runs skills; the shell only renders the HUD",
            "hub (read-only here)",
        ),
        Row::new(
            "Per-skill toggles",
            "not exposed by the hub yet — shown as a read-only summary instead of a fake switch",
            "hub /api/capabilities (no knob)",
        )
        .with_hint("When the hub adds skill preferences, this tab becomes editable and every row will keep its provenance."),
    ];

    let notifications = vec![
        Row::new(
            "Native toasts",
            "on (tauri-plugin-notification)",
            "this shell",
        ),
        Row::new(
            "Approval awareness",
            "30 s /api/approvals poll · one toast when the pending count rises",
            "this shell",
        ),
        Row::new(
            "Offline / recovery toasts",
            "one toast when the hub becomes unreachable and one when it returns",
            "this shell",
        ),
        Row::new(
            "Quiet hours / minimum tier",
            "not exposed by the hub yet — read-only",
            "hub (no knob)",
        ),
    ];

    let app = vec![
        Row::new(
            "App version",
            if facts.app_version.is_empty() { "?".to_string() } else { facts.app_version.clone() },
            "built-in (CARGO_PKG_VERSION)",
        ),
        Row::new(
            "Tauri runtime",
            if facts.tauri_version.is_empty() { "?".to_string() } else { facts.tauri_version.clone() },
            "built-in",
        ),
        Row::new("Config file", if facts.config_file.is_empty() { "—".to_string() } else { facts.config_file.clone() }, config_file_source(report)),
        Row::new("Config schema", config_state_text(report), "loader · schemaVersion + migrations"),
        Row::new(
            "Start with Windows",
            on_off(facts.autostart),
            format!("HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run · value '{AUTOSTART_VALUE}'"),
        ),
        Row::new(
            "Close button",
            if settings.close_to_tray { "hides to tray" } else { "quits the app" },
            "settings.json",
        ),
        Row::new(
            "Global hotkey",
            settings.hotkey.clone(),
            "settings.json · applies on next launch",
        ),
        Row::new(
            "Desktop updates",
            "manual — this shell does not contact an update server",
            "build config",
        ),
        Row::new(
            "Shell log",
            if facts.log_file.is_empty() { "—".to_string() } else { facts.log_file.clone() },
            "append-only, 512 KB rollover · never receives the token",
        ),
    ];

    serde_json::json!({
        "schemaVersion": CURRENT_SCHEMA_VERSION,
        "appVersion": facts.app_version.clone(),
        "tauriVersion": facts.tauri_version.clone(),
        "configFile": facts.config_file.clone(),
        "configState": report.state(),
        "configStateText": config_state_text(report),
        "form": {
            "hubUrl": settings.hub_url.clone(),
            "autoSignIn": settings.auto_sign_in,
            "closeToTray": settings.close_to_tray,
            "startWithWindows": settings.start_with_windows,
            "hotkey": settings.hotkey.clone(),
        },
        "token": {
            "present": token.present(),
            "length": token.length(),
            "source": token.source.label(),
            "sourceCode": token.source.code(),
            "secure": token.source.secure(),
            "backend": token_store_backend(facts),
            "target": CM_TARGET,
            "error": token.store_error.clone(),
        },
        "sections": {
            "connection": connection,
            "house": house,
            "skills": skills,
            "notifications": notifications,
            "app": app,
        },
        "paths": {
            "log": facts.log_file.clone(),
            "signin": facts.signin_file.clone(),
            "export": facts.export_file.clone(),
        },
        // Flat fields kept for older callers of get_config.
        "hubUrl": settings.hub_url.clone(),
        "autoSignIn": settings.auto_sign_in,
        "closeToTray": settings.close_to_tray,
        "startWithWindows": facts.autostart,
        "hotkey": settings.hotkey.clone(),
        "tokenPresent": token.present(),
        "tokenLength": token.length(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::settings::LoadReport;
    use crate::token::ResolvedToken;

    const TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    fn token_resolved() -> ResolvedToken {
        ResolvedToken {
            token: Some(TOKEN.to_string()),
            source: TokenSource::CredentialManager,
            store_error: None,
        }
    }

    fn facts() -> AppFacts {
        AppFacts {
            config_file: "C:\\Users\\x\\AppData\\Roaming\\dev.jarvis.community.hud\\settings.json".to_string(),
            app_version: "0.2.0".to_string(),
            tauri_version: "2".to_string(),
            autostart: false,
            log_file: "C:\\Users\\x\\AppData\\Local\\dev.jarvis.community.hud\\shell.log".to_string(),
            signin_file: "C:\\Users\\x\\AppData\\Local\\dev.jarvis.community.hud\\signin.json".to_string(),
            signin_present: false,
            export_file: "C:\\Users\\x\\AppData\\Local\\dev.jarvis.community.hud\\settings-export.json".to_string(),
            store_backend: "Windows Credential Manager (DPAPI)".to_string(),
        }
    }

    #[test]
    fn all_five_tabs_have_rows() {
        let view = config_view(&Settings::default(), &LoadReport::defaults(), &token_resolved(), &facts());
        for tab in ["connection", "house", "skills", "notifications", "app"] {
            let rows = view["sections"][tab].as_array().unwrap();
            assert!(!rows.is_empty(), "tab {tab} must not be empty");
            for row in rows {
                assert!(!row["label"].as_str().unwrap().is_empty());
                assert!(!row["source"].as_str().unwrap().is_empty(), "every row needs provenance");
                assert!(!row["value"].as_str().unwrap().is_empty(), "every row needs an effective value");
            }
        }
    }

    #[test]
    fn view_never_contains_the_token() {
        let view = config_view(&Settings::default(), &LoadReport::defaults(), &token_resolved(), &facts());
        let text = serde_json::to_string(&view).unwrap();
        assert!(!text.contains(TOKEN), "token leaked into the settings view");
        assert_eq!(view["token"]["present"], true);
        assert_eq!(view["token"]["length"], 64);
        assert_eq!(view["token"]["sourceCode"], "credential-manager");
        assert_eq!(view["token"]["target"], "JarvisCommunity/hub-token");
    }

    #[test]
    fn env_override_is_visible_in_provenance() {
        let mut report = LoadReport::defaults();
        report.env_hub_url = true;
        let mut s = Settings::default();
        s.hub_url = "http://10.0.0.7:8099".to_string();
        let view = config_view(&s, &report, &token_resolved(), &facts());
        let rows = view["sections"]["connection"].as_array().unwrap();
        let hub_row = rows.iter().find(|r| r["label"] == "Hub URL").unwrap();
        assert!(hub_row["source"].as_str().unwrap().contains("JARVIS_HUB_URL"));
        assert_eq!(hub_row["value"], "http://10.0.0.7:8099");
    }

    #[test]
    fn corrupt_and_migrated_states_are_explained() {
        let mut corrupt = LoadReport::defaults();
        corrupt.corrupt = true;
        corrupt.quarantined_to = Some(std::path::PathBuf::from("C:\\x\\settings.json.corrupt-1"));
        let view = config_view(&Settings::default(), &corrupt, &token_resolved(), &facts());
        assert_eq!(view["configState"], "corrupt-defaults");
        assert!(view["configStateText"].as_str().unwrap().contains("quarantined"));

        let mut migrated = LoadReport::defaults();
        migrated.migrated = true;
        migrated.from_schema = 1;
        let view = config_view(&Settings::default(), &migrated, &token_resolved(), &facts());
        assert_eq!(view["configState"], "migrated");
        assert!(view["configStateText"].as_str().unwrap().contains("v2"));
    }

    #[test]
    fn missing_token_is_shown_honestly() {
        let missing = ResolvedToken {
            token: None,
            source: TokenSource::Missing,
            store_error: None,
        };
        let view = config_view(&Settings::default(), &LoadReport::defaults(), &missing, &facts());
        assert_eq!(view["token"]["present"], false);
        assert_eq!(view["token"]["length"], 0);
        assert_eq!(view["token"]["sourceCode"], "missing");
    }

    #[test]
    fn readonly_tabs_never_look_like_toggles() {
        // House/Skills/Notifications are summaries; only these tabs expose an editable form.
        let view = config_view(&Settings::default(), &LoadReport::defaults(), &token_resolved(), &facts());
        let allowed = ["hubUrl", "autoSignIn", "closeToTray", "startWithWindows", "hotkey"];
        let form = view["form"].as_object().unwrap();
        assert_eq!(form.len(), allowed.len());
        for key in form.keys() {
            assert!(allowed.contains(&key.as_str()), "unexpected editable field {key}");
        }
        for row in view["sections"]["skills"].as_array().unwrap() {
            assert!(!row["label"].as_str().unwrap().to_ascii_lowercase().contains("enable"));
        }
    }
}
