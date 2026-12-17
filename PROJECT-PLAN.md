# Project plan — JARVIS Community Edition

Updated: 2026-12-17 12:20
Executor: Lead + Agent Team  ·  Human: owner (approves release/publishing)

## Goal

Produce a clean, self-contained, friend-testable JARVIS distribution from a **new** repository. It
installs on a Windows PC or a server, lets each owner configure their own AI providers and
Home Assistant connection, offers optional Android and Wear OS add-ons, supports configurable
external agent runners (including DSH where the owner has it), and provides an in-HUD update check
against GitHub Releases. No owner personal data, secrets, endpoints, signing assets or update
channels may appear in the source, installers, APKs or documentation. The owner's existing JARVIS
stays untouched.

## Non-negotiables

- **Live JARVIS is read-only.** No edits, restarts, configuration changes or releases to the
  existing `jarvis`, `jarvis-hub`, `desktop` or `echo-show-8-jarvis` folders, Home Assistant, or
  Unraid. Work only in `jarvis-community/`; baseline hashes are in `.audit/live-baseline.json`.
- **No owner personal data in fork, artifacts, docs, Git history or APKs.** Fresh history only;
  allowlist source export; exclude runtime data, docs, evidence, tests with owner fixtures,
  credentials, certs, APKs, installers, SIGs, keys.
- **No owner credentials or update/signing identities.** Rebuild clients with blank defaults,
  fresh community keys and a configurable GitHub update repository.
- **BYO AI.** No shared API keys, no owner endpoints, no bundled model weights. Owners configure
  OpenAI-compatible endpoints (DeepSeek/OpenAI/OpenRouter/Groq/Ollama/LM Studio/custom).
- **Add-ons selected at install:** Desktop (PC profile), mobile, watch, Home Assistant; watch
  implies mobile.
- **Mobile = Android, watch = Wear OS only. No iOS, macOS or Apple Watch.**
- **Secure defaults:** hub token required after setup; setup code for remote first-run; localhost
  unless LAN/mobile is chosen; approval-gated Home Assistant writes from chat; no telemetry.
- **Audit after build, before publishing.** Scan source, installer, server archive, APKs and Git
  history. Report unverified items honestly.

## Measured current state (evidence)

- Existing stack is not a single app: Node hub (no package manifest, 98 local imports, owner LAN
  defaults and owner data in its Dockerfile), Tauri Windows HUD, Android 0.8.2, Wear 0.2.3, Home
  Assistant/Echo integration. No Git repository exists for any of them.
- Owner values are compiled into current Android builds (`BuildConfig`) and embedded in old APKs;
  the old desktop installer embeds owner URL/update key/cert metadata. None are reused.
- Baseline manifest: `..\jarvis-community-private-audit\live-baseline.json` (566 files across
  the old hub, mobile and desktop source; private, outside this project).
- New `jarvis-community` project created with `GITHUB-DETAILS.local.env` (owner fills in) and
  `.gitignore`.
- New standalone core implemented in `core/` (v0.1.0): setup tokens, hashed session cookies, hub/
  runner token auth, OpenAI-compatible provider client, chat + bounded tool loop, memory, voice
  STT/TTS via OpenAI-compatible endpoints, optional Home Assistant with read-only default and
  approval-gated writes, notifications/approvals, agent task queue + runner protocol, pairing
  codes, add-on download/update routes, public update check/install API, compatibility routes for
  the Android app, static HUD server. Artifacts: `core/server.mjs`, `core/lib/*.mjs`.
- Integration test: `node core/tests/hub.test.mjs` → **13 subtests pass**, 0 fail (mock upstream;
  no owner services/keys involved). Covers auth boundaries, setup, add-ons, voice, chat streaming,
  HA approval + phone notification action, memory, runner token scope, pairing, update check.
