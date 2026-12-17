#![cfg_attr(all(not(debug_assertions), not(feature = "console")), windows_subsystem = "windows")]

mod settings;
mod token;
mod view;

use serde::{Deserialize, Serialize};
use settings::{LoadReport, Settings, WindowPlacement};
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use tauri::{
    menu::{Menu, MenuItem, PredefinedMenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, WebviewUrl, WebviewWindowBuilder,
};
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};
use tauri_plugin_log::{Target, TargetKind};
use token::{ResolvedToken, TokenStore};

/// Must match `identifier` in `tauri.conf.json`. Per-user paths are derived from it.
pub const APP_IDENTIFIER: &str = "dev.jarvis.community.hud";
/// User-visible product name for this community edition.
pub const APP_NAME: &str = "JARVIS Community";
/// HKCU Run value used for opt-in auto-start. Matches the NSIS product name for clean uninstall.
pub const AUTOSTART_VALUE: &str = APP_NAME;

/// Sent on every shell-originated request so the hub can record which client is asking.
const CLIENT_ID: &str = concat!("windows/", env!("CARGO_PKG_VERSION"));

/// One-time log guard: the token value is never logged, only its storage story.
static TOKEN_STORE_ERROR_LOGGED: AtomicBool = AtomicBool::new(false);

fn autostart_registry_key() -> &'static str {
    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
}

/// Run a console helper without flashing a window (reg.exe, cmd.exe).
fn run_hidden(program: &str, args: &[&str]) -> std::io::Result<std::process::Output> {
    use std::os::windows::process::CommandExt;
    let mut cmd = std::process::Command::new(program);
    cmd.args(args);
    cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    cmd.output()
}

fn autostart_enabled() -> bool {
    matches!(
        run_hidden("reg", &["query", autostart_registry_key(), "/v", AUTOSTART_VALUE]),
        Ok(o) if o.status.success()
    )
}

fn set_autostart(enabled: bool) -> Result<(), String> {
    if enabled {
        let exe = std::env::current_exe().map_err(|e| e.to_string())?;
        let value = format!("\"{}\"", exe.display());
        let out = run_hidden(
            "reg",
            &["add", autostart_registry_key(), "/v", AUTOSTART_VALUE, "/t", "REG_SZ", "/d", &value, "/f"],
        )
        .map_err(|e| e.to_string())?;
        if !out.status.success() {
            return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
        }
    } else {
        let _ = run_hidden("reg", &["delete", autostart_registry_key(), "/v", AUTOSTART_VALUE, "/f"]);
    }
    Ok(())
}

fn config_path(app: &AppHandle) -> Option<PathBuf> {
    app.path()
        .app_config_dir()
        .ok()
        .map(|d| d.join("settings.json"))
}

/* ---------------------------------------------------------------------------------------------
 * Sign-in persistence (A1). The hub trades ?token= for a long-lived HttpOnly cookie that WebView2
 * keeps in this app's private profile. A marker holding only the token's SHA-256 + hub URL records
 * that the exchange happened, so steady-state launches open the plain URL and never put the token
 * in a URL again. A changed token or hub URL invalidates the marker automatically.
 * ------------------------------------------------------------------------------------------- */

#[derive(Debug, Clone, Serialize, Deserialize)]
struct SignIn {
    token_hash: String,
    hub_url: String,
    at: u64,
}

/// Per-user local data directory, derived from the application identifier.
pub(crate) fn local_app_dir() -> Option<PathBuf> {
    std::env::var("LOCALAPPDATA")
        .ok()
        .filter(|base| !base.trim().is_empty())
        .map(|base| PathBuf::from(base).join(APP_IDENTIFIER))
}

fn app_data_dir() -> Option<PathBuf> {
    local_app_dir()
}

