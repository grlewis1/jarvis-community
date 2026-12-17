# Troubleshooting

## Logs and health

- **Windows:** `<install>\data\hub.log`; the hub also writes `data\hub.pid` while running.
- **Linux native:** `sudo journalctl -u jarvis-community -n 100 --no-pager` and
  `<data>/hub.log`.
- **Docker:** `docker logs jarvis-community --tail 100`.
- Health endpoint: `http://127.0.0.1:8099/api/health` returns `{ok, version, configured}`.
- `data\audit.jsonl` records setup, login, approvals and task actions.

Logs contain request paths/status and operational errors, not request bodies or API
keys. Still treat logs as private; they may contain entity names, task text or model
errors. Do not post them publicly without reviewing.

## Install / start

- **Hub does not start / setup page does not open**
  - Port 8099 may already be in use. On Windows stop the other program (or use the Linux
    installer with a different `--port`). Check `data\hub.log` for `EADDRINUSE`.
  - Check that Node was extracted (`node_runtime\node.exe` on Windows) and that your
    antivirus did not quarantine it.
  - Check `Start JARVIS` then open `http://127.0.0.1:8099/`.
- **"Server mode needs Administrator rights"** — close the installer, right-click it and
  choose **Run as administrator**.
- **Setup code invalid/expired** — codes do not expire, but they change if the data folder
  is reset; read the current `setup-code.txt`. On loopback the code is not required.
- **Installer reports success but the boot task is missing** — server mode task
  registration needs an elevated installer; rerun as Administrator. Use `Start JARVIS`
  manually meanwhile.
- **Uninstall cannot remove the boot task** — run the uninstaller as Administrator.
- **Linux `install.sh` says "Run as root"** — use `sudo`.
- **Linux "no bundled Node and no system Node 22+"** — use `--mode docker` or install
  Node 22+; the bundled Linux runtime is x64 only.
- **Docker build fails** — confirm Docker + Compose plugin, network access to pull
  `node:26-alpine`, and run `docker compose up -d --build` from the install folder.
- **Windows SmartScreen** — test builds are unsigned; verify the SHA-256 and use **More
  info → Run anyway** only if you trust the source.

## Setup and settings

- **Provider test fails** — check base URL, model, key and network from the hub host. For
  Ollama, verify you use `/v1` and a model that is pulled. A local endpoint on another
  machine must listen on a reachable interface. Try the provider independently (e.g.
  `curl`).
- **Chat returns "The AI provider returned..."** — the message is the provider's redacted
  error. Check model name, quota, key and tool support. Ordinary chat works even if a
  model does not support tools; Home Assistant actions may not.
- **Settings change doesn't apply** — provider/HA changes apply immediately. Network
  host/port changes rebind after a moment; reconnect using the new address. A token
  rotation signs out existing clients; sign in again and update paired phones/runners.
- **Forgot hub token** — it is stored in `<data>/config.json` as `"token"`; with
  filesystem access you can read it. Rotate it if you suspect exposure. If you cannot
  access the data folder, reset `config.json` and rerun setup (this forgets settings but
  keeps other data files).
- **Lost mobile signing key** — future APKs cannot install over the old one; uninstall
  the app and reinstall a new-key build (and rebuild/reinstall the watch). Keep backups.

## Home Assistant

- **401/403** — bad/expired long-lived token or HA user lacks access; create a new token.
- **401 after adding a token** — check no extra spaces/quotes were pasted.
- **Connection refused/timeout** — HA not reachable from the hub host; check URL, port,
  firewall and that the hub isn't inside a container with different networking.
- **TLS/self-signed error** — use a certificate the hub host trusts or a local trusted
  HTTP URL.
- **No entities** — the token's user may not see them; test with `/api/states` from the
  hub host.
- **Approval arrived but action fails** — read the notification/HUD error; check the HA
  service call in HA logs. Lock/alarm/camera/script actions are intentionally refused.
- **Direct HUD control missing** — **Allow control** must be on; read-only mode only
  shows states.

## Phone and watch

- **Pairing QR does not open the app** — install the community APK first; use manual
  Settings with the hub URL/token. On Android 17+ allow local network access when
  prompted.
- **App says cannot reach hub** — use the LAN/VPN address from the hub, not
  `127.0.0.1`; confirm the hub is on LAN and firewall allows TCP 8099; test
  `http://<hub-ip>:8099/api/health` from the phone browser.
- **Pairing fails/expired** — generate a new code in HUD Add-ons; ensure phone clock and
  network are okay.
- **Signature error installing** — uninstall the old JARVIS build first; this community
  APK has a different signer. Install phone and watch built with the same key.
- **Watch install** — Wear OS sideload needs ADB/developer options or an internal track.
  Both APKs must share app id and signing cert.
- **No watch relay** — confirm the watch is paired to the phone, both apps installed,
  and the phone's notification service is running (battery optimization can kill it).
- **No notifications** — grant notification permission and allow the foreground service
  to run; check the phone logs/connection.
- **App update not offered** — the hub must serve a newer `android.json`/APK in
  `<install>/addons`; the phone's versionCode must be lower. Reinstall if the signer
  changed. Watch updates are manual.

## Agents

- **Task stays queued** — no runner is polling, the runner token is wrong/rotated, or the
  hub is unreachable from the runner. Run `node runners/dsh-runner.mjs --check`.
- **Runner gets 401/403** — use the runner token from Settings → Agents (not the hub
  token unless intentionally using that); rotate and update the runner if changed.
- **Runner 409 on claim** — another runner claimed it; this is normal.
- **Task fails** — the runner's own DSH/model/toolchain failed; inspect the task error in
  the HUD and the runner logs. DSH must be installed/configured on the runner machine.
- **Permission prompts** — this edition has no interactive runner permission flow; use
  runner-side sandboxing.
- **Cancel doesn't kill the process** — the hub marks the task cancelled, but it cannot
  forcibly stop a runner process; configure your runner/process manager accordingly.

## Updates

- **"Update channel not configured"** — set `owner/repo` in Settings → Updates or rerun
  build with defaults.
- **"No published release" / GitHub 404** — the repo must be public and have a published
  (non-draft) release. Private repos cannot be read unauthenticated.
- **"already up to date"** — compare the release tag (`vX.Y.Z`) with the hub version.
  The tag must be higher; source commits alone do nothing.
- **Automatic install not available** — only Windows installed builds can auto-install;
  Linux and source checkouts show a release link. On Windows, the install marker
  `install-mode.txt` must exist (i.e. installed, not run from source).
- **Checksum/installer error** — the release needs both the installer and
  `SHA256SUMS.txt` with a matching line; refused downloads are not run.
- **Update kills/doesn't restart** — ensure the installer has permission to stop the
  old process. On server mode it must run elevated; on PC mode the current user must own
  the install. Run the installer manually if the automatic path fails; data is preserved.
- **Server update** — see [Updates](UPDATES.md); use `install.sh --update`, not the
  Windows installer.
- **Android update fails** — signer/app id mismatch or versionCode not increased. Both
  APKs must use the same community key.

## Still stuck

Capture, for a private report to whoever gave you the build:

- hub version and platform (`GET /api/health`, HUD Settings), install mode;
- the relevant log lines with tokens/keys removed;
- exact steps and whether there is an HTTP status;
- for phone: Android/Wear version, whether manual or QR pairing, and app build.

Do not post `config.json`, full logs, QR codes, tokens or personal conversation content
publicly.
