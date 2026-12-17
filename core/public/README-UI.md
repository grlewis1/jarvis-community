# J.A.R.V.I.S. Community Edition — web UI

Hand-written, offline-first frontend for the community hub: first-run setup, token
sign-in, and the HUD shell (Chat, Home, Agents, Add-ons, Settings). No framework,
no build step, no CDN, no external fonts or images. Every script, stylesheet and
icon is served from this folder, and the only network calls are same-origin
requests to the hub that served the page (plus links a user explicitly opens, such
as the GitHub release page).

## Files

| File | Purpose |
| --- | --- |
| `setup.html`, `setup.css`, `setup.js` | Eight-step first-run wizard: Profile → AI provider → Voice → Home Assistant → Agents → Add-ons & network → Updates → Review/Finish. Includes setup-code gate, provider/voice/HA tests, review/edit, and the finish screen with hub URL, tokens, add-on links and QR. |
| `login.html`, `login.css` | Token sign-in. The small login script is inline in `login.html` (no `login.js` in the agreed file scope). |
| `index.html`, `styles.css`, `app.js` | App shell: sticky header with connection status and "Check for updates", tabs, update banner, chat, Home, Agents, Add-ons, Settings, confirm dialog and toasts. |
| `vendor/qrcode.js` | qrcode-generator 1.4.4 by Kazuhiko Arase (MIT), vendored locally. Only `qrcode(0, 'M')`, `addData(..., 'Byte')`, `make()` and `createSvgTag()` are used. QR codes are rendered as inline SVG, so they stay sharp at any size. No QR network call is made. |
| `vendor/qrcode.LICENSE.txt` | Upstream MIT licence text for qrcode-generator. |
| `README-UI.md` | This file. |

`favicon` is an inline `data:` SVG in each page, so no extra file is required.

## Browser/runtime assumptions

- Modern evergreen browser: ES2020, `fetch`, streams (`ReadableStream` + `TextDecoder`), `AbortController`, `<dialog>`, `Intl`, `crypto.randomUUID` (with a fallback), `100dvh`, CSS `backdrop-filter`.
- Session auth is the HttpOnly `jarvis_session` cookie set by `POST /api/login` / setup completion. The UI never stores the hub token in localStorage or sessionStorage.
- Local browser storage is used only for: this browser's chat transcript and web session id (`jarvis.community.chat.v1`), and the update banner dismissal for the current tab session.
- The server's CSP (`script-src 'self' 'unsafe-inline'`, `style-src 'self' 'unsafe-inline'`, `img-src 'self' data:`, `connect-src 'self'`) is compatible: no inline event handlers, no remote code, no external fonts.

## How the UI talks to the hub

**Setup** (`setup.js`)
- Auth: `X-Setup-Code` from `?code=`, persisted in `sessionStorage` and kept in the URL while the hub is unconfigured. Loopback setups work without a code. If the state call returns 403 without a code, a setup-code gate is shown; wrong codes show the friendly retry message and can be re-entered. Already-configured hubs redirect/show an "Open J.A.R.V.I.S." state.
- `GET /api/setup/state`: uses `defaults`, `presets`, parent-top-level `detectedTimezone`, `detectedLocale`, `network` (`host`, `port`, `lanUrls`, `activeLanUrls`, `localUrl`) and `install` (`version`, `platform`, `mode`, `hasAndroid`, `hasWatch`).
- `POST /api/setup/test-provider`, `/test-home`, `/test-voice`: explicit Test buttons; results use safe server messages and never echo entered keys.
- `POST /api/setup/complete`: sends `profile`, `provider`, `voice`, `homeAssistant`, `agent`, `addons`, `updates`, `network`. On success shows `token`, `runnerToken`, `hubUrl`, `addons` links; "Open J.A.R.V.I.S." points at `hubUrl`. A QR of `hubUrl` is shown only when that URL is reachable from another device (non-loopback).
- Network step: "Allow phones and other devices on my network" maps to `network.host` `0.0.0.0` vs `127.0.0.1`. It defaults to on when an add-on is selected (the state default selects Android), and stays on if the hub was already LAN-bound or the page itself was opened from a non-loopback address. Detected LAN URLs are offered as suggestions while the toggle is on; `publicUrl` remains optional.

