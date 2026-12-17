# Manual acceptance checklist

Automated clean-VM checks on 2026-12-17 covered the Windows PC and elevated server-mode
installs, boot task, setup/chat, default-path install, desktop window, uninstall, and
Linux native/Docker install/uninstall (see [Audit](AUDIT.md)). Use this checklist for the
remaining acceptance: physical phone/watch pairing, tray/hotkey desktop behavior,
interactive installer pages, LAN access from another device on a Private/Domain network,
real DSH, and a real public GitHub update. Record the date, build hashes and results.

## 0. Before you start

- Verify `dist/SHA256SUMS.txt` matches the files you are testing.
- Use a fresh Windows 10/11 VM (or a test user profile) with no old JARVIS under
  `%LOCALAPPDATA%\Programs`. Keep the test install/data folders somewhere you can delete.
- Have a test AI endpoint/key (or local Ollama), optionally a test Home Assistant, and a
  test Android phone. Do not use your main hub token or every HA credential for testing.
- If testing a GitHub update, create a throwaway published release with a higher version
  and matching assets; do not overwrite your real release just for the test.

## 1. Windows — PC install (non-admin)

- [ ] Run `Jarvis-Setup-0.1.0.exe` as a normal user. SmartScreen warning appears (unsigned).
- [ ] **Directory page:** install to a path containing a space, e.g. `D:\Test Apps\JARVIS`.
- [ ] **Components page:** choose Desktop HUD, mobile+watch, no server mode, auto-start.
- [ ] Install completes. `data\`, `core\`, `node_runtime\`, `desktop\`, `addons\`, `runners\`,
      `docs\`, `Uninstall.exe`, `JarvisHub.vbs`, `Open-Hud.ps1`, `Open-Desktop.ps1` exist.
- [ ] The setup wizard opens at `http://127.0.0.1:8099/setup`; no admin/console is needed.
- [ ] Start menu has JARVIS HUD, JARVIS Desktop, Start JARVIS, Allow phone access, Uninstall,
      Documentation. Desktop shortcut exists.
- [ ] **Wizard:** profile; provider test succeeds; voice optional; HA optional; agent token
      shown; add-ons ticked; LAN toggle and public URL; finish screen shows hub/runner token.
- [ ] Sign-out/login from `/login` works with the hub token; wrong token is refused.
- [ ] Chat works; streaming appears; a tool call (HA read/approval) works if configured.
- [ ] **Desktop:** Start menu JARVIS Desktop opens the Tauri app and signs in without
      pasting the token (uses environment override from the installer launcher). Tray,
      hotkey, close-to-tray and sign-out work. Does the HUD load? (was not verifiable here)
- [ ] **Add-ons:** download links; phone APK QR/download works; pairing code one-time;
      no old JARVIS data appears.
- [ ] **Update:** with a public release repo configured, Check for updates shows the newer
      version. (Prefer testing against a throwaway repo.) If enabled, install confirms,
      checksum-verifies, runs the installer, keeps data/components and restarts the hub.
      Without a repo, the message is clear.
- [ ] **Restart:** reboot/sign back in; hub starts automatically (if selected); data persists.
- [ ] **Firewall:** phone on LAN can fetch `/api/health`/`/addons` after allowing TCP 8099.
- [ ] **Uninstall:** boot/startup entry removed; shortcuts removed; program files removed;
      with "No" data remains; reinstall finds existing data. With "Yes" data is gone.
- [ ] No owner data: inspect `data` after the test; no old tokens/IPs/names appear.

## 1b. Windows — portable ZIP

- [ ] Extract `Jarvis-Portable-0.1.0.zip` to a path with spaces; no admin/install.
- [ ] `Start-Jarvis.cmd` starts the hub and opens setup; `Start-Desktop.cmd` opens the
      browser setup before configuration and the desktop app after; `Start-Jarvis-Console.cmd`
      shows logs.
- [ ] Data is confined to `<extracted>\data`; add-ons are served in `/addons`.
- [ ] After setup, LAN toggle/firewall helper works; no auto-start/shortcuts/uninstaller
      exist (by design).
