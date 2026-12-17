# Project log — JARVIS Community Edition

Updated: 2026-12-17 11:36

## Status
| Phase | Now | Next | Blocked |
|---|---|---|---|
| 1 — clean repo | GitHub details file ready; clean sources | git init + publish | GitHub details not filled |
| 2 — core | done, tested | review/a11y pass | none |
| 3 — HUD/setup | ui-dev building | browser integration test | none |
| 4 — desktop/mobile | teammates building | APK/exe review | none |
| 5 — installers/updates | starting | Windows installer + server ZIP | Inno absent; using cached NSIS |
| 6 — docs/audit | pending | docs + scanner | none |

## Entries (append only — newest last)

### 2026-12-17 11:30 — 0.1 Freeze live Jarvis
- **Did:** Read-only inspection of the existing hub, desktop, Android/Wear and packaging. Recorded
  a SHA-256 baseline of source files before any work. Created `.audit/live-baseline.json` in the
  new project. No live file was modified.
- **Evidence:** baseline manifest has 566 files: jarvis-hub 339, jarvis 154, desktop 73. No git
  repository existed in any of the old folders.
- **Files:** `.audit/live-baseline.json`, `GITHUB-DETAILS.local.env`, `.gitignore`.
- **Unverified:** full privacy inventory of old tree (not shipped; irrelevant to new core scan).
- **Next:** 1.1 API contract.
- **Status:** done

### 2026-12-17 11:32 — 1.1 / 2.x standalone core
- **Did:** Chose a new small core rather than scrubbing the 17k-line owner hub (hub-scout
  recommendation). Implemented `core/`: setup/token auth, providers, chat/tools/memory, optional
  Home Assistant with approval-gated writes, notifications/approvals, agent queue + runner
  protocol, pairing, add-on downloads, update check/download/install API, Android compatibility
  routes and static serving. Wrote API contract and integration tests.
- **Evidence:** `node core/tests/hub.test.mjs` → 13/13 pass (setup, auth, voice, streaming chat,
  HA approval + phone action, memory, agent runner token scope, pairing, update check).
  Provider/HA/agent tests use a local mock upstream; no owner keys or services involved.
- **Files:** `core/server.mjs`, `core/lib/*.mjs`, `core/tests/*.mjs`, `docs/API-CONTRACT.md`.
- **Unverified:** browser UI integration; real-device APK behavior; installer/update flow; clean
  machine/server install; final artifact audit.
- **Next:** 3.1/4.x teammate deliverables, then installer.
- **Status:** in progress

### 2026-12-17 11:36 — 1.2 GitHub details file
- **Did:** Added `GITHUB-DETAILS.local.env` for owner/repo, visibility, author identity and optional
  fine-grained token; it is gitignored and excluded from releases. Created GitHub-ready structure.
- **Evidence:** file exists; `.gitignore` excludes it; no token was fetched or written.
- **Files:** `GITHUB-DETAILS.local.env`, `.gitignore`.
- **Unverified:** repository creation/push (waiting for owner to fill details).
- **Next:** publish when details are provided.
- **Status:** partial

### 2026-12-17 11:56 — 3.x / 4.x client workstreams complete
- **Did:** UI delivered setup/login/HUD + vendored QR library; Android/Wear rebuilt with
  runtime config, first-run settings and `jarvis://pair`; Tauri desktop sanitized and
  rebuilt; DSH runner + protocol added.
- **Evidence:** UI jsdom 126+23 checks (0 fail, temporary harness); Gradle offline build
  successful, apksigner/aapt2 checks, same community cert; desktop cargo 34 pass/1
  ignored, Credential Manager roundtrip, exe self-test 10/10; runner 8/8; ShellCheck clean.
- **Files:** `core/public/`, `mobile/`, `desktop/`, `runners/`, docs.
- **Unverified:** hardware phone/watch, live desktop WebView/tray, real DSH. These
  workstreams are compile/static/API-contract tested only for those parts.