**App** (`app.js`)
- Boot: `GET /api/health`, then `GET /api/settings`. 401 → `/login`; `configured:false` → `/setup`. A network failure shows a retry screen.
- Header: connection pill (online / unreachable / checking) from API outcomes plus a 20 s health poll; "Check for updates" button; assistant name is used in chat.
- Chat: `POST /v1/chat/completions` with `stream: true`, `session`, `model` and the **full visible conversation** in `messages` (roles `user`/`assistant` only). A stable random `web-<uuid>` session is stored per chat; "New chat" generates a new session and clears this browser's transcript, so hub-side phone/other-session history is not mixed in. SSE parsing reads `choices[0].delta.content` chunks and the final `data: {"jarvis":{...}}` record; a non-streaming JSON response is accepted as a fallback. Stop uses `AbortController`. `jarvis.model`, `timing.totalMs` and `jarvis.tools` objects `{name, ok, summary}` are shown as subtle chips. History is browser-local only; there is no server-history import.
- Approvals: polled from `GET /api/approvals` every 5 s (proposals, and tasks if the hub returns any), plus manual refresh. Accept/decline call `POST /api/proposal/:id/accept|decline` or `POST /api/task/:id/approve|decline`. Accepting a Home Assistant proposal triggers a Home refresh. The notification SSE stream is deliberately not consumed; polling keeps the approval cards and the Chat tab badge current.
- Home: `GET /api/home`; entity filter; connection/entities/control stat cards; direct actions call `POST /api/home/service` with only `{domain, service, entity_id}` and only when direct control is allowed. Actions are offered only for the domains/services in the hub's allow-list (lights, switches, fans, covers, climate, media players, scenes, humidifiers, vacuum, input booleans); locks, alarms, cameras, scripts, shell commands, automations and unknown domains are display-only. The hub's 5 s `/api/home` cache is handled by applying the just-saved `enabled`/`allowControl` values for six seconds after saving Home Assistant settings, then re-fetching from the hub, so control buttons disappear immediately when control is turned off.
- Agents: `GET /api/tasks?limit=50` and `GET /api/agent/status` every 6 s while open; `POST /api/tasks` sends only `{text}`; `POST /api/task/:id/cancel`. Runner URL (`<hubBase>/api/agent/tasks`) and runner token are shown masked with reveal/copy. If agent runners are disabled, queueing is disabled with a pointer to Settings. Status labels cover `queued`, `running`, `done`, `failed`, `cancelled` and show activity/result/error when present.
- Add-ons: download cards for Android (`/addons/download/Jarvis-Android.apk`) and Wear OS (`/addons/download/Jarvis-Wear.apk`) are enabled only when `settings.system.hasAndroid` / `hasWatch` are true. The add-ons page URL is `<settings.pairing.hubUrl>/addons` and gets a QR. Pairing calls `POST /api/pairing/new`, renders a QR of `pairUrl` (the `jarvis://pair?url=…&code=…` deep link), shows the one-time code and a 5-minute countdown; the manual-pairing block shows the hub URL and points to the masked token in Settings → Security.
- Updates: `GET /api/update/check` on boot and `?refresh=1` from the header button / Settings. A banner appears when `updateAvailable`; release notes render as sanitised markdown; the release link opens only `https` URLs. `POST /api/update/install` is offered only when `installable === true` and only after a confirmation dialog. Otherwise the banner links to the release for manual installation. `ok:false` responses show `reason` and a link to Settings → Updates (manual checks) instead of an error state. Dismissal is remembered per browser tab session.
- Settings: `GET /api/settings`; each section saves with `PUT /api/settings` (partial payload). Test buttons use `POST /api/settings/test-provider|test-home|test-voice`. Provider/HA changes take effect immediately on the hub. Secret fields: blank means keep, a typed value replaces, and a "Remove the saved…" checkbox sends `null`. Provider preset changes never carry a secret to the new endpoint: saving after changing preset with no new key sends `apiKey: null`; switching back before saving keeps the old key. Rotating the hub token (`POST /api/settings/rotate-token`) uses a confirmation and relies on the hub's refreshed session cookie; rotating the runner token (`POST /api/settings/rotate-runner-token`) updates both token displays and tells you runners using the old token must be reconfigured. Sign-out calls `POST /api/logout`.
- Settings includes a Network section (bind host via the LAN toggle, optional public URL with detected suggestions, and an advanced port field). Saves that change host/port are confirmed when needed and, if the hub reports `restartingNetwork`, the UI shows the new address with an "Open new address" link; it does not auto-redirect, because a port/host change loses this page's connection and cookies may not carry to a different host. Settings → Security shows the hub token (masked, copy/reveal), sign-out, version/platform/install mode and add-on package presence. `installDir`/`dataDir` are deliberately not displayed.

