# Architecture

## Why a new core?

The project owner's original JARVIS is a large, owner-specific home-cortex hub (thousands
of lines tied to their LAN, Home Assistant entities, cameras, Unraid, model gateway and
workflows) plus Android, Wear OS and Windows clients. It is not a portable product:
personal values are compiled into the mobile apps, embedded in installers and spread
through docs/config. Rather than scrub that monolith, the community edition is a **new
small core** with its own web HUD and clean client builds. The owner's instance remains
untouched as a reference.

## Components

```text
Phone (Android) ──┐
Watch (Wear OS) ──┴─ via phone relay ──┐
Windows desktop HUD (Tauri thin client) ──┐
Browser HUD / setup wizard ──────────────┴── HTTP(S) ── JARVIS Hub (Node)
                                                        │  ├─ local data folder
                                                        │  ├─ user's AI provider
                                                        │  ├─ optional Home Assistant
                                                        │  ├─ optional STT/TTS
                                                        │  └─ optional agent runner(s)
```

### Hub (`core/`)

A dependency-free Node 22+ HTTP server. It serves:

- the setup wizard, login and HUD static files;
- the OpenAI-compatible chat endpoint used by the HUD/phone/watch;
- settings, pairing, add-on download/update, notifications (SSE), approvals and tasks;
- optional Home Assistant REST access;
- update check/download/install endpoints;
- compatibility routes for the Android app.

Modules:

| File | Responsibility |
|---|---|
| `server.mjs` | HTTP routing, auth, setup, SSE, update endpoints, static serving |
| `lib/config.mjs` | data/config model, setup and settings validation, add-on detection, paths |
| `lib/providers.mjs` | OpenAI-compatible chat, STT, TTS, provider tests |
| `lib/chat.mjs` | system prompt, bounded tool loop, memory, chat history persistence |
| `lib/home.mjs` | Home Assistant REST, allowlisted services, entity reads |
| `lib/approvals.mjs` | approval proposals and execution/notification |
| `lib/store.mjs` | local JSON stores, notifications, tasks, proposals, memory, audit |
| `lib/update.mjs` | GitHub release check, checksum-verified download, installer launch |
| `lib/util.mjs` | filesystem/JSON helpers, tokens, redaction, formatting |

There are no npm dependencies in the core to audit. The browser resolves no external
assets. The only subprocesses are the Windows updater/installer helpers; the hub itself
does not run agent code.

### Data model

All private state is in the chosen data folder. `config.json` is the single settings
document (provider, Home Assistant, voice, tokens, network, add-ons, updates). Runtime
stores are JSON files and `audit.jsonl`. The hub is intentionally single-process; JSON
writes are atomic (temp+rename), and a lock-free single process means no external
database is needed for a single-owner test build. Do not share a data folder between two
running hubs.

Network configuration is persisted in `config.json`. The installer/launcher supplies the
first-run bind address from the selected profile/add-ons; once config exists, it wins.
Changing host/port from Settings rebinds the HTTP server shortly after responding.

### Auth

A 64-hex hub token authenticates API requests (Bearer) and browser sessions (HttpOnly
cookie derived from an HMAC of the token). Setup is gated by loopback or a one-time
setup code until complete. A separate runner token scopes agent APIs. Pairing uses
single-use, expiring codes exchanged for the hub token.

### Chat and tools

Each chat request drops client system messages, builds a system prompt from profile,
memory, Home Assistant/agent availability and current time, and uses bounded recent
history. The provider is called with OpenAI-style tools. Tool calls are executed locally
with a bounded loop:

- `remember_fact` / `forget_fact` → local memory;
- Home Assistant read tools → REST states (read-only, cached briefly);
- `home_call_service` → creates an approval; it does not execute;
- `delegate_to_agent` → queues a task.

Approved Home Assistant services execute through the same allowlist. The final answer is
persisted and returned; streaming clients receive SSE chunks plus a final `jarvis`
metadata object. The hub currently generates via non-streaming provider calls and then
streams to the client (tool reliability over provider-token latency).

### Phone/watch compatibility

The Android app expects OpenAI chat, notifications SSE, approvals, tasks/progress,
voice endpoints and several read-only status routes. The core preserves these shapes and
replaces owner-specific panels with honest empty data. The app was updated to read all
hub config from runtime prefs, and the watch continues to talk only through the phone
via Wear OS Data Layer. Both APKs share app id `dev.jarvis.terminal` and the community
signing certificate.

### Desktop client

The Windows HUD is the existing Tauri thin-client design, sanitized: clean identifier,
local default hub URL, Credential Manager token, no owner secrets/URLs/updater/cert. It
loads the hub's HUD in WebView2 and adds tray/hotkey/single-instance/native window
behaviour. The combined installer supplies a local launcher that passes the local hub URL
and a one-run token through documented environment overrides.

## Install and update

- **Windows:** NSIS installer bundles the hub, Node runtime, docs, optional desktop exe
  and add-on APKs, creates shortcuts and a sign-in/boot startup entry, opens setup, and
  can be run silently for updates. Data stays under `<install>\data`.
- **Server:** `install.sh` sets up a systemd user/service or Docker Compose with chosen
  install/data folders and add-ons. `install.sh --update` swaps code and keeps data.
- **Update checks:** the hub asks GitHub for the latest release, compares semver, shows
  release notes/links. Windows installed builds can download and checksum-verify the
  installer and launch it; Linux shows a release link and documents `update.sh` /
  `install.sh --update`.
- **Mobile:** the hub serves its add-on payload at `/update/android.json`; the phone can
  self-update. Watch updates are manual.

## What is intentionally absent

Owner-specific features from the original hub — Unraid/Docker container control, cameras,
Frigate, media/music, mail, calendars, weather/news, MQTT, Home Assistant auto-heal/power,
MQTT mirroring, Echo/Alexa, background watchers, automatic repairs, large-scale ops
memory — are not part of this edition. Agent work is delegated to a runner, not built
into the hub. This keeps the shipped surface and privacy audit tractable.

## Extending

- **Providers:** add another adapter in `lib/providers.mjs` while preserving the
  `chatCompletion` contract and the OpenAI wire endpoints.
- **Home Assistant:** extend the allowlist in `lib/home.mjs` deliberately; keep approval
  gating for model/agent writes.
- **Views:** the HUD is a static app with no build step; add to `core/public/`.
- **Runners:** implement the protocol in `runners/EXTERNAL-RUNNER-PROTOCOL.md`; no hub
  code changes needed if you poll/claim/note/result.