- **Status:** done for source/artifacts; manual acceptance pending.

### 2026-12-17 12:12 — 5.x installer/server + first audit
- **Did:** Rebuilt final release after installer and script fixes; staged only allowlisted
  assets. NSIS installer compiles; server ZIP built; APKs copied; SHA256SUMS generated.
  Final audit with 39 private/generic rules scanned 1,034 files with 0 findings (one
  Node.js PEM parser string suppressed as a vendor false positive).
- **Evidence:** release hashes in `dist/SHA256SUMS.txt`; `scripts/audit.ps1` exit 0;
  source-only audit 177 files/0 findings.
- **Files:** `installer/`, `scripts/`, `dist/`, docs.
- **Unverified:** This build environment cannot launch newly built unsigned GUI
  installers (even a minimal NSIS test), so the Windows installer/uninstaller/silent
  update and desktop GUI were not run. No Linux/Docker/WSL or real devices were
  available. GitHub update flow was tested only with a mock service.
- **Next:** manual acceptance on a clean VM/devices; fill GitHub details.
- **Status:** partial (installers built, runtime unverified)

### 2026-12-17 12:20 — audit privacy cleanup and baseline
- **Did:** Moved raw owner patterns, live baseline and raw audit report to a private sibling
  folder outside the project; removed test data/tool caches and staging folders; recorded
  final hashes and acceptance checklist. Rechecked live Jarvis baseline: 564/566 files
  unchanged; only two volatile logs changed while owner background tasks ran.
- **Evidence:** private audit report (0 findings); `docs/AUDIT.md`; `dist/SHA256SUMS.txt`;
  final source audit 0 findings.
- **Files:** `docs/AUDIT.md`, `docs/MANUAL-TEST.md`, `PROJECT-PLAN.md`, private audit folder.
- **Unverified:** repository creation/push and GitHub release (awaiting owner details);
  clean-VM install and real-device acceptance (environment limits).
- **Next:** owner fills `GITHUB-DETAILS.local.env`, reviews audit, runs manual checklist, builds/pushes release.
- **Status:** done/blocked on owner input and manual acceptance.

### 2026-12-17 12:40-13:45 — clean KVM VM tests (owner requested qwen4/Unraid test)
- **Did:** Created disposable Debian 13 and Windows 11 Enterprise 25H2 VMs on the owner's
  Unraid KVM host. Linux: native install, second-copy `install.sh --update`, Docker
  install/uninstall, native uninstall, pairing, setup with qwen4-35b-a3b-ultra via a
  temporary SSH tunnel to the local model (provider test, chat, streaming, memory tool).
  Windows: silent PC install, installed-state checks, setup + local mock-provider chat,
  uninstall/purge. Raw logs/screens are in the private audit folder's `vm-tests`.
- **Found and fixed:** server ZIP used backslash entry names (now bsdtar); bundled Node
  execute bit lost by Windows ZIP (installer now chmods); setup default add-ons ignored
  the installer selection (now presence-based); Linux server reported mode pc (writer
  marker/Docker env); Windows uninstaller left `Uninstall.exe` (explicit delete);
  clearer private/no-release update message.
- **Evidence:** `docs/AUDIT.md`; private `vm-tests/result*.txt`; final W11 run exit 0;
  final Linux setup/chat/memory and Docker install/uninstall passed.
- **Unverified:** Windows server-mode/boot task/firewall/elevated install, interactive
  installer pages, desktop Tauri window, physical phone/watch, real DSH, real GitHub
  release/update, Windows default path with spaces. VMs are left defined (Windows shut
  off; Linux to be shut down) for inspection.
- **Status:** core clean-room paths verified; remaining manual checks above.