- **Final state (14:35):** UI, Android/Wear APKs, desktop exe, DSH runner, docs, Windows
  installer, server ZIP and portable ZIP are built. Tests: core 13/13, runner 8/8, desktop
  34 pass + 1 ignored + self-test 10/10, UI jsdom 126 + 23 checks, ShellCheck/bash -n
  clean, Android builds/signer verified. Clean KVM VMs verified Windows 11 silent
  install/setup/chat/uninstall, elevated server mode/boot task/reboot, default-path and
  desktop-window checks, and Linux native/Docker install/uninstall plus qwen4 setup/chat/
  memory. Audit: 1,116 files scanned
  (source, APKs, server ZIP, portable ZIP, installer/stage payloads), 0 owner/credential
  findings, 1 suppressed vendor-runtime parser string. Release hashes are in `dist/SHA256SUMS.txt`. Details in
  `docs/AUDIT.md`; private raw test logs are in `jarvis-community-private-audit/vm-tests`.
- Owner baseline after all work: 564 of 566 files unchanged; only volatile logs
  `jarvis\pc-gaming-guard.log` and `jarvis\store-sync.log` changed (background owner tasks).
  No work was performed in the old tree.
- **Remaining unverified:** interactive installer pages, custom non-default path with
  spaces, LAN access from another device on a Private/Domain profile, desktop tray/hotkey/
  sign-out behavior, physical phone/watch pairing, real DSH, automatic update apply,
  code signing. See `docs/AUDIT.md` and `docs/MANUAL-TEST.md`.
- GitHub: public repository `Grlewis1/jarvis-community`, MIT licence, GitHub Pages homepage
  at `https://grlewis1.github.io/jarvis-community/`, Release `v0.1.0` with five files plus
  `SHA256SUMS.txt`. Live `/api/update/check` against the public release returned `ok:true`
  (current/latest 0.1.0). Automatic installer apply remains untested.

## Layout and commands