fn token_hash(token: &str) -> String {
    let digest = Sha256::digest(token.as_bytes());
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

fn signin_path() -> Option<PathBuf> {
    app_data_dir().map(|d| d.join("signin.json"))
}

fn read_signin() -> Option<SignIn> {
    let path = signin_path()?;
    let txt = std::fs::read_to_string(path).ok()?;
    serde_json::from_str(&txt).ok()
}

fn write_signin(hub_url: &str, token: &str) -> bool {
    let Some(dir) = app_data_dir() else { return false };
    if std::fs::create_dir_all(&dir).is_err() {
        return false;
    }
    let at = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let doc = SignIn {
        token_hash: token_hash(token),
        hub_url: hub_url.to_string(),
        at,
    };
    match serde_json::to_string_pretty(&doc) {
        Ok(txt) => std::fs::write(dir.join("signin.json"), txt).is_ok(),
        Err(_) => false,
    }
}

fn clear_signin() {
    if let Some(path) = signin_path() {
        let _ = std::fs::remove_file(path);
    }
}

fn signin_matches(hub_url: &str, token: &str) -> bool {
    read_signin()
        .map(|s| s.hub_url == hub_url && s.token_hash == token_hash(token))
        .unwrap_or(false)
}

/// (url, used_token): steady state loads the plain hub URL and relies on the persisted cookie;
/// the ?token= URL is used only when the marker is missing or the token/hub changed.
fn start_url(s: &Settings) -> (url::Url, bool) {
    let base = match url::Url::parse(s.hub_url.trim_end_matches('/')) {
        Ok(u) => u,
        Err(_) => return (url::Url::parse(settings::DEFAULT_HUB_URL).expect("static url"), false),
    };
    if !s.auto_sign_in {
        return (base, false);
    }
    let Some(token) = hub_token() else { return (base, false) };
    if signin_matches(&s.hub_url, &token) {
        return (base, false);
    }
    match sign_in_url(&s.hub_url, &token) {
        Ok(u) => {
            let _ = write_signin(&s.hub_url, &token);
            (u, true)
        }
        Err(_) => (base, false),
    }
}

/* ---------------------------------------------------------------------------------------------
 * A2: the main window may only navigate to the hub itself. Everything else is handed to the
 * default browser, so a hostile link inside a web page or tool result cannot turn the app into an
 * arbitrary browser with WebView2's privileges.
 * ------------------------------------------------------------------------------------------- */

#[derive(Clone)]
struct Origin {
    scheme: String,
    host: String,
    port: u16,
}

fn allowed_origins(s: &Settings) -> Vec<Origin> {
    let mut out = Vec::new();
    if let Ok(u) = url::Url::parse(s.hub_url.trim_end_matches('/')) {
        if let (Some(host), Some(port)) = (u.host_str(), u.port_or_known_default()) {
            out.push(Origin {
                scheme: u.scheme().to_string(),
                host: host.to_ascii_lowercase(),
                port,
            });
        }
    }
    out
}

fn nav_allowed(u: &url::Url, allowed: &[Origin]) -> bool {
    if u.scheme() == "tauri" || u.scheme() == "ipc" || u.as_str() == "about:blank" {
        return true;
    }
    // The local offline/error page served from the app's own frontend assets.
    if u.scheme() == "http" && u.host_str() == Some("tauri.localhost") {
        return true;
    }
    if u.scheme() != "http" && u.scheme() != "https" {
        return false;
    }
    let (Some(host), Some(port)) = (u.host_str(), u.port_or_known_default()) else {
        return false;
    };
    let host = host.to_ascii_lowercase();
    allowed
        .iter()
        .any(|o| o.scheme == u.scheme() && o.host == host && o.port == port)
}

fn open_blocked_external(u: &url::Url) {
    if u.scheme() == "http" || u.scheme() == "https" {
        open_external(u.as_str());
    }
}

#[cfg(windows)]
fn open_external(url: &str) {
    use std::ptr::null_mut;
    let op: Vec<u16> = "open\0".encode_utf16().collect();
    let file: Vec<u16> = url.encode_utf16().chain(std::iter::once(0)).collect();
    unsafe {
        windows_sys::Win32::UI::Shell::ShellExecuteW(
            null_mut(),
            op.as_ptr(),
            file.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            1, // SW_SHOWNORMAL
        );
    }
}

#[cfg(not(windows))]
fn open_external(_url: &str) {}

/// Small append-only startup log in the app's per-user local data directory. Never receives the
/// token or a URL carrying it; a failed launch is otherwise silent because the release build has
/// no console.
fn shell_log(msg: &str) {
    let base = std::env::var("LOCALAPPDATA").unwrap_or_default();
    eprintln!("shell_log: base={base:?}");
    if base.is_empty() {
        eprintln!("shell_log: LOCALAPPDATA missing; skipping");
        return;
    }
    let dir = std::path::Path::new(&base).join(APP_IDENTIFIER);
    match std::fs::create_dir_all(&dir) {
        Ok(()) => {}
        Err(e) => eprintln!("shell_log: mkdir failed {dir:?}: {e}"),
    }
    // Keep the file small: one rollover to .old at 512 KB.
    let log_path = dir.join("shell.log");
    if let Ok(meta) = std::fs::metadata(&log_path) {
        if meta.len() > 512 * 1024 {
            let old = dir.join("shell.log.old");
            let _ = std::fs::remove_file(&old);
            let _ = std::fs::rename(&log_path, &old);
        }
    }
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    match std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&log_path)
    {
        Ok(mut f) => match writeln!(f, "{secs} {msg}") {
            Ok(()) => {}
            Err(e) => eprintln!("shell_log: write failed: {e}"),
        },
        Err(e) => eprintln!("shell_log: open failed: {e}"),
    }
}

/// Full config load with provenance (schema migration, corrupt-file quarantine, env overrides).
fn load_settings_report(app: &AppHandle) -> LoadReport {
    let path = config_path(app);
    settings::load_at(path.as_deref(), &settings::ProcessEnv)
}

fn load_settings(app: &AppHandle) -> Settings {
    load_settings_report(app).settings
}

fn settings_path_default() -> Option<PathBuf> {
    std::env::var("APPDATA")
        .ok()
        .map(|base| PathBuf::from(base).join(APP_IDENTIFIER).join("settings.json"))
}

/// Atomic save (temp file + rename) with the schema version pinned to what this build writes.
fn save_settings(app: &AppHandle, s: &Settings) -> Result<(), String> {
    let p = config_path(app).ok_or_else(|| "no config directory".to_string())?;
    let mut s = s.clone();
    s.schema_version = settings::CURRENT_SCHEMA_VERSION;
    settings::save_at(&p, &s)
}

/* ---------------------------------------------------------------------------------------------
 * The hub token lives in Windows Credential Manager, never in settings.json, a log line or an
 * export. Resolution is: JARVIS_HUB_TOKEN (this run) -> Credential Manager (source of truth).
 * There is no legacy secrets-file import in the community edition. Only presence/length/source is
 * ever logged or displayed; the value itself never leaves this process.
 * ------------------------------------------------------------------------------------------- */

fn resolve_token() -> ResolvedToken {
    let env_token = std::env::var(token::ENV_TOKEN).ok();
    token::resolve(&token::CredentialManagerStore, env_token.as_deref())
}

/// Resolve the token and latch the storage error (never the value).
fn token_status() -> ResolvedToken {
    let resolved = resolve_token();
    if let Some(err) = resolved.store_error.as_ref() {
        if !TOKEN_STORE_ERROR_LOGGED.swap(true, Ordering::SeqCst) {
            shell_log(&format!("token: Credential Manager unavailable: {err}"));
        }
    }
    resolved
}

fn hub_token() -> Option<String> {
    token_status().token
}

fn sign_in_url(base: &str, token: &str) -> Result<url::Url, String> {
    let mut u = url::Url::parse(base.trim_end_matches('/')).map_err(|e| e.to_string())?;
    u.query_pairs_mut().append_pair("token", token);
    Ok(u)
}

fn navigate_main(app: &AppHandle, url: url::Url) {
    match app.get_webview_window("main") {
        Some(w) => {
            if let Err(e) = w.navigate(url) {
                shell_log(&format!("navigate failed: {e}"));
            }
        }
        None => shell_log("navigate requested before the main window existed"),
    }
}

fn show_main(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
        // Resume the HUD only when the window is actually shown again.
        let _ = w.eval("window.__jarvisPause=false;window.__jarvisBlurred=false;document.body.classList.remove('jarvis-paused');");
    }
}

fn do_sign_in(app: &AppHandle) -> Result<(), String> {
    let s = load_settings(app);
    let resolved = token_status();
    let token = resolved.token.clone().ok_or_else(|| {
        "no hub token found. Paste it in Settings → Connection, or set JARVIS_HUB_TOKEN for this \
         run."
            .to_string()
    })?;
    shell_log(&format!(
        "sign-in: token available via {} ({} chars), exchanging at {}",
        resolved.source.code(),
        token.chars().count(),
        s.hub_url
    ));
    let u = sign_in_url(&s.hub_url, &token)?;
    let marked = write_signin(&s.hub_url, &token);
    shell_log(&format!("sign-in: token exchange requested (marker={marked})"));
    navigate_main(app, u);
    Ok(())
}

