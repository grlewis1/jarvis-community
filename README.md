# J.A.R.V.I.S. Community Edition

**Homepage:** <https://grlewis1.github.io/jarvis-community/> · **Downloads:** <https://github.com/Grlewis1/jarvis-community/releases>

A self-hosted personal assistant you can run on your own Windows PC or Linux server. It
brings its own local data, a browser HUD, an optional Windows desktop HUD, optional
Android and Wear OS add-ons, optional Home Assistant, and configurable agent runners.

This is a clean community test build: it contains no owner data, no shared API keys, no
bundled model weights and no telemetry. You connect **your own** model provider and
services. The project owner's own JARVIS installation is a separate system and is not
touched by this package.

> **Status: friend test build (0.1.0).** Read the "Known limits" section and the audit
> report before relying on it for anything important.

## What you need

- **Windows PC:** Windows 10/11 x64. The installer includes everything the hub needs
  (Node runtime, web HUD). The optional desktop HUD uses Microsoft Edge WebView2, which
  is normally already present. No Node, Docker or admin rights are needed for a normal
  PC install.
- **Server:** Linux x64 with systemd (bundled Node runtime) or Docker with Compose.
  Other Linux architectures need a system Node 22+ install or Docker. Windows servers
  can use the Windows installer's **Windows server mode**, which requires running the
  installer as Administrator.
- **An AI provider:** any OpenAI-compatible endpoint (DeepSeek, OpenAI, OpenRouter,
  Groq, a custom gateway) or a local model server such as Ollama or LM Studio. You
  supply the base URL, model name and, if needed, your own API key. Nothing is shared.
- **Optional:** Home Assistant URL + long-lived token; a machine to run an agent
  runner; an Android 12+ phone and/or a Wear OS 3+ watch.

Not included: iOS, macOS, Apple Watch, or a hosted cloud service.

## Install

### Windows PC or Windows server

1. Download `Jarvis-Setup-<version>.exe` from the release page.
2. Run it. Choose the install folder, the profile (**PC** or **Windows server mode**) and
   optional components:
   - **Desktop HUD (this PC)** — tray icon, global hotkey and native window.
   - **Mobile add-on (Android)** — includes the phone APK.
   - **Watch add-on (Wear OS)** — includes the watch APK; requires the phone app.
   - **Start JARVIS automatically** — sign-in startup for a PC; a boot task for server mode.
3. The setup wizard opens in your browser. You can also use the **JARVIS HUD** shortcut.

Your data (settings, memory, conversations, API keys) lives in `<install folder>\data`.
Updates keep that folder. See [Installing on Windows](docs/INSTALL-WINDOWS.md).

**No installer?** `Jarvis-Portable-<version>.zip` contains the same payload plus
launchers; extract it anywhere and run `Start-Jarvis.cmd`. It has no shortcuts, startup or
uninstaller. See [Portable Windows ZIP](docs/PORTABLE.md).

### Linux server

1. Download `jarvis-server-<version>.zip` and unzip it.
2. Run `sudo bash install.sh` (the ZIP does not preserve Unix execute bits). It asks
   where to install, where to keep data, the port, native systemd or Docker, and whether
   to include the phone/watch add-ons.
3. Open the setup URL with the setup code printed by the installer.

The server hub listens on port 8099 by default. See
[Installing on a server](docs/INSTALL-SERVER.md).

## First-run setup

The setup wizard walks through:

1. Your name, the assistant's name, timezone and locale.
2. **Your AI provider** — base URL, model and key, with a connection test.
3. **Voice (optional)** — your own STT/TTS endpoints; voice can stay off.
4. **Home Assistant (optional)** — URL and long-lived token. Read-only by default.
5. **Agent runners (optional)** — enable the task queue and generate a runner token/URL.
6. **Add-ons** — enable the phone/watch packages present in your install.
7. **Network and updates** — whether other devices may reach the hub, the address phones
   should use, and the GitHub repository for update checks.

After finishing, keep the access token and pairing QR codes private. See
[Setup and configuration](docs/SETUP.md).

## AI models and services

JARVIS does not ship or proxy with anyone else's keys. Chat works with any
OpenAI-compatible API root; local Ollama and LM Studio are first-class presets. Voice is
optional and uses your own OpenAI-compatible STT/TTS endpoints. Home Assistant is
optional and can be read-only; controls are restricted to a safe set (lights, switches,
fans, covers, climate, media, scenes, etc.) and actions requested by the assistant are
approval-gated. See [AI providers](docs/AI-PROVIDERS.md) and
[Home Assistant](docs/HOME-ASSISTANT.md).

## Mobile and watch

Select the add-ons in the installer, then use **HUD → Add-ons** to scan the download QR
and the one-time pairing QR. The phone app stores the hub URL and token in its private
preferences — no credential is compiled into the APK. The watch talks to the phone over
Wear OS Data Layer; both APKs must be signed with the same community certificate. See
[Phone and watch](docs/MOBILE-WATCH.md).