- [ ] Update by replacing files while keeping `data`; desktop/portable limitations match
      docs.

## 2. Windows — server mode (Administrator)

- [ ] Run installer **as Administrator**; select Windows server mode and auto-start.
- [ ] Scheduled task `JARVIS Community Hub` exists (Task Scheduler) and is running.
- [ ] Firewall rule for TCP 8099 exists if added; remote machine can open the setup page
      with the printed code; wrong code is refused; loopback works.
- [ ] Reboot: task starts the hub without sign-in. `GET /api/health` from the server.
- [ ] Silent update keeps mode/task; uninstall as Administrator removes the task.
- [ ] Selecting server mode without elevation aborts with the documented message.

## 3. Linux server (native + Docker)

- [ ] Unzip; `sudo bash install.sh`; choose non-default install/data paths and a port;
      choose add-ons; systemd unit starts; setup URL + code printed.
- [ ] Complete setup; sign in; add-ons download; static UI.
- [ ] `sudo bash install.sh --update` from a newer bundle preserves data/add-ons and restarts.
- [ ] `sudo /opt/jarvis/update.sh --check` / `--update` with a public release (if used).
- [ ] `sudo /opt/jarvis/uninstall.sh --keep-data` removes service/files but keeps data;
      `--purge` deletes data.
- [ ] Docker: `sudo bash install.sh --mode docker`; container builds/starts; setup works;
      data volume is external; `docker compose up -d --build` update preserves data.
- [ ] ShellCheck clean; firewall guidance matches the chosen port.

## 4. Android phone

- [ ] Uninstall any older build with the same app id first.
- [ ] Install from the hub's `/addons` page; first run opens the setup/settings sheet.
- [ ] Manual URL + token works; QR `jarvis://pair?url=...&code=...` exchanges the code and
      shows PAIRED; expired/wrong code fails clearly.
- [ ] Chat (streaming) works; hub offline shows an honest error (no silent fallback).
- [ ] Notifications arrive while the app is backgrounded; Approve/Decline answers an HA
      approval; result reaches the hub.
- [ ] Settings change reconnects without a full relaunch where intended.
- [ ] Update offers a newer hub-served APK and installs it (same signer).
- [ ] No old credentials/endpoints in the APK (covered statically).

## 5. Wear OS watch

- [ ] Install the watch APK on a watch paired with the phone (ADB or internal testing).
- [ ] Watch asks a question; phone relays; response appears; TTS works if configured.
- [ ] Approval notifications/cards show; watch answer reaches the hub.
- [ ] Reinstall/update flow is understood (manual in this build).
- [ ] Phone+watch same signer; messages are delivered.

## 6. Agent runner / DSH

- [ ] `node runners/dsh-runner.mjs --check` against the hub with a runner token succeeds
      and claims nothing.
- [ ] Queue a task; `--once` runs with local DSH; result appears; notes update.
- [ ] Failure (bad DSH/model) reports failed; cancellation/timeout stops the child where
      the OS allows.
- [ ] Runner token cannot access Settings/HA (it is scoped); hub token works only as
      documented.
- [ ] DSH is installed/configured separately; no DSH was bundled.
- [ ] Real DSH headless is exercised (not just the fake test binary).

## 7. Security/privacy checks

- [ ] No owner names/IPs/tokens/URLs in the install, data, docs, or network traffic except
      the endpoints you configured.
- [ ] Setup code not usable from a remote device without itself; setup disabled after
      completion.
- [ ] Token rotation signs out sessions and breaks old paired phones until re-paired.
- [ ] HA control fails closed for locks/alarms/cameras/scripts; chat writes require
      approval; direct HUD writes only when control is enabled.
- [ ] No telemetry calls; only configured providers/HA/GitHub update check.
- [ ] Files in `.audit` (signing key) and the private audit folder are never copied into a
      release or shared.

## 8. Sign-off

Record: tester, date, Windows/Linux/phone/watch versions, build SHA-256, pass/fail per
section, defects with logs (secrets removed). If any of sections 1–5 fails, fix and rebuild
before distributing.