fn do_sign_out(app: &AppHandle) {
    clear_signin();
    let s = load_settings(app);
    if let Some(w) = app.get_webview_window("main") {
        if let Err(e) = w.clear_all_browsing_data() {
            shell_log(&format!("sign-out: clearing browsing data failed: {e}"));
        }
        if let Ok(u) = url::Url::parse(s.hub_url.trim_end_matches('/')) {
            navigate_main(app, u);
        }
    }
    shell_log("sign-out: marker and WebView2 session cleared (stored token kept)");
}

fn open_settings(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("settings") {
        let _ = w.show();
        let _ = w.set_focus();
        return;
    }
    let _ = WebviewWindowBuilder::new(app, "settings", WebviewUrl::App("index.html".into()))
        .title(format!("{APP_NAME} — Settings"))
        .inner_size(920.0, 780.0)
        .min_inner_size(660.0, 560.0)
        .resizable(true)
        .build();
}

/* Window bounds persistence: the HUD's panel layout is clamped to the viewport, so restoring the
 * same window size/monitor is what keeps a saved layout from being nudged on every launch. */

fn capture_window_state(app: &AppHandle) -> Option<WindowPlacement> {
    let w = app.get_webview_window("main")?;
    if w.is_maximized().unwrap_or(false) {
        return Some(WindowPlacement {
            maximized: true,
            ..Default::default()
        });
    }
    let pos = w.outer_position().ok()?;
    let size = w.inner_size().ok()?;
    Some(WindowPlacement {
        x: pos.x,
        y: pos.y,
        width: size.width,
        height: size.height,
        maximized: false,
    })
}

fn save_window_state(app: &AppHandle) {
    if let Some(placement) = capture_window_state(app) {
        let mut s = load_settings(app);
        s.window = Some(placement);
        let _ = save_settings(app, &s);
    }
}

fn position_visible(app: &AppHandle, p: &WindowPlacement) -> bool {
    if let Ok(monitors) = app.available_monitors() {
        for m in monitors {
            let mp = m.position();
            let ms = m.size();
            let left = mp.x as i64;
            let top = mp.y as i64;
            let right = left + ms.width as i64;
            let bottom = top + ms.height as i64;
            if (p.x as i64) < right - 80
                && (p.x as i64 + p.width as i64) > left + 80
                && (p.y as i64) < bottom - 80
                && (p.y as i64 + p.height as i64) > top + 40
            {
                return true;
            }
        }
        return false;
    }
    true
}

fn restore_window_state(app: &AppHandle, s: &Settings) {
    let Some(w) = app.get_webview_window("main") else { return };
    if let Some(p) = &s.window {
        if p.maximized {
            let _ = w.maximize();
        } else if p.width > 0 && p.height > 0 {
            let _ = w.set_size(tauri::Size::Physical(tauri::PhysicalSize::new(p.width, p.height)));
            if position_visible(app, p) {
                let _ = w.set_position(tauri::Position::Physical(tauri::PhysicalPosition::new(p.x, p.y)));
            } else {
                shell_log("window: saved position is off-screen; centring");
                let _ = w.center();
            }
        }
    }
}

/* ---------------------------------------------------------------------------------------------
 * Approval awareness: a 30 s poll of /api/approvals updates the tray tooltip, and shows one
 * native toast when the pending count rises. Plain HTTP or HTTPS as configured by the user.
 * ------------------------------------------------------------------------------------------- */

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn decode_chunked(mut body: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    loop {
        let line_end = find_subslice(body, b"\r\n").ok_or_else(|| "chunk line missing".to_string())?;
        let line = std::str::from_utf8(&body[..line_end]).map_err(|_| "chunk not utf8".to_string())?;
        let size = usize::from_str_radix(line.split(';').next().unwrap_or("").trim(), 16)
            .map_err(|_| format!("bad chunk size: {line}"))?;
        body = &body[line_end + 2..];
        if size == 0 {
            break;
        }
        if body.len() < size + 2 {
            return Err("short chunk".to_string());
        }
        out.extend_from_slice(&body[..size]);
        body = &body[size + 2..];
    }
    Ok(out)
}

/// Minimal HTTP/1.1 response parser: status 200, optional chunked, JSON body.
fn parse_http_json(raw: &[u8]) -> Result<serde_json::Value, String> {
    let sep = find_subslice(raw, b"\r\n\r\n").ok_or_else(|| "no header terminator".to_string())?;
    let head = std::str::from_utf8(&raw[..sep]).map_err(|_| "headers not utf8".to_string())?;
    let status = head.lines().next().unwrap_or("");
    if !status.contains(" 200") {
        return Err(format!("http status: {status}"));
    }
    let chunked = head
        .lines()
        .any(|l| l.to_ascii_lowercase().contains("transfer-encoding:") && l.to_ascii_lowercase().contains("chunked"));
    let body = &raw[sep + 4..];
    let bytes = if chunked { decode_chunked(body)? } else { body.to_vec() };
    serde_json::from_slice(&bytes).map_err(|e| format!("json: {e}"))
}

fn http_get_json(url: &url::Url, token: &str) -> Result<serde_json::Value, String> {
    let host = url.host_str().ok_or_else(|| "no host".to_string())?;
    let port = url.port_or_known_default().unwrap_or(80);
    let mut path = url.path().to_string();
    if path.is_empty() {
        path.push('/');
    }
    if let Some(q) = url.query() {
        path.push('?');
        path.push_str(q);
    }
    let mut stream = std::net::TcpStream::connect((host, port)).map_err(|e| e.to_string())?;
    let timeout = Some(std::time::Duration::from_secs(6));
    let _ = stream.set_read_timeout(timeout);
    let _ = stream.set_write_timeout(timeout);
    let auth = if token.is_empty() {
        String::new()
    } else {
        format!("Authorization: Bearer {token}\r\n")
    };
    let client = format!("X-Jarvis-Client: {CLIENT_ID}\r\n");
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host}\r\n{auth}{client}Accept: application/json\r\nConnection: close\r\n\r\n"
    );
    stream.write_all(req.as_bytes()).map_err(|e| e.to_string())?;
    let mut raw = Vec::new();
    stream.read_to_end(&mut raw).map_err(|e| e.to_string())?;
    parse_http_json(&raw)
}