## UI decisions where the contract is silent or the backend is narrower

- **Agents task fields:** the form sends only `text`. The live `/api/tasks` accepts only `text`, and this edition has no local runner, so no runner/session/folder controls are exposed. `/api/tasks` returning 403 for disabled agents is prevented by disabling the Queue button with an explanation.
- **Approval tasks:** `/api/approvals` currently always returns `tasks: []`; the UI still handles task entries if they appear, via `/api/task/:id/approve|decline`.
- **Updates without a repo:** enabling updates with an empty `repo` is allowed with an inline warning; "Check for updates" then explains that the channel is not configured. This mirrors the hub's behaviour rather than blocking setup.
- **Voice validation:** when voice is enabled, the UI requires STT and TTS base URLs and models (the hub only requires the models); skipping voice or turning it off is always allowed. Voice is configured and tested here, but the app shell does not record or play audio, and no browser `SpeechRecognition` is used (Chrome's implementation can call an external service, which conflicts with the offline-first goal). Server `/api/stt` and `/api/tts` remain available to other clients.
- **Provider presets in Settings:** `/api/setup/state` is only available while unconfigured, so Settings carries the known preset list from the contract locally. An unrecognised saved preset is kept as an extra option rather than being overwritten.
- **Provider key requirement:** setup requires an API key for presets marked `needsKey`; Settings allows a blank value when a key is already saved. Local/custom presets leave the key optional.
- **Home control:** only service/entity combinations the hub's allow-list accepts are offered; everything else is view-only. The UI never sends extra `data` payloads.
- **Chat history:** only this browser's transcript is kept; there is no attempt to read `/api/conversation` or `/api/notifications`. "New chat" leaves the old hub session stored but no longer mixes it into the new chat.
- **Setup add-on selection:** toggles reflect the hub's `addons.mobile` / `addons.watch` defaults. Presence badges and download links are driven by the actual APK flags; selecting an add-on whose APK is absent is saved but clearly marked, and no download link is shown.
- **QR placement:** setup finish QR encodes the hub URL only when it is not loopback; Add-ons gets the pairing QR (`pairUrl`) and the add-ons page QR (`<hubUrl>/addons`). The vendored library needs no network access.
- **Theme/accessibility:** dark "arc reactor" theme with system fonts; skip links; visible focus states; labelled forms with inline errors and `aria-invalid`; `aria-live` status/alert regions; roving-tabindex arrow-key navigation for top tabs and settings tabs; native `<dialog>` confirmations (Esc/cancel-safe); reduced-motion support in all three stylesheets; responsive down to small phones. No external fonts, CDNs or trackers.

## Validation performed

- `node --check` on `app.js`, `setup.js` and `vendor/qrcode.js` (plus the inline login script was executed under jsdom).
- CSS parsed cleanly with `postcss` (all three stylesheets); HTML id/`label for`/`aria-*` reference checks and duplicate-id checks for all three pages.
- Real hub + mock upstream, driven through jsdom (temporary harness, not shipped): full setup wizard (validation, provider/voice/HA tests, skip voice, LAN defaults/suggestions, review, finish, tokens/hub URL/add-ons/QR), app boot, chat SSE streaming + metadata + localStorage session, New chat confirmation, approval card accept → Home Assistant service call, Home entities + direct control, read-only switch after saving HA settings, Agents queue/create/cancel and runner token info, Add-ons downloads + add-ons page QR + pairing QR/countdown, update banner + install confirmation (cancelled), Settings hydration, profile save, provider/voice/HA/add-on saves, provider test, runner-token rotation, Security/Network/Updates views, and login wrong-token/right-token flows. All checks passed with no page script errors.
- Non-loopback setup-code gate tested with a LAN-bound server: no-code/wrong-code 403s, gate rendering, wrong-code retry, correct-code unlock, code kept in URL. Static assets (`/app.js`, `/setup.js`, CSS, QR library/licence, `/addons`) return 200 with expected content types. No external `src`/`href` assets in the setup page.

Not covered: a real browser visual/pixel pass (no browser was available in this environment), network-binding changes that require navigating to a new origin, and actual Windows installer launch from `/api/update/install` (confirmation was verified, the destructive call was deliberately not made). The setup gate flow and all JS flows were verified under jsdom, which is not a layout engine; the HTML/CSS should still get a quick look in a desktop and phone browser before release.

## Files outside this folder

No backend, mobile, desktop or owner files were edited for this UI. Backend integration was exercised through the existing server and its existing routes only.