The mobile and watch packages in this test build are compiled and statically verified
but have **not** been exercised on physical hardware or an emulator by the build process.
Use the manual hub URL/token settings if a QR pairing link does not open the app.

## Agent runners

Agent work is optional. Setup can enable the queue and generate a runner token and
endpoint. A runner can live on any machine that can reach the hub. The included DSH
runner uses that machine's own DSH installation and model configuration. Other
implementations can follow the polling protocol. See [Agents](docs/AGENT-RUNNERS.md),
[the external runner protocol](runners/EXTERNAL-RUNNER-PROTOCOL.md) and
[runners](runners/README.md).

## Updates

- **HUD:** **Check for updates** compares the hub version with the latest GitHub release.
  On an installed Windows build it can download the release installer, verify it against
  `SHA256SUMS.txt`, and run the installer. Data is preserved.
- **Windows manual:** download and run a newer `Jarvis-Setup-<version>.exe`; it detects
  the existing install and preserves components and data.
- **Server:** **HUD → Check for updates** shows the release; download the new
  `jarvis-server-<version>.zip`, unzip it, and run `sudo bash install.sh --update`. Data
  is preserved. Docker installs are rebuilt with `docker compose up -d --build`.
- **Android:** the hub serves `/update/android.json` and the APK, so the phone can
  self-update from its configured hub. The watch app has no self-updater in this build.

See [Updates and rollback](docs/UPDATES.md). The update repository must be public for
the unauthenticated update check to work; the release must include a **GitHub Release**
(tag `vX.Y.Z`) with the expected assets. Details are in
[Release and GitHub](docs/GITHUB-RELEASE.md).

## Security and privacy

- No telemetry, analytics, trackers, third-party CDNs or bundled keys.
- Your data stays in `<install>/data` (or the Linux data folder you choose). It is not
  uploaded except to the AI/services you explicitly configure.
- Hub access requires a 64-hex token. Setup requires a one-time code from a remote device.
- Chat-requested Home Assistant actions need human approval in the HUD or phone.
- The hub binds to localhost by default on a PC; server mode and phone add-ons bind to
  the network and need the firewall/VPN/TLS arrangements you consider appropriate.

Read [Security and privacy](docs/SECURITY-PRIVACY.md) before exposing the hub to a
network. This build is not a hardened multi-tenant service.

## Documentation

- [Windows install](docs/INSTALL-WINDOWS.md)
- [Portable Windows ZIP](docs/PORTABLE.md)
- [Server install](docs/INSTALL-SERVER.md)
- [Setup and configuration](docs/SETUP.md)
- [AI providers](docs/AI-PROVIDERS.md)
- [Home Assistant](docs/HOME-ASSISTANT.md)
- [Phone and watch](docs/MOBILE-WATCH.md)
- [Agents and runners](docs/AGENT-RUNNERS.md)
- [Maintaining and releasing](docs/MAINTAINING.md)
- [Updates and rollback](docs/UPDATES.md)
- [Security and privacy](docs/SECURITY-PRIVACY.md)
- [Troubleshooting](docs/TROUBLESHOOTING.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Release and GitHub workflow](docs/GITHUB-RELEASE.md)
- [Verification and audit](docs/AUDIT.md)
- [Manual acceptance checklist](docs/MANUAL-TEST.md)
- [API contract](docs/API-CONTRACT.md)

## Known limits (test build)

- The Windows PC and elevated server-mode installers, boot task, setup/chat, desktop HUD
  window, uninstall, and Linux native/Docker installs were exercised on clean KVM VMs on
  2026-12-17. Still requiring human acceptance: physical phone/watch pairing and relay,
  desktop tray/hotkey behavior, the interactive installer pages, real DSH execution, a
  LAN server on a Private/Domain network, and a real public GitHub release/update.
  Details in [docs/AUDIT.md](docs/AUDIT.md).
- The Windows installer is **unsigned** in this test build. SmartScreen may warn.
- The Android/Wear APKs are signed with a new community debug key (not the owner's key).
  Updates must be signed with the same key. Watch sideloading needs ADB or an internal
  testing track.
- Home Assistant support is HTTP read + a narrow set of reversible service calls. It is
  not a replacement for your existing HA automations.
- Agent runners can execute code under the runner account. Treat runner tokens and the
  machines they run on as trusted infrastructure, not as a sandbox.
- DSH is not installed by this project. The DSH runner is optional and uses your DSH
  profile/models.
- Native systemd install/update and Docker Compose install/uninstall were exercised on a
  clean Debian 13 VM; the GitHub `update.sh` apply path and boot persistence still need a
  test on your server (see [docs/AUDIT.md](docs/AUDIT.md)).

## Licence

MIT — see [LICENSE](LICENSE). Third-party components remain under their own licences —
see [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