fn start_approval_poll(app: AppHandle) {
    std::thread::spawn(move || {
        let mut last: i64 = -1;
        let mut error_logged = false;
        loop {
            std::thread::sleep(std::time::Duration::from_secs(30));
            let s = load_settings(&app);
            let Some(token) = hub_token() else { continue };
            let Ok(mut url) = url::Url::parse(s.hub_url.trim_end_matches('/')) else { continue };
            if url.scheme() != "http" {
                continue;
            }
            url.set_path("/api/approvals");
            url.set_query(None);
            match http_get_json(&url, &token) {
                Ok(v) => {
                    let count = v.get("count").and_then(|c| c.as_i64()).unwrap_or(0);
                    if let Some(tray) = app.tray_by_id("main") {
                        let text = if count > 0 {
                            format!("{APP_NAME} - {count} waiting for you")
                        } else {
                            APP_NAME.to_string()
                        };
                        let _ = tray.set_tooltip(Some(text.as_str()));
                    }
                    if last >= 0 && count > last && count > 0 {
                        use tauri_plugin_notification::NotificationExt;
                        let plural = if count == 1 { "" } else { "s" };
                        let _ = app
                            .notification()
                            .builder()
                            .title(APP_NAME)
                            .body(format!("{count} decision{plural} waiting. Open the Command Center."))
                            .show();
                    }
                    last = count;
                    error_logged = false;
                }
                Err(e) => {
                    if !error_logged {
                        shell_log(&format!("approval poll failed: {e}"));
                        error_logged = true;
                    }
                }
            }
        }
    });
}

/* ---------------------------------------------------------------------------------------------
 * A5: connection honesty. The shell, not the HUD, decides whether the hub is there. Two failed
 * 10-second probes move it to a local offline page (with the time it went down); the first success
 * navigates back to the plain hub URL, which is already signed in by the persisted cookie.
 * ------------------------------------------------------------------------------------------- */

struct ConnectionState {
    failures: u32,
    offline: bool,
    since: u64,
}

fn hub_reachable(s: &Settings) -> bool {
    let Ok(base) = url::Url::parse(s.hub_url.trim_end_matches('/')) else {
        return false;
    };
    let Ok(u) = base.join("/api/health") else { return false };
    let token = hub_token().unwrap_or_default();
    matches!(http_get_json(&u, &token), Ok(v) if v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false))
}

fn set_tray_text(app: &AppHandle, text: &str) {
    if let Some(tray) = app.tray_by_id("main") {
        let _ = tray.set_tooltip(Some(text));
    }
}

fn set_main_title(app: &AppHandle, title: &str) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.set_title(title);
    }
}

fn go_offline(app: &AppHandle, since: u64) {
    shell_log(&format!("connection: offline since {since}"));
    if let Some(w) = app.get_webview_window("main") {
        match url::Url::parse(&format!("http://tauri.localhost/offline.html?since={since}")) {
            Ok(u) => {
                if let Err(e) = w.navigate(u) {
                    shell_log(&format!("offline page navigate failed: {e}"));
                }
            }
            Err(e) => shell_log(&format!("offline page URL invalid: {e}")),
        }
        let _ = w.set_title(&format!("{APP_NAME} — hub unreachable"));
    }
    set_tray_text(app, &format!("{APP_NAME} - hub unreachable"));
    use tauri_plugin_notification::NotificationExt;
    let _ = app
        .notification()
        .builder()
        .title(APP_NAME)
        .body("Hub unreachable — retrying automatically.")
        .show();
}

fn restore_online(app: &AppHandle) {
    let s = load_settings(app);
    if let Ok(u) = url::Url::parse(s.hub_url.trim_end_matches('/')) {
        navigate_main(app, u);
    }
    set_main_title(app, &format!("{APP_NAME} — HUD"));
    set_tray_text(app, APP_NAME);
    shell_log("connection: restored");
    use tauri_plugin_notification::NotificationExt;
    let _ = app
        .notification()
        .builder()
        .title(APP_NAME)
        .body("Hub connection restored.")
        .show();
}

fn start_health_monitor(app: AppHandle) {
    std::thread::spawn(move || {
        let state = std::sync::Arc::new(std::sync::Mutex::new(ConnectionState {
            failures: 0,
            offline: false,
            since: 0,
        }));
        enum Change {
            None,
            Degraded,
            Offline(u64),
            Online,
        }
        loop {
            std::thread::sleep(std::time::Duration::from_secs(10));
            let s = load_settings(&app);
            let ok = hub_reachable(&s);
            let change = {
                let Ok(mut g) = state.lock() else { continue };
                if ok {
                    g.failures = 0;
                    if g.offline {
                        g.offline = false;
                        Change::Online
                    } else {
                        Change::None
                    }
                } else {
                    g.failures += 1;
                    if g.failures >= 2 && !g.offline {
                        g.offline = true;
                        g.since = std::time::SystemTime::now()
                            .duration_since(std::time::UNIX_EPOCH)
                            .map(|d| d.as_secs())
                            .unwrap_or(0);
                        Change::Offline(g.since)
                    } else if g.failures == 1 {
                        Change::Degraded
                    } else {
                        Change::None
                    }
                }
            };
            match change {
                Change::Online => restore_online(&app),
                Change::Offline(since) => go_offline(&app, since),
                Change::Degraded => set_tray_text(&app, &format!("{APP_NAME} - checking hub...")),
                Change::None => {}
            }
        }
    });
}

#[tauri::command]
fn get_hub_info(app: AppHandle) -> serde_json::Value {
    let s = load_settings(&app);
    let token = hub_token().unwrap_or_default();
    let base = match url::Url::parse(s.hub_url.trim_end_matches('/')) {
        Ok(u) => u,
        Err(e) => return serde_json::json!({ "ok": false, "error": e.to_string() }),
    };
    match base.join("/api/capabilities") {
        Ok(u) => match http_get_json(&u, &token) {
            Ok(v) => v,
            Err(e) => serde_json::json!({ "ok": false, "error": e }),
        },
        Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }),
    }
}

#[tauri::command]
fn retry_now(app: AppHandle) -> bool {
    let s = load_settings(&app);
    if hub_reachable(&s) {
        restore_online(&app);
        true
    } else {
        false
    }
}

fn open_app_log() {
    let Some(dir) = app_data_dir() else { return };
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("shell.log");
    if !path.exists() {
        let _ = std::fs::write(&path, b"");
    }
    let _ = std::process::Command::new("explorer")
        .arg(format!("/select,{}", path.display()))
        .spawn();
}

