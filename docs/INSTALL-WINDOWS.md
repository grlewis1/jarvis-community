# Installing on Windows

The Windows package is a single installer, `Jarvis-Setup-<version>.exe`. It installs the
hub, its Node runtime, the web HUD, documentation and (optionally) the Windows desktop
HUD and mobile/watch packages. You can install for your user without Administrator
rights; **Windows server mode requires Administrator**.

> The test build is unsigned. Windows SmartScreen may show "Windows protected your PC".
> Choose **More info → Run anyway**, or run the installer from a terminal if you prefer.
> Do not install a copy from someone you do not trust.

## Before you start

- Windows 10/11 x64.
- A folder you can write to. The default is `%LOCALAPPDATA%\Programs\JARVIS Community`.
- Decide whether this is:
  - a **PC**: JARVIS runs at your sign-in and is normally reachable only from this PC;
  - a **server**: JARVIS runs as a boot task for other devices on your network. Requires
    Administrator. You can still open the HUD locally.
- If you want the phone/watch add-ons, choose them in the installer. You will install
  the apps on your devices later from the hub's Add-ons page.

## Install steps

1. Run `Jarvis-Setup-<version>.exe`.
2. Read the welcome page. Your existing JARVIS is not touched.
3. **Choose the install folder.** The folder holds the program and a `data` subfolder
   containing your settings, memory, conversations and API keys. That data folder is
   what later updates preserve.
4. On the **components** page choose:
   - **JARVIS core (required)** — cannot be deselected.
   - **Desktop HUD (this PC)** — recommended for a PC. The desktop app is a thin client
     that opens the hub. It requires WebView2 (normally included with Windows 11 and
     most Windows 10 systems).
   - **Windows server mode** — start on boot and listen for other devices. Requires
     running the installer elevated.
   - **Mobile add-on (Android)** — stages the phone APK in `<install>\addons`.
   - **Watch add-on (Wear OS)** — stages the watch APK and also the phone APK it needs.
   - **Start JARVIS automatically** — sign-in startup for a PC, boot task for server mode.
5. Click **Install**. If you selected server mode, Windows will refuse if the installer
   is not elevated. Close it, right-click the installer and choose **Run as
   administrator**, then try again.
6. The **JARVIS setup wizard** should open in your browser at
   `http://127.0.0.1:8099/setup`. If it does not, use **JARVIS HUD** in the Start menu
   (the shortcut starts the hub if necessary).
7. Complete the wizard with your own AI provider, optional Home Assistant and optional
   agent runner. See [Setup](SETUP.md).

The hub port is **8099**. If something else is already using 8099, the hub cannot start.
Check `data\hub.log`; stop the other program or use the server/Linux installer with
`--port` if you need a different port. The PC installer currently assumes 8099.

## Shortcuts

Under **Start menu → JARVIS Community**:

- **JARVIS HUD** — opens the HUD in the browser, starting the hub if it is not running.
- **JARVIS Desktop** — only when the desktop HUD is installed. It opens the desktop app
  with the local hub URL and a one-run access token supplied through environment
  variables, so you do not need to paste the token first. If the hub is not set up yet
  this opens the browser setup wizard instead.
- **Start JARVIS** — starts the hub again without opening a browser.
- **Allow phone access (Windows Firewall)** — shown when mobile/watch or server mode is
  installed. On a normal (non-elevated) PC install this is the easy way to add the
  firewall rule for phones: right-click it and **Run as administrator**.
- **Uninstall JARVIS**, **Documentation**.

A **JARVIS HUD** shortcut is also created on the Desktop.

## Network access and phones

- A normal PC install binds the hub to `127.0.0.1` only. Turn on
  **Allow phones/other devices on my network** in the setup wizard or Settings, and
  choose the hub address phones should use, before pairing a phone. The wizard shows
  detected LAN addresses as suggestions.
- Server mode and mobile/watch selections make the first run listen on all interfaces
  (`0.0.0.0`).
- Allow inbound TCP 8099 in Windows Firewall for private/domain networks. The
  **Allow phone access** shortcut runs the helper:
  `Allow-LAN.ps1`, or run it elevated:
  `powershell -ExecutionPolicy Bypass -File "<install>\Allow-LAN.ps1"`.
- On the first LAN-mode start, Windows may also show a **Windows Security** dialog asking
  whether to allow **Node.js JavaScript Runtime** on public/private networks. Allow it only
  for a network you trust, or cancel it and use the **Allow phone access** helper. Until
  one of these is allowed, other devices cannot reach the hub.
- On a PC with a standard user account the installer cannot add the firewall rule by
  itself. Use the shortcut.
- Do not expose port 8099 directly to the public internet. Use a VPN/Tailscale-style
  private network or a TLS reverse proxy if you need access away from home. See
  [Security](SECURITY-PRIVACY.md).

## Setup wizard at a glance

The wizard contains the same steps whether installed for PC or server. It is local to
the hub; you can change most settings later in **Settings**. Key points:

- **AI provider** — the provider is required. You can use an OpenAI-compatible base URL
  and key, or a local endpoint such as Ollama or LM Studio. Nothing is shared with the
  project owner.
- **Home Assistant** — optional. Enter the URL and a long-lived access token. Control is
  off by default. When enabled it is limited to ordinary reversible services; chat
  requests are approval-gated.
- **Agent runners** — optional. Enable them, then copy the generated runner token and
  hub URL into a runner on any machine. See [Agents](AGENT-RUNNERS.md).
- **Add-ons** — enable the phone/watch packages that are present. Download and pairing
  are in the HUD's **Add-ons** panel.
- **Network & updates** — set a GitHub `owner/repo` to enable **Check for updates**.
  Leave it blank to run without update checks.

## Updates

**HUD → Check for updates** compares your version with the latest release in the
configured GitHub repository. On an installed Windows build it can download the new
installer, verify it against `SHA256SUMS.txt`, and run it silently. The installer stops
the hub, replaces the program files, preserves `<install>\data`, preserves your
component choices, and starts again. Your phone app can update itself from the hub once
the new add-on APK is present.

If you prefer to update by hand, run a newer `Jarvis-Setup-<version>.exe`; it detects
the existing install. See [Updates](UPDATES.md).

## Uninstall

Use **Settings → Apps** or **Start menu → JARVIS Community → Uninstall JARVIS**. The
uninstaller:

- stops the hub and removes the startup shortcut or server boot task;
- removes the firewall rule;
- removes program files and shortcuts;
- **keeps** your `data` folder unless you answer **Yes** to the delete-data question.

For server mode, run the uninstaller as Administrator so it can remove the boot task.
Silent uninstall: `Uninstall.exe /S` (keeps data) or `/S /PURGEDATA=1` (deletes data).

## Troubleshooting

- **The setup page does not open** — check `data\hub.log`, confirm nothing else is on
  port 8099, and use **Start JARVIS** then open `http://127.0.0.1:8099/`.
- **"Server mode needs Administrator rights"** — right-click the installer and choose
  **Run as administrator**.
- **The phone cannot connect** — turn on LAN access in Settings/Setup, confirm both
  devices are on the same network and the firewall rule is active; use the hub address
  shown in Add-ons/pairing, not `127.0.0.1`.
- **Desktop HUD shows the access page** — the setup wizard is not complete, or the hub
  is not reachable. Complete setup, then open JARVIS Desktop from the Start menu.
- More in [Troubleshooting](TROUBLESHOOTING.md).
