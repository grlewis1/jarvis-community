# Setup and configuration

The setup wizard runs in your browser. Windows opens it automatically after install; on a
server use the URL/code printed by the installer. It is available at
`http://<hub>:8099/setup` until the hub is configured. After that, `/setup` redirects to
the HUD and changes are made in **Settings**.

## First-run wizard

### 1. Profile

- **Assistant name** — what JARVIS calls itself. Default `Jarvis`.
- **Your name** — optional; used in the system prompt. Leave blank if you prefer.
- **Timezone** — IANA name such as `Europe/London`; used for the date/time context.
- **Locale** — used for date/number formatting.

### 2. AI provider (required)

JARVIS does not include or share model credentials. Enter an OpenAI-compatible API root,
model name and (if the endpoint needs one) your own API key. Presets fill in common
providers, but you can choose **Custom** for any OpenAI-compatible server.

Examples:

| Provider | Base URL | Model | Key |
|---|---|---|---|
| DeepSeek | `https://api.deepseek.com/v1` | `deepseek-chat` | your key |
| OpenAI | `https://api.openai.com/v1` | your chosen model | your key |
| OpenRouter | `https://openrouter.ai/api/v1` | a model you have access to | your key |
| Groq | `https://api.groq.com/openai/v1` | a supported model | your key |
| Ollama | `http://127.0.0.1:11434/v1` | a pulled model | usually none |
| LM Studio | `http://127.0.0.1:1234/v1` | a loaded model | usually none |
| llama.cpp / vLLM | your server's `/v1` root | your model id | optional |

Press **Test connection**. It sends a short completion and reports the model and latency.
A failed test does not reveal your key. You can complete the wizard with a provider you
will finish configuring later, but chat will not work until it is valid. See
[AI providers](AI-PROVIDERS.md).

### 3. Voice (optional)

Voice is off by default. If you want server-side speech:

- **STT** — an OpenAI-compatible `/audio/transcriptions` endpoint (base URL ending in
  `/v1`, model name, optional key).
- **TTS** — an OpenAI-compatible `/audio/speech` endpoint (base URL, model, voice name,
  optional key). WAV is requested by default so the phone/watch client can play it.

This is separate from the browser's own speech support. You can leave both blank and use
typing; the phone/watch voice buttons disable themselves when the hub has no voice
provider. See [AI providers](AI-PROVIDERS.md#voice).

### 4. Home Assistant (optional)

- **Enable Home Assistant** — off by default.
- **URL** — e.g. `http://homeassistant.local:8123` or an HTTPS URL.
- **Long-lived access token** — create one in Home Assistant under your user profile
  → Security → Long-lived access tokens. Use a token for this hub, not an owner's token.
- **Allow control** — off by default. Read-only is always safe. If you turn it on,
  ordinary reversible services (lights, switches, fans, covers, climate, media, scenes,
  humidifiers, vacuum, input_boolean) are allowed. Locks, alarms, cameras, scripts,
  shell commands, notifications and automation edits are never exposed.
- Actions requested by the assistant from chat are **approval-gated**: they appear as
  a card in the HUD and a notification with Approve/Decline on the phone. Direct buttons
  in the HUD's Home panel are only shown when control is enabled.

See [Home Assistant](HOME-ASSISTANT.md).

### 5. Agent runners (optional)

Enable to create the agent task queue. The hub generates a **runner token** and shows
the endpoint. Copy both into a runner on any machine that can reach the hub. The DSH
runner is included; any other runner that follows
[the protocol](../runners/EXTERNAL-RUNNER-PROTOCOL.md) can connect. Runners execute code
under their own account — only connect machines you trust. See [Agents](AGENT-RUNNERS.md).

### 6. Add-ons

Enable the packages that were staged by the installer. **Mobile** makes the Android
download/pairing available. **Watch** requires Mobile. If you selected Mobile or Watch in
the installer, the setup wizard usually has them enabled already. Changing these boxes
does not install an app on a device; it enables the download and pairing UI. See
[Phone and watch](MOBILE-WATCH.md).

### 7. Network and updates

- **Allow phones/other devices on my network** — makes the hub bind to `0.0.0.0`. For a
  normal PC install this is off; for server mode/selected add-ons the installer starts
  the hub on all interfaces.
- **Hub address for phones** — optional. Set the URL that phones should use (for example
  `http://192.168.1.20:8099` or a VPN/TLS address). If blank, the hub uses an available
  LAN address; set it if you have multiple interfaces or a reverse proxy.
- **Update repository** — `owner/repo` of the GitHub repository whose *Releases* carry
  the installer/archive. Needed for **Check for updates**. Leave blank to disable checks
  or add it later in Settings. It must be public for the unauthenticated check to work.

Finish and save. The wizard returns the hub access token, runner token (if enabled) and
add-on links. After setup, your current browser session is signed in.

## Signing in and tokens

- The **hub access token** (64 hex chars) is the main credential for the web login,
  desktop client and API. It is stored in the data folder and is shown/managed in
  **Settings → Security**.
- The **runner token** is a separate credential allowed only on the agent runner
  endpoints. It cannot read settings or change the hub.
- **Rotate** a token if it is lost or exposed. Rotating the hub token signs out existing
  web sessions and paired clients; pair them again. Rotating the runner token disconnects
  running runners until you update their config.
- The phone stores its token in private app preferences; the desktop stores its token in
  Windows Credential Manager. Neither is compiled into the binaries.

## Settings after setup

The HUD's **Settings** panel covers:

- **Profile** — name, timezone, locale.
- **AI provider** — change the endpoint/model/key and test. Leaving the key blank keeps
  the existing saved key; use the explicit clear option to remove it.
- **Voice** — enable/disable and set STT/TTS endpoints.
- **Home Assistant** — URL, token, read-only/control, connection test.
- **Agents** — enable, see runner token/endpoint, rotate runner token.
- **Add-ons** — enable mobile/watch, download links, pairing QRs, device token.
- **Network** — bind local/LAN and set the public/phone address. A change here tells the
  running hub to rebind shortly; if you change the port, reconnect using the new port.
- **Updates** — update repository, enabled switch, **Check for updates**.
- **Memory** — review/delete facts the assistant saved.
- **Security** — show/copy/rotate the hub token, sign out.

## Where your data lives

Everything private is in the **data folder** chosen at install (Windows:
`<install>\data`; Linux: your data folder, default `/var/lib/jarvis`):

- `config.json` — settings and your API/HA tokens (created after setup; keep it private);
- `conversations.json`, `memory.json` — chat history and saved facts;
- `tasks.json`, `proposals.json`, `notifications.json` — agent queue and approvals;
- `hub.log`, `audit.jsonl` — operational log and action history;
- `addons/` — optional APK copies, if installed there;
- `setup-code.txt` — only until setup completes;
- `updates/` — downloaded update installers (Windows), if you used the updater.

The data folder is **not encrypted by this test build**. Protect it like any other
credential store: use disk encryption, OS file permissions and backups you control.
Back up the data folder before major changes. Do not post `config.json` or logs publicly;
they can contain tokens and conversation content.

## Resetting configuration

- To change a setting, use the HUD.
- To start from scratch: stop the hub, move `<data>/config.json` aside (this keeps old
  data but forgets setup), then restart. The hub creates a new setup code. Delete
  `data` entirely if you want a clean slate; that is irreversible.
- The uninstaller can remove data when asked; by default it keeps it.

See [Security and privacy](SECURITY-PRIVACY.md) and [Troubleshooting](TROUBLESHOOTING.md).