/// A6: a single text file with versions, connection state, config flags and the log tail. It is
/// safe to hand over: it never includes the token, only whether one is present and where it lives.
fn diagnostics_text(app: &AppHandle) -> String {
    let report = load_settings_report(app);
    let s = report.settings.clone();
    let resolved = resolve_token();
    let mut out = String::new();
    out.push_str(&format!("{APP_NAME} desktop diagnostics\r\n"));
    out.push_str(&format!("app          {}\r\n", env!("CARGO_PKG_VERSION")));
    out.push_str(&format!("client       {CLIENT_ID}\r\n"));
    out.push_str(&format!("os           {} {}\r\n", std::env::consts::OS, std::env::consts::ARCH));
    out.push_str(&format!("hub          {}\r\n", s.hub_url));
    out.push_str(&format!("auto_sign_in {}\r\n", s.auto_sign_in));
    out.push_str(&format!(
        "config       schema v{} · {}\r\n",
        s.schema_version,
        report.state()
    ));
    out.push_str(&format!(
        "token        {}\r\n",
        resolved
            .present()
            .then(|| format!("present ({} chars)", resolved.length()))
            .unwrap_or_else(|| "missing".to_string())
    ));
    out.push_str(&format!("token_source {}\r\n", resolved.source.code()));
    out.push_str(&format!(
        "marker       {}\r\n",
        resolved
            .token
            .as_ref()
            .map(|t| signin_matches(&s.hub_url, t))
            .unwrap_or(false)
    ));
    out.push_str(&format!(
        "start_with_windows {}\r\n",
        autostart_enabled()
    ));
    if let Some(p) = capture_window_state(app) {
        out.push_str(&format!(
            "window       x={} y={} {}x{} maximized={}\r\n",
            p.x, p.y, p.width, p.height, p.maximized
        ));
    }
    if let Some(dir) = app_data_dir() {
        for name in ["shell.log", "selftest.log"] {
            let path = dir.join(name);
            if let Ok(text) = std::fs::read_to_string(&path) {
                let tail: Vec<&str> = text.lines().rev().take(80).collect();
                out.push_str(&format!("\r\n--- {name} (last {} lines) ---\r\n", tail.len()));
                for line in tail.iter().rev() {
                    out.push_str(line);
                    out.push_str("\r\n");
                }
            }
        }
    }
    out
}

fn save_diagnostics(app: &AppHandle) {
    let Some(dir) = app_data_dir() else { return };
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("diagnostics.txt");
    let _ = std::fs::write(&path, diagnostics_text(app));
    let _ = std::process::Command::new("notepad").arg(&path).spawn();
    shell_log(&format!("diagnostics written to {}", path.display()));
}

fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// The five-tab settings view. Every row carries its effective value and provenance; the token
/// is reduced to presence/length/source and store errors never echo the value.
#[tauri::command]
fn get_config(app: AppHandle) -> serde_json::Value {
    let report = load_settings_report(&app);
    let s = report.settings.clone();
    let token = token_status();
    let facts = view::AppFacts {
        config_file: config_path(&app).map(|p| p.display().to_string()).unwrap_or_default(),
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        tauri_version: tauri::VERSION.to_string(),
        autostart: autostart_enabled(),
        log_file: app_data_dir()
            .map(|d| d.join("shell.log").display().to_string())
            .unwrap_or_default(),
        signin_file: signin_path()
            .map(|p| p.display().to_string())
            .unwrap_or_default(),
        signin_present: read_signin().is_some(),
        export_file: settings::default_export_path()
            .map(|p| p.display().to_string())
            .unwrap_or_default(),
        store_backend: token::CredentialManagerStore.backend().to_string(),
    };
    view::config_view(&s, &report, &token, &facts)
}

/// Write path: store a pasted hub token in Credential Manager, then sign in with it.
/// The hub may issue tokens of any length; empty/control-only values are rejected. The token is
/// never echoed back, never logged and never written to settings.json.
#[tauri::command]
fn save_token(app: AppHandle, token: String) -> Result<serde_json::Value, String> {
    let token = token::normalize_token(&token)?;
    token::CredentialManagerStore
        .set(&token)
        .map_err(|e| format!("could not store the token in Windows Credential Manager: {e}"))?;
    shell_log("token: stored in Windows Credential Manager (value never logged)");
    let sign_in = do_sign_in(&app);
    Ok(serde_json::json!({
        "stored": true,
        "signedIn": sign_in.is_ok(),
        "signInError": sign_in.err(),
    }))
}

/// Forget path: delete the Credential Manager entry and clear the session.
#[tauri::command]
fn forget_token(app: AppHandle) -> Result<(), String> {
    token::CredentialManagerStore
        .delete()
        .map_err(|e| format!("could not delete the stored token: {e}"))?;
    let s = load_settings(&app);
    clear_signin();
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.clear_all_browsing_data();
        if let Ok(u) = url::Url::parse(s.hub_url.trim_end_matches('/')) {
            navigate_main(&app, u);
        }
    }
    shell_log("token: deleted from Windows Credential Manager; session cleared");
    Ok(())
}

/// Export: atomic, secret-free JSON in the app data directory, then reveal in Explorer.
#[tauri::command]
fn export_config(app: AppHandle) -> Result<serde_json::Value, String> {
    let s = load_settings(&app);
    let path = settings::default_export_path().ok_or_else(|| "no LOCALAPPDATA directory".to_string())?;
    let text = settings::export_json(&s, now_secs())?;
    settings::write_text_atomic(&path, &text)?;
    let _ = std::process::Command::new("explorer")
        .arg(format!("/select,{}", path.display()))
        .spawn();
    shell_log(&format!("config: exported (no secrets) to {}", path.display()));
    Ok(serde_json::json!({
        "path": path.display().to_string(),
        "schemaVersion": settings::CURRENT_SCHEMA_VERSION,
        "hasSecrets": false,
    }))
}

/// Import: validate a previously exported document (secret fields are rejected, then applied
/// atomically). Backs up the current config first so an import is always reversible.
#[tauri::command]
fn import_config(app: AppHandle, path: String) -> Result<serde_json::Value, String> {
    let p = PathBuf::from(path.trim());
    if path.trim().is_empty() {
        return Err("give the path of a settings export file to import".to_string());
    }
    let text = std::fs::read_to_string(&p).map_err(|e| format!("cannot read {}: {e}", p.display()))?;
    let imported = settings::import_json(&text)?;
    if parse_hotkey(&imported.hotkey).is_none() {
        return Err("the imported hotkey is not one of the supported presets".to_string());
    }
    if let Some(current) = config_path(&app) {
        if current.exists() {
            let backup = current.with_file_name(format!(
                "settings.backup-{}.json",
                now_secs()
            ));
            let _ = std::fs::copy(&current, &backup);
        }
    }
    let mut merged = load_settings(&app);
    merged.hub_url = imported.hub_url;
    merged.auto_sign_in = imported.auto_sign_in;
    merged.close_to_tray = imported.close_to_tray;
    merged.start_with_windows = imported.start_with_windows;
    merged.hotkey = imported.hotkey;
    if let Err(e) = set_autostart(merged.start_with_windows) {
        shell_log(&format!("autostart: {e}"));
    }
    save_settings(&app, &merged)?;
    shell_log(&format!("config: imported from {} (secret fields rejected)", p.display()));
    Ok(serde_json::json!({
        "imported": true,
        "hubUrl": merged.hub_url,
        "schemaVersion": settings::CURRENT_SCHEMA_VERSION,
    }))
}