### 2026-12-17 13:53 — final audit, artifacts and repository
- **Did:** Updated README/server/manual-test/audit for the verified VM results and
  remaining gaps; added `.gitattributes` for cross-platform line endings; rebuilt the
  five release files; final privacy audit; stopped both test VMs; archived raw VM logs,
  screenshots and fixtures to the private audit folder; initialized local Git on `main`,
  created initial commit and tag `v0.1.0` with the owner's configured identity and remote
  `https://github.com/Grlewis1/jarvis-community.git`.
- **Evidence:** final audit 1,110 files / 183 source, 0 findings, 1 vendor PEM string
  suppressed; five artifacts in `dist/SHA256SUMS.txt`; final commit/tag present; no
  forbidden files tracked; Windows run 3 exit 0; Linux native/Docker/qwen checks passed.
- **GitHub:** repository not created/pushed (no token); visibility is set to private, so
  update checks will not work for testers until it is public (or a separate public
  release repo is configured). Owner needs to provide access or push the local commit.
- **Unverified:** phone/watch hardware, Windows server/elevated/autostart paths, desktop
  UI, real DSH, public release/update, code signing.

### 2026-12-17 14:05 — elevated Windows server mode and boot-task test
- **Did:** Booted the Windows 11 VM, accepted UAC, and installed `/S /MODE=server
  /DESKTOP=0 /ADDONS=mobile,watch /AUTOSTART=1` to `C:\JarvisServer`. Then rebooted and
  verified the boot task before logon; uninstalled server mode.
- **Evidence:** Installer exit 0; markers server/1; health/setup; boot task for SYSTEM
  (ServiceAccount, Highest, AtStartup) last result 0; after reboot node started at
  13:58:21 (boot 13:58:14) and health answered; uninstall exit 0 removed install folder,
  boot task and firewall rule, and stopped the hub. Firewall rule is Domain/Private; the
  test network was Public, so external LAN access was not verified. Logs/screens in
  private `vm-tests/server-result*.txt`.
- **Owner:** created the GitHub repository; still no token supplied and repo appears
  private, so no push/release yet. Goal remains blocked on repo write access and the
  public-vs-private update-channel decision.
- **Status:** elevated/server-mode path verified; remaining gaps in `docs/AUDIT.md`.

### 2026-12-17 14:15 — default-path and desktop HUD window test
- **Did:** Silent-installed the release with no `/D` (default `%LOCALAPPDATA%\Programs\
  JARVIS Community`, a path with spaces), completed setup with the local mock provider,
  launched the desktop HUD through the installed `Open-Desktop.ps1`, verified the process
  and window, then uninstalled with purge.
- **Evidence:** installer exit 0; all files/markers/shortcuts; hub health; setup/provider;
  `JarvisHud` responding with window title `JARVIS Community — Settings` and a valid
  window handle; uninstaller exit 0; folder removed; hub stopped. Raw log in private
  `vm-tests/desktop-result.txt`.
- **Note:** Windows displayed a Node.js firewall prompt on first LAN-mode start; clicking
  Allow let the test proceed. Documented in `docs/INSTALL-WINDOWS.md`.
- **Status:** desktop window and default path with spaces verified; tray/hotkey/sign-out
  and interactive installer pages remain.

### 2026-12-17 14:35 — MIT licence, public homepage and GitHub release
- **Did:** Chose MIT, replaced LICENSE, updated README/example docs, and created
  `docs/index.html` (plus `.nojekyll`) as a public homepage with a capability/limits
  matrix. Enabled GitHub Pages from `main /docs`, set the repository Homepage field,
  committed `ef417e7`, force-replaced the generated placeholder README commit with the
  project history, pushed `main` and `v0.1.0`, and published Release `v0.1.0` with all
  five release assets plus `SHA256SUMS.txt`.
- **Evidence:** repo is public and GitHub reports MIT; Pages status `built`;
  https://grlewis1.github.io/jarvis-community/ returns 200; release assets are uploaded
  and their sizes/checksum list match local files; `/api/update/check` against the live
  release returned `ok:true`, current/latest `0.1.0`.