- Project root: this `jarvis-community` folder (a new repository, separate from the owner's live JARVIS).
- Core start: `node core/server.mjs --data <data-dir> --port <port> --host <host>`
- Core tests: `node core/tests/hub.test.mjs` (run directly under the sandbox; `node --test` child
  spawning is blocked by the environment's named-pipe restriction)
- UI: `core/public/` served by the hub.
- Mobile: `mobile/` Gradle project; outputs to `mobile/dist/`.
- Desktop: `desktop/` Tauri project; outputs to `desktop/src-tauri/target/release/`.
- Installer: `installer/` NSIS script, built with the cached NSIS 3.13; artifacts in `dist/`.
- GitHub details: `GITHUB-DETAILS.local.env` (gitignored).

## Work breakdown

### Phase 0 — Safety baseline (done)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 0.1 | Freeze live Jarvis and hash source | `.audit/live-baseline.json` | hash manifest exists; 566 files | Baseline recorded, no writes outside project |
| 0.2 | Clean project scaffold + details file | `.gitignore`, `GITHUB-DETAILS.local.env` | files exist; secret file ignored | Owner can fill details safely |

### Phase 1 — Clean repo and contract (in progress)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 1.1 | API/auth/update contract | `docs/API-CONTRACT.md` | reviewed against core | Contract matches tested core |
| 1.2 | GitHub details + publishing | `GITHUB-DETAILS.local.env`, `scripts/` | no secrets committed | Owner fills; repo created/pushed only on instruction |
| 1.3 | Fresh Git history | `.git` | `git log` has one clean initial commit | No old history/data imported |

### Phase 2 — Standalone core (done, pending review)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 2.1 | Config, setup, auth, storage | `core/lib/config.mjs`, `store.mjs`, `server.mjs` | integration test | Setup/auth boundaries pass |
| 2.2 | AI providers, chat, tools, memory | `core/lib/providers.mjs`, `chat.mjs` | integration test | Own OpenAI-compatible/Ollama works; supplied system prompts dropped |
| 2.3 | Home Assistant optional + approvals | `core/lib/home.mjs`, `approvals.mjs` | integration test | HA read works; chat writes require approval; blocked domains refused |
| 2.4 | Agent queue + external runner protocol | `core/lib/store.mjs`, `server.mjs` | integration test | Hub token vs runner token scoped; claim/note/result works |
| 2.5 | Voice STT/TTS optional | `core/lib/providers.mjs`, routes | integration test | 503 when off; mock STT/TTS works |
| 2.6 | GitHub update check/download | `core/lib/update.mjs` | integration test + mock GitHub | Update check reports latest; checksum enforced; install gated to Windows install |

### Phase 3 — HUD and setup wizard (in progress, owner: ui-dev)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 3.1 | Setup wizard | `core/public/setup.*` | browser test against core | Non-technical tester completes without editing files |
| 3.2 | Login + app shell | `core/public/login.*`, `index.html`, `app.js`, `styles.css` | browser test | Chat, Home, Agents, Add-ons, Settings, updates work |
| 3.3 | Update banner/check | app UI | mock GitHub check | Shows available version; explicit action |

### Phase 4 — Desktop, Android and Wear (in progress, owners: desktop-scout/mobile-scout)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 4.1 | Tauri HUD sanitised and rebuilt | `desktop/` | build + launch; scan | No owner URL/token/cert/updater; generic settings; exe built |
| 4.2 | Android runtime config/pairing | `mobile/app/` | build + APK scan | No compiled secrets; first-run/settings; pairing deep link |
| 4.3 | Wear community build | `mobile/wear/` | build + APK scan | Builds with same app id/signer; no owner data |
| 4.4 | Add-on metadata and packaging | `mobile/dist/` | file presence; server route | APK + `android.json` ready for installer |

### Phase 5 — Installers and updates (pending)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 5.1 | Windows NSIS suite installer | `installer/jarvis.nsi`, `scripts/build-windows.ps1` | silent install to temp dirs; uninstall | Choose install/data dir, PC/server modes, components/add-ons, data preserved on upgrade |
| 5.2 | Server ZIP (Linux) + Docker | `installer/server/*`, `scripts/build-server.sh` | archive contents; Node test | `install.sh` path prompts, systemd unit, compose; no owner data |
| 5.3 | Add-on QR/download | hub routes, UI | browser/phone URL check | Add-ons selected in installer are downloadable and pair |
| 5.4 | Windows in-HUD update | hub `/api/update/install` + installer flags | staged update to temp install | Checksum verified, data preserved, reinstall works |
| 5.5 | Server update path | `install.sh --update` / docs | content check | Clear, documented path |
| 5.6 | Optional DSH runner | `runners/` + docs | runner polls tasks | Configure at setup/settings; external host support; not required for core |

### Phase 6 — Docs, audit and release (pending)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 6.1 | Full docs | `README.md`, `docs/*` | read-through | Install, setup, BYO AI, HA, mobile/watch, runner, update, uninstall/rollback, privacy |
| 6.2 | Privacy/secret scan | `scripts/audit.*`, `docs/AUDIT.md` | scanner output | Zero owner values/secrets in repo, artifacts, APKs, installer, docs |
| 6.3 | Fresh-install tests | test logs | repeatable | Custom paths, PC/server modes, uninstall, data retention |
| 6.4 | Release artifacts | `dist/` | checksums; install test | Win installer, server zip, APKs, SHA256SUMS |
| 6.5 | GitHub release preparation | scripts/workflow | dry-run | Filled GitHub details; release creation commands tested |
| 6.6 | Final live-Jarvis integrity | `.audit/live-baseline.json` | re-hash comparison | Baseline unchanged |

### Phase 7 — Self-maintenance and guarded releases (done except live smoke, post-0.1.0)
| Job | Goal | Files | Verify | Acceptance |
|---|---|---|---|---|
| 7.1 | Guarded Check/Verify/Publish gate | `scripts/jarvis-maintain.ps1`, `scripts/build-desktop.ps1`, `scripts/build-mobile.ps1`, `scripts/publish-release.mjs` | `-Action Check`; `-Action Verify`; `-Action Publish -DryRun` | tests/rebuild/audit run; Publish refuses without `-ConfirmRelease`, existing tags and existing Releases |
| 7.2 | Maintainer instructions and skill | `AGENTS.md`, `.dsh/skills/jarvis-maintenance/SKILL.md`, `docs/MAINTAINING.md` | skill appears in DSH catalog; policy readback | Jarvis knows the working copy, boundaries, Check/Verify/Publish flow |
| 7.3 | CI and push guard | `.github/workflows/ci.yml`, `.githooks/pre-push` | CI run green; hook blocks direct push | Tests run on Linux/Windows; accidental direct pushes blocked |
| 7.4 | Dedicated maintainer checkout | `jarvis-community-maintainer` (local only) | gate Check/Verify in checkout | Separate from live JARVIS; live install untouched; local secrets gitignored |
| 7.5 | Live Jarvis access and verification | DSH user/workspace skills; workspace AGENTS; local GitHub token | skill catalog + agent smoke test | Live Jarvis can work in the checkout but only publishes on explicit request |

**Phase 7 status (16:20):** 7.1–7.4 done. CI passed on Linux/Windows and ShellCheck; the
maintainer checkout passed Check and Verify; the existing agent runner was alive (ACP up,
hub health 200) and the DSH catalog exposes the skill. Owner-side live task smoke is still
pending; no new version was released.

## Gates

- **G1 (core):** `node core/tests/hub.test.mjs` green; provider/HA/agent/update flows shown; no
  owner endpoints/keys in source. — currently green.
- **G2 (clients):** APKs built; desktop exe built; artifact scan clean; explicit device/VM limits
  recorded.
- **G3 (installers):** silent install to non-default dir with spaces; add-on selection; PC and
  server modes; uninstall/upgrade; data preserved. Server archive install reviewed; Docker build
  verified if Docker is available (currently unavailable here).
- **G4 (audit):** source, installer, server ZIP, APKs and Git history scanned with private owner
  patterns; zero true hits; manual review signed off. No live Jarvis hash changes.
- **G5 (release):** GitHub details filled; repo public; MIT licence; Release v0.1.0 with all
  six assets; homepage live; live HUD update check returned `ok:true`. — achieved 2026-12-17.
- **G6 (maintenance):** Maintainer gate passes Check and Verify; Publish refuses to run
  without `-ConfirmRelease` and refuses to overwrite an existing tag; CI green; live JARVIS
  install untouched; live owner-side agent smoke pending.

## Risks

| Risk | Mitigation |
|---|---|
| Hidden owner data in source/prompts/tests/docs | New core, no old source copies beyond selected client code; private-pattern scan + artifact scan + manual review |
| Owner values compiled into APK/desktop | Remove secrets, rebuild, inspect binary strings |
| App install conflicts/signing | Keep app id for Wear pairing, fresh community debug keystore; separate from owner's devices/builds; document uninstall-first |
| Watch sideload friction | Document ADB/internal-testing requirements; QR for phone APK |
| Windows update replaces files while hub runs | Installer kills old process by PID; hub launch flags; test upgrade and rollback |
| Server/Linux untested locally | Docker absent; use native Node smoke test in a clean temp directory; state Docker unverified |
| Owner wants DSH agent | Optional external runner protocol + configurable token/URL; include DSH runner only if it can be sanitised/tested |
| GitHub update repo not configured | Requires owner's filled details; update check returns clear reason until set |

## Definition of done

1. New repo contains only sanitized source/docs/tests/scripts and a fresh history.
2. Windows installer and server archive produce a working hub from a custom directory on PC/server
   profiles; Add-ons are selectable and downloadable.
3. Setup wizard configures own AI provider, Home Assistant and agent runners without editing files;
   update check works against GitHub Releases.
4. Mobile/Wear/desktop builds are clean and use runtime configuration; no compiled secrets.
5. All automated tests pass; live Jarvis baseline unchanged.
6. Full artifact privacy audit reports zero personal-data/secret findings (or documents exact
   exceptions before release).
7. Friend-facing docs cover install, setup, add-ons, AI providers, HA, agents, updates, uninstall,
   troubleshooting and known limits.
8. GitHub details file exists for the owner; publishing and release creation are ready.

## Next job

Job 7.5: the owner asks Jarvis for a first real task through the hub (preferably read-only
or a small change) to confirm the skill is used; then the first improvement. Owner action
remains finishing manual acceptance (phone/watch hardware, desktop tray/hotkey, interactive
installer pages, LAN access on a Private/Domain profile, real DSH, automatic update apply,
code signing). The public repository, homepage, MIT licence and Release v0.1.0 are live;
clean-VM PC/Linux/Docker install paths and the HUD update check against the public release
have been verified (see `docs/AUDIT.md` and private `vm-tests`). Future owner-requested
releases use the Phase 7 gate and do not touch the live JARVIS install.