/// Reset: restore defaults atomically. The stored token is *not* touched (it is not config);
/// use "Forget token" for that.
#[tauri::command]
fn reset_config(app: AppHandle) -> Result<serde_json::Value, String> {
    let defaults = Settings::default();
    save_settings(&app, &defaults)?;
    if let Err(e) = set_autostart(defaults.start_with_windows) {
        shell_log(&format!("autostart: {e}"));
    }
    shell_log("config: reset to defaults (token left in Credential Manager)");
    Ok(serde_json::json!({
        "reset": true,
        "hubUrl": defaults.hub_url,
        "tokenKept": true,
    }))
}

#[tauri::command]
fn save_config(
    app: AppHandle,
    hub_url: String,
    auto_sign_in: bool,
    close_to_tray: bool,
    start_with_windows: bool,
    hotkey: String,
) -> Result<(), String> {
    let url = hub_url.trim();
    if !(url.starts_with("http://") || url.starts_with("https://")) {
        return Err("hub URL must start with http:// or https://".to_string());
    }
    if parse_hotkey(&hotkey).is_none() {
        return Err("hotkey must be one of the supported presets".to_string());
    }
    let mut s = load_settings(&app);
    s.hub_url = url.trim_end_matches('/').to_string();
    s.auto_sign_in = auto_sign_in;
    s.close_to_tray = close_to_tray;
    s.start_with_windows = start_with_windows;
    if let Err(e) = set_autostart(start_with_windows) {
        shell_log(&format!("autostart: {e}"));
    }
    s.hotkey = hotkey;
    save_settings(&app, &s)
}

#[tauri::command]
fn sign_in(app: AppHandle) -> Result<(), String> {
    do_sign_in(&app)
}

/// Clear the session marker and the WebView2 cookie jar. The stored Credential Manager token is
/// kept (use `forget_token` to delete it).
#[tauri::command]
fn sign_out(app: AppHandle) {
    do_sign_out(&app);
}

/// This App tab shortcuts: save/open diagnostics without going through the tray.
#[tauri::command]
fn save_diagnostics_now(app: AppHandle) -> Result<String, String> {
    let dir = app_data_dir().ok_or_else(|| "no LOCALAPPDATA directory".to_string())?;
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("diagnostics.txt");
    std::fs::write(&path, diagnostics_text(&app)).map_err(|e| e.to_string())?;
    let _ = std::process::Command::new("notepad").arg(&path).spawn();
    shell_log(&format!("diagnostics written to {}", path.display()));
    Ok(path.display().to_string())
}

#[tauri::command]
fn open_log_folder() {
    open_app_log();
}

#[tauri::command]
fn open_command_center(app: AppHandle) -> Result<(), String> {
    let s = load_settings(&app);
    let u = url::Url::parse(s.hub_url.trim_end_matches('/')).map_err(|e| e.to_string())?;
    navigate_main(&app, u);
    show_main(&app);
    Ok(())
}

fn run_self_test() -> i32 {
    let mut lines: Vec<String> = Vec::new();
    let mut failures = 0usize;
    {
        let mut check = |name: &str, ok: bool, detail: String| {
            lines.push(format!("{} {} {}", if ok { "PASS" } else { "FAIL" }, name, detail));
            if !ok {
                failures += 1;
            }
        };

        let config_file = settings_path_default();
        let report = settings::load_at(config_file.as_deref(), &settings::ProcessEnv);
        let s = report.settings.clone();
        check(
            "settings path",
            config_file.as_ref().map(|p| p.exists()).unwrap_or(false),
            config_file
                .as_ref()
                .map(|p| p.display().to_string())
                .unwrap_or_else(|| "APPDATA missing".to_string()),
        );
        check(
            "config schema",
            report.state() != "corrupt-defaults"
                && report.settings.schema_version == settings::CURRENT_SCHEMA_VERSION,
            format!(
                "v{} ({})",
                report.settings.schema_version,
                report.state()
            ),
        );

        let base = url::Url::parse(s.hub_url.trim_end_matches('/'));
        check(
            "hub URL",
            base.is_ok(),
            s.hub_url.clone(),
        );
        let resolved = token_status();
        let token = resolved.token.clone();
        check(
            "hub token",
            token.as_ref().map(|t| !t.trim().is_empty()).unwrap_or(false),
            token
                .as_ref()
                .map(|t| format!("{} chars", t.chars().count()))
                .unwrap_or_else(|| "missing".to_string()),
        );
        check(
            "token storage",
            resolved.present() && resolved.source.secure(),
            format!("{} · {}", resolved.source.code(), resolved.source.label()),
        );

        if let Ok(base) = base {
            let auth = token.clone().unwrap_or_default();
            match base.join("/api/health") {
                Ok(u) => match http_get_json(&u, &auth) {
                    Ok(v) => check("hub health", v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false), v.to_string()),
                    Err(e) => check("hub health", false, e),
                },
                Err(e) => check("hub health", false, e.to_string()),
            }
            if let Some(t) = &token {
                match base.join("/api/approvals") {
                    Ok(u) => match http_get_json(&u, t) {
                        Ok(v) => check("approvals read", v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false), format!("count={}", v.get("count").and_then(|c| c.as_i64()).unwrap_or(-1))),
                        Err(e) => check("approvals read", false, e),
                    },
                    Err(e) => check("approvals read", false, e.to_string()),
                }
            }
            if let Some(t) = &token {
                check(
                    "sign-in marker",
                    signin_matches(&s.hub_url, t),
                    "steady-state launch will not use the token URL".to_string(),
                );
                match base.join("/api/capabilities") {
                    Ok(u) => match http_get_json(&u, t) {
                        Ok(v) => {
                            let features = v.get("features").and_then(|f| f.as_array()).map(|a| a.len()).unwrap_or(0);
                            let hub = v.get("hubVersion").and_then(|x| x.as_str()).unwrap_or("?");
                            let api = v.get("api").and_then(|x| x.as_i64()).unwrap_or(0);
                            check(
                                "hub capabilities",
                                v.get("ok").and_then(|x| x.as_bool()).unwrap_or(false) && features > 0,
                                format!("hub={hub} api={api} features={features}"),
                            )
                        }
                        Err(e) => check("hub capabilities", false, e),
                    },
                    Err(e) => check("hub capabilities", false, e.to_string()),
                }
            }
        }

        // An export must never carry the token or any secret field. Checked in memory only.
        match settings::export_json(&s, now_secs()) {
            Ok(text) => {
                let leaked = token.as_ref().map(|t| text.contains(t)).unwrap_or(false);
                let value: serde_json::Value =
                    serde_json::from_str(&text).unwrap_or(serde_json::Value::Null);
                let clean = !leaked
                    && settings::secret_key_in(&value).is_none()
                    && !text.to_ascii_lowercase().contains("\"token\"");
                check(
                    "config export",
                    clean,
                    "secret-free JSON (token and any secret field excluded)"
                        .to_string(),
                );
            }
            Err(e) => check("config export", false, e),
        }
    }

    let text = lines.join("\r\n") + "\r\n";
    println!("{text}");
    if let Some(dir) = app_data_dir() {
        let _ = std::fs::create_dir_all(&dir);
        let _ = std::fs::write(dir.join("selftest.log"), &text);
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let _ = std::fs::write(dir.join("selftest.log"), &text);
        }
    }
    if failures == 0 { 0 } else { 1 }
}