- **Unverified:** automatic installer apply, physical devices, real DSH, interactive
  installer pages, LAN access on a Private/Domain profile, desktop tray/hotkey, code signing.
- **Next:** owner manual acceptance; no remaining build/publishing work in this environment.

### 2026-12-17 16:00 — Phase 7: guarded self-maintenance setup
- **Did:** Added `scripts/jarvis-maintain.ps1` (Check/Verify/Publish), `build-desktop.ps1`,
  `build-mobile.ps1`, `publish-release.mjs`; root `AGENTS.md`, maintainer skill (repo,
  workspace and user DSH roots), `docs/MAINTAINING.md`, CI workflow and pre-push hook.
  Renamed the product runner doc from `docs/AGENTS.md` to `docs/AGENT-RUNNERS.md` to stop it
  being loaded as agent policy. Installed the maintainer skill in the live DSH user root and
  added a short global DSH note. Live JARVIS code/data was not edited.
- **Evidence:** `-Action Check`: core 13/13, runner 8/8, desktop 34 passed + 1 ignored,
  source audit 194 files/0 findings. `-Action Verify` completed with exit 0: full rebuild of
  desktop, Android/Wear, installer, server and portable; source + artifact audit 1,127
  files/0 findings (1 vendor PEM suppression); `dist/SHA256SUMS.txt` matched all six assets.
  The rebuilt HUD exe contains no owner profile/checkout path after Rust
  `--remap-path-prefix` (owner-handle and profile-path byte-string counts were 0).
- **Fixes during setup:** use the workspace `CARGO_HOME` (`.cargo-home`), workspace Gradle
  home (`.gradle-home`) + `--no-daemon`, restart Cargo with path remapping, and allow
  Check/Verify to run on uncommitted work while real Publish still requires a clean tree.
- **Unverified at this entry:** actual Publish, CI run, separate maintainer checkout, and a
  live JARVIS skill smoke test. The v0.1.0 Release tag/assets were not changed.
- **Next:** commit/push the setup, create and verify `jarvis-community-maintainer`, then
  test the Publish guard and CI.
- **Status:** partial

### 2026-12-17 16:20 — Phase 7 rollout verified
- **Did:** After the previous token was revoked (HTTP 401), a replacement was supplied; the
  setup commit `924423e` was pushed to `main` and CI started. Created the dedicated
  `jarvis-community-maintainer` checkout with its own gitignored `.audit` signing/audit
  material, local GitHub details, build caches and push guard. Ran both gates there and
  checked the existing live agent runner/hub. No new version or Release was created and the
  live JARVIS code/data was not edited.
- **Evidence:** CI run 50098119933 completed `success` (Linux + Windows core/runner tests,
  ShellCheck); Pages build succeeded. In the maintainer checkout: `-Action Check` passed
  (core 13/13, runner 8/8, desktop 34 passed + 1 ignored, source audit 194 files/0 findings);
  `-Action Verify` passed (full rebuild; 1,127 files/0 findings; six assets + checksums).
  DSH's skill catalog now lists `jarvis-maintenance`; the live agent runner heartbeat at
  16:15:10Z showed pid 30688, ACP up, one session, and the hub health endpoint returned 200.
  Guard tests: `-Action Publish` without `-ConfirmRelease` exited 1 before building;
  `publish-release.mjs --dry-run` refused to move the existing `v0.1.0` tag.
- **Unverified:** a real live JARVIS task using the skill end-to-end, an actual newer-version
  Publish/auto-update apply, and execution of the POSIX pre-push hook in this sandbox (its
  `sh.exe` is blocked; direct pushes also lack stored Git credentials and the gate is the
  only publish path). Owner manual acceptance items remain.
- **Next:** owner asks Jarvis for a first real maintenance task (preferably small); release
  only on an explicit request via `-Action Publish -ConfirmRelease`.
- **Status:** done for setup; live smoke pending