/// Preset-only global hotkey parser (Ctrl/Alt/Shift + J/K/Space).
fn parse_hotkey(value: &str) -> Option<Shortcut> {
    let mut mods = Modifiers::empty();
    let mut key: Option<Code> = None;
    for part in value.split('+').map(|p| p.trim().to_ascii_lowercase()) {
        match part.as_str() {
            "ctrl" | "control" => mods |= Modifiers::CONTROL,
            "alt" => mods |= Modifiers::ALT,
            "shift" => mods |= Modifiers::SHIFT,
            "j" => key = Some(Code::KeyJ),
            "k" => key = Some(Code::KeyK),
            "space" => key = Some(Code::Space),
            _ => return None,
        }
    }
    let key = key?;
    if mods.is_empty() {
        return None;
    }
    Some(Shortcut::new(Some(mods), key))
}
fn main() {
    if std::env::args().any(|arg| arg == "--self-test") {
        std::process::exit(run_self_test());
    }
    let _ = std::panic::take_hook();
    std::panic::set_hook(Box::new(|info| {
        eprintln!("PANIC {info}");
        shell_log(&format!("PANIC {info}"));
    }));
    shell_log(&format!(
        "start version={} profile={}",
        env!("CARGO_PKG_VERSION"),
        if cfg!(debug_assertions) { "debug" } else { "release" }
    ));

    tauri::Builder::default()
        // single-instance must be registered first: a second launch focuses the existing window.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            show_main(app);
        }))
        .plugin(
            tauri_plugin_log::Builder::new()
                .targets([Target::new(TargetKind::Stdout)])
                .build(),
        )
        .plugin(tauri_plugin_notification::init())
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, _shortcut, event| {
                    if event.state() == ShortcutState::Pressed {
                        show_main(app);
                    }
                })
                .build(),
        )
        .invoke_handler(tauri::generate_handler![
            get_config,
            save_config,
            save_token,
            forget_token,
            export_config,
            import_config,
            reset_config,
            sign_in,
            sign_out,
            save_diagnostics_now,
            open_log_folder,
            open_command_center,
            retry_now,
            get_hub_info
        ])
        .setup(|app| {
            shell_log("setup: begin");
            eprintln!("jarvis-setup: begin");
            let handle = app.handle().clone();
            let first_run = config_path(&handle).map(|p| !p.exists()).unwrap_or(false);

            // Sign in once at launch when configured. Steady state opens the plain URL and relies
            // on the cookie WebView2 persisted; the token URL is only used when the marker is
            // missing or the token/hub changed.
            let s = load_settings(&handle);
            // Keep the Run key in sync with the saved (opt-in) preference.
            if s.start_with_windows != autostart_enabled() {
                if let Err(e) = set_autostart(s.start_with_windows) {
                    shell_log(&format!("autostart reconcile: {e}"));
                }
            }
            let token_state = token_status();
            let (start, used_token) = start_url(&s);
            shell_log(&format!(
                "setup: hub={} auto_sign_in={} token_present={} token_source={} token_signin={}",
                s.hub_url,
                s.auto_sign_in,
                token_state.present(),
                token_state.source.code(),
                used_token
            ));
            // Build the main window here so its navigation handler exists before the first page
            // load. Only the currently configured hub origin is allowed in-app; anything else
            // opens in the default browser and is cancelled inside the webview. The allowlist is
            // re-read on each navigation so changing the hub URL in Settings applies immediately.
            let nav_handle = handle.clone();
            let new_handle = handle.clone();
            let _main = WebviewWindowBuilder::new(app, "main", WebviewUrl::External(start))
                .title(format!("{APP_NAME} — HUD"))
                .inner_size(1440.0, 900.0)
                .min_inner_size(960.0, 640.0)
                .center()
                .on_navigation(move |u| {
                    let settings = load_settings(&nav_handle);
                    if nav_allowed(u, &allowed_origins(&settings)) {
                        true
                    } else {
                        open_blocked_external(u);
                        false
                    }
                })
                .on_new_window(move |u, _features| {
                    let settings = load_settings(&new_handle);
                    if !nav_allowed(&u, &allowed_origins(&settings)) {
                        open_blocked_external(&u);
                    }
                    tauri::webview::NewWindowResponse::Deny
                })
                .build()
                .map_err(|e| {
                    shell_log(&format!("main window build failed: {e}"));
                    e
                })?;
            restore_window_state(&handle, &s);
            shell_log("setup: main window ready (hub origins only)");

            let open_i = MenuItem::with_id(&handle, "open", "Command Center", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu open: {e}"); e })?;
            let reload_i = MenuItem::with_id(&handle, "reload", "Reload HUD", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu reload: {e}"); e })?;
            let signin_i = MenuItem::with_id(&handle, "signin", "Sign in now", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu signin: {e}"); e })?;
            let signout_i = MenuItem::with_id(&handle, "signout", "Sign out", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu signout: {e}"); e })?;
            let settings_i =
                MenuItem::with_id(&handle, "settings", "Settings…", true, None::<&str>)
                    .map_err(|e| { eprintln!("jarvis-setup: menu settings: {e}"); e })?;
            let log_i = MenuItem::with_id(&handle, "log", "Open app log", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu log: {e}"); e })?;
            let diag_i = MenuItem::with_id(&handle, "diag", "Save diagnostics", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu diag: {e}"); e })?;
            let quit_i = MenuItem::with_id(&handle, "quit", "Quit JARVIS Community", true, None::<&str>)
                .map_err(|e| { eprintln!("jarvis-setup: menu quit: {e}"); e })?;
            let sep = PredefinedMenuItem::separator(&handle)
                .map_err(|e| { eprintln!("jarvis-setup: menu sep: {e}"); e })?;
            let menu = Menu::with_items(
                &handle,
                &[
                    &open_i,
                    &reload_i,
                    &signin_i,
                    &signout_i,
                    &settings_i,
                    &log_i,
                    &diag_i,
                    &sep,
                    &quit_i,
                ],
            )
            .map_err(|e| { eprintln!("jarvis-setup: menu build: {e}"); e })?;
            eprintln!("jarvis-setup: menu built");

            let mut tray = TrayIconBuilder::with_id("main")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "open" => show_main(app),
                    "reload" => {
                        if let Some(w) = app.get_webview_window("main") {
                            let _ = w.eval("location.reload()");
                        }
                    }
                    "signin" => {
                        let _ = do_sign_in(app);
                    }
                    "signout" => do_sign_out(app),
                    "settings" => open_settings(app),
                    "log" => open_app_log(),
                    "diag" => save_diagnostics(app),
                    "quit" => {
                        save_window_state(app);
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)
                .map_err(|e| { eprintln!("jarvis-setup: tray build: {e}"); e })?;
            eprintln!("jarvis-setup: tray built");

            // Configured hotkey, with Ctrl+Alt+J when another app owns the chosen combination.
            let primary = parse_hotkey(&s.hotkey)
                .unwrap_or_else(|| Shortcut::new(Some(Modifiers::CONTROL | Modifiers::SHIFT), Code::KeyJ));
            if app.global_shortcut().register(primary).is_err() {
                let alt = Shortcut::new(Some(Modifiers::CONTROL | Modifiers::ALT), Code::KeyJ);
                let _ = app.global_shortcut().register(alt);
                shell_log(&format!("hotkey: {} busy; using Ctrl+Alt+J", s.hotkey));
            }
            eprintln!("jarvis-setup: hotkey registered");
            shell_log("setup: tray + hotkey ready");

            start_approval_poll(handle.clone());
            start_health_monitor(handle.clone());
            if first_run {
                shell_log("first run: opening connection settings");
                open_settings(&handle);
            }

            Ok(())
        })
        // Tray-first: closing the window hides it; Quit is the only way out. Save bounds on the way
        // out so the next launch restores the same viewport (panel geometry is clamped to it).
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if window.label() == "main" {
                    save_window_state(window.app_handle());
                    if !load_settings(window.app_handle()).close_to_tray {
                        window.app_handle().exit(0);
                        return;
                    }
                }
                // Hard pause before hiding: WebView2 keeps rendering a hidden window unless the
                // page is told, and a focus event can otherwise undo the blur fallback.
                if let Some(w) = window.app_handle().get_webview_window("main") {
                    let _ = w.eval("window.__jarvisPause=true;window.__jarvisBlurred=true;document.body.classList.add('jarvis-paused');");
                }
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .run(tauri::generate_context!())
        .expect("error while running the JARVIS Community desktop shell");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sign_in_url_encodes_the_token() {
        let u = sign_in_url("http://127.0.0.1:8099/", "a+b/c=").unwrap();
        assert_eq!(u.scheme(), "http");
        assert_eq!(u.path(), "/");
        assert!(u.query().unwrap().contains("token=a%2Bb%2Fc%3D"));
    }

    #[test]
    fn default_settings_are_local_and_autostart_is_opt_in() {
        let s = Settings::default();
        assert!(s.auto_sign_in);
        assert_eq!(s.hub_url, "http://127.0.0.1:8099");
        assert!(!s.start_with_windows);
    }

    #[test]
    fn navigation_is_limited_to_configured_origins() {
        let s = Settings {
            hub_url: "https://hub.example:9443".to_string(),
            ..Default::default()
        };
        let origins = allowed_origins(&s);
        assert!(nav_allowed(&url::Url::parse("https://hub.example:9443/api/state").unwrap(), &origins));
        assert!(!nav_allowed(&url::Url::parse("https://evil.example/").unwrap(), &origins));
        assert!(!nav_allowed(&url::Url::parse("http://127.0.0.1:8099/").unwrap(), &origins));
        assert!(!nav_allowed(&url::Url::parse("file:///C:/x").unwrap(), &origins));
        assert!(nav_allowed(&url::Url::parse("http://tauri.localhost/offline.html").unwrap(), &origins));
    }

    #[test]
    fn hotkey_presets_parse() {
        assert!(parse_hotkey("Ctrl+Shift+J").is_some());
        assert!(parse_hotkey("Ctrl+Alt+Space").is_some());
        assert!(parse_hotkey("J").is_none());
        assert!(parse_hotkey("Ctrl+Shift+Z").is_none());
    }

    #[test]
    fn settings_without_window_field_still_parse() {
        let raw = r#"{"hub_url":"http://x","auto_sign_in":true}"#;
        let s: Settings = serde_json::from_str(raw).unwrap();
        assert!(s.window.is_none());
    }

    #[test]
    fn window_placement_roundtrips() {
        let raw = r#"{"hub_url":"http://x","auto_sign_in":true,"window":{"x":10,"y":20,"width":1440,"height":900,"maximized":false}}"#;
        let s: Settings = serde_json::from_str(raw).unwrap();
        let w = s.window.unwrap();
        assert_eq!((w.x, w.y, w.width, w.height), (10, 20, 1440, 900));
    }

    #[test]
    fn token_hash_is_sha256_and_distinct() {
        let a = token_hash("abc");
        assert_eq!(a.len(), 64);
        assert_eq!(a, token_hash("abc"));
        assert_ne!(a, token_hash("abd"));
    }

    #[test]
    fn parses_plain_json_response() {
        let raw = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 9\r\n\r\n{\"ok\":true}";
        let v = parse_http_json(raw).unwrap();
        assert_eq!(v["ok"], true);
    }

    #[test]
    fn parses_chunked_json_response() {
        let raw = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n7\r\n{\"a\":1}\r\n0\r\n\r\n";
        let v = parse_http_json(raw).unwrap();
        assert_eq!(v["a"], 1);
    }

    #[test]
    fn rejects_non_200() {
        let raw = b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n";
        assert!(parse_http_json(raw).is_err());
    }
}
