# Verification and privacy audit

Date: 2026-12-17 (Europe/London)
Build: JARVIS Community 0.1.0
Licence: MIT (third-party components retain their own licences)

This report records what was actually checked for this test build and what remains
unverified. It is not a security certification or legal compliance review.

## Privacy audit (source, stage, artifacts)

**Method.** A private rule set was built from the project owner's old environment without
copying it into this project: old API tokens, hub/Unraid/Home Assistant URLs, owner names
and handles, personal email addresses, home LAN/Tailscale addresses and hostnames, old
device/entity names and paths. Generic rules additionally detect API-key/token shapes,
private-key blocks, JWTs and bearer tokens. The private rule file, raw baseline and raw
report are kept **outside the repository** in a sibling `jarvis-community-private-audit`
folder and are not part of any release. The new mobile signing key stays in the ignored
`.audit/` folder because future APK updates need it; neither folder is tracked or shipped.
The public audit script prints only file paths and rule labels, never matched values; rerun
it with `-PatternsFile <private>\owner-patterns.json`.

**Intentional public exception.** The owner supplied a GitHub repository to bake into
default update settings (`<owner>/<repo>`). That one string appears in generated
`core/defaults.json` and is the update-repository identifier, not private data. The audit
masks that exact string (case-insensitively) and nothing else; any other occurrence of the
owner handle still fails. The repository name is not named here; it is in
`GITHUB-DETAILS.local.env` and the generated update defaults.

**Scope scanned:**

- all source and documentation in this project (core, web HUD, mobile source, desktop
  source, runners, docs, scripts, installer scripts, project files);
- extracted server ZIP and portable Windows ZIP;
- extracted Android and Wear APKs;
- compiled Windows installer (raw bytes) and the staging directories compiled into it;
- installer payload staging and server staging directories;
- generated stage/caches and `.audit` are deliberately excluded from the repo.

**Result: PASS — 0 owner-pattern or credential-shape findings** after extracting and
scanning **1,116 files** (includes 185 source files, both APK trees,
the server archive, the portable archive and installer/stage payloads). One generic match
was suppressed after review: the bundled Node.js binary contains the literal PEM header
text used by its TLS parser (`-----BEGIN … PRIVATE KEY-----`); it is a parser constant in a
third-party runtime, not a credential. The raw report records paths and labels only.

**Also checked:**

- No old owner signing certificate/thumbprint, update key/endpoints, cert/private keys,
  old APKs or installers are in this repo or release artifacts.
- No package credential is compiled into the mobile APK: generated phone `BuildConfig`
  contains only standard fields plus a build stamp. The desktop exe was built with the
  workspace path remapped and has no owner URL/token/credential target/updater config.
- The web HUD/setup pages make no external font/script/CDN requests and bundle only the
  MIT-licensed QR generator (licence included).
- The Android APKs and desktop exe are not signed by the owner's keys.

**Not audited:** the old owner's environment and old APKs are out of scope; they still
contain old credentials and should be rotated/retired separately. No claim is made that
the old credentials are still secret.

## Clean-room runtime tests (2026-12-17)

Two disposable KVM test VMs were used. They are test infrastructure on the owner's host,
not part of the release. No owner endpoint or credential was added to the distribution.

### Linux server VM

Debian 13 (Trixie) generic-cloud VM, 4 vCPU / 6 GB, clean unzip of
`jarvis-server-0.1.0.zip`, bundled Node runtime.

- **Native install:** `sudo bash install.sh --yes --mode native` installed to `/opt/jarvis`
  with data in `/var/lib/jarvis`; the systemd unit started as `jarviscom`, health and setup
  endpoints returned 200, both add-ons were served, and the setup state reported
  `mode: server`.
- **Bundled Node / ZIP:** this test found and fixed two packaging problems: server ZIP
  entry names had Windows backslashes (Linux `unzip` could not extract them), and bundled
  Node files from a Windows ZIP lacked execute bits (install now tests for the file and
  chmods the copied runtime). The rebuilt ZIP extracted and installed cleanly.
- **Setup with qwen4:** the setup wizard was completed through the API with an
  OpenAI-compatible local `qwen4-35b-a3b-ultra` provider (temporary network path during
  the test; nothing in the build points at it). Provider connection test passed, a normal
  chat returned `QWEN4_OK`, a streamed reply returned `STREAM OK`, and the memory tool-loop
  saved “favourite test colour is teal” into the memory API.
- **Add-on setup:** selecting both add-ons in the installer now pre-ticks both in the setup
  defaults. The earlier test found the wizard pre-ticked only Android; fixed.
- **Pairing:** `/api/pairing/new` produced a one-time code; `/api/pair` exchanged it once
  and rejected the replay (401) with the hub URL and token.
- **Update path:** `install.sh --update` with a second copy of the 0.1.0 bundle preserved
  data and both add-on files, kept the setup code/configuration, and restarted the service.
- **Docker:** Debian `docker.io` 26.1.5 + Compose 2.26.1; Compose install built and
  started the image, setup/health returned 200, both add-ons were present. Docker
  uninstall kept `/srv/jarvis-docker-data` and removed the container/network/program
  folder.
- **Uninstall:** native `uninstall.sh --keep-data --yes` removed the unit and `/opt/jarvis`
  and kept `/var/lib/jarvis` including `config.json`; a reinstall retained the configured
  provider and memory. Data and setup were therefore verified across reinstall.
- **Update checker:** with the configured repo not public/published, `/api/update/check`
  returned a clear false reason and `update.sh --check` failed with the documented
  “repository must be public and have a published GitHub Release” message. A real
  public-release apply has not been run.

### Windows 11 VM

Windows 11 Enterprise 25H2 evaluation (build 26300), KVM/UEFI, 4 vCPU / 8 GB, clean
install from the Microsoft evaluation ISO. Autounattend installation used a floppy
answer file and a partitioned scratch disk; those are test-only fixtures.

- **Silent PC install:** `Jarvis-Setup-0.1.0.exe /S /MODE=pc /DESKTOP=1
  /ADDONS=mobile,watch /AUTOSTART=0 /NOOPEN=1 /D=C:\JarvisTest` (and a second run with
  `DESKTOP=0`) installed successfully. Installer exit code **0** was captured in the final
  run. Core, bundled Node, desktop exe, Android/Wear APKs, docs, helpers, Uninstall.exe,
  `install-mode.txt` (`pc`), `autostart.txt` (`0`), `lan-mode.flag`, Start-menu shortcuts
  (HUD, desktop, browser, start, Allow phone access, docs, uninstall) and the desktop
  shortcut were present. The hub started and answered `/api/health` on 127.0.0.1:8099.
- **Setup/chat:** the bundled Node/hub completed setup via the API against a tiny local
  OpenAI-compatible mock (no network/API key), returned both tokens, served `/setup`, and
  answered a chat request with `WIN_OK`; settings exposed the model but not the API key.
- **Uninstall:** `/S /PURGEDATA=1` exited **0**, removed program files and the install
  folder, and stopped the hub. The first native Windows test found the uninstaller left
  `Uninstall.exe` behind; `jarvis.nsi` now deletes it explicitly. The rerun passed.
- **Server mode (elevated):** with the UAC prompt accepted, `/S /MODE=server /DESKTOP=0
  /ADDONS=mobile,watch /AUTOSTART=1 /NOOPEN=1 /D=C:\JarvisServer` exited **0**; markers
  `server`/`1` were written; health and setup page answered. The `JARVIS Community Hub`
  boot task was registered for `SYSTEM` (ServiceAccount, Highest) with an AtStartup
  trigger and last result 0; a Domain/Private inbound firewall rule for TCP 8099 was
  created. After a reboot, the task ran at boot (node started before any user logon) and
  the hub answered health. Server-mode uninstall exited **0**, removed the install folder,
  the boot task and the firewall rule, and stopped the hub.
- **Network-profile note:** the test VM's network was classified **Public**. The helper
  correctly adds a firewall rule for Domain/Private only; an external check from another
  LAN machine was blocked while Public. A server on a Private/Domain network (or with a
  deliberately changed firewall profile) is required for LAN devices. On first LAN-mode
  start Windows also showed a Windows Security firewall prompt for Node.js; it had to be
  allowed (or cancelled) before setup could continue. That prompt is documented in
  [INSTALL-WINDOWS.md](INSTALL-WINDOWS.md).
- **Default path + desktop HUD:** a silent install with no `/D` installed under
  `%LOCALAPPDATA%\Programs\JARVIS Community` (a path containing a space); installer exit
  was 0, all expected files/shortcuts were present, setup/chat worked, and the installed
  `Open-Desktop.ps1` launched `JarvisHud.exe`. The process was responding with a Tauri
  window (`JARVIS Community — Settings`, handle present). The window test did not exercise
  tray/hotkey/sign-out behavior. Uninstall (purge) exited 0 and removed the folder/hub.
- **Not covered in this Windows run:** the interactive installer pages were not clicked
  through (silent flags were used); the installs used custom paths without spaces or the
  default path above; tray/hotkey desktop behavior was not exercised; the auto-update
  installer path was not run; external LAN access with a Private/Domain network profile
  was not exercised.

A preliminary NSIS run under Wine also installed, created markers/add-ons/shortcuts, and
confirmed the default path contains spaces; the native Windows VM superseded it for the
reported checks.

## Functional tests

| Area | Evidence | Result |
|---|---|---|
| Core hub | `node core/tests/hub.test.mjs` | **13/13 pass** — setup/auth, add-on routes, voice, chat streaming, HA approval + phone notification action, memory, agent runner scope, pairing, update check, token rotation |
| DSH runner | `node runners/tests/runner.test.mjs` | **8/8 pass** — --check, token rejection, success, failure, timeout, hub cancellation, shim resolution |
| Shell scripts | ShellCheck 0.10 + `bash -n` on scripts | No errors/syntax issues; only style/unused notes addressed. The updated installer/server scripts were also run in the VM tests. |
| Android/Wear | Gradle `:app:assembleDebug :wear:assembleDebug --offline`; apksigner; aapt2; manifest checks; artifact scan | Build successful; both V2-signed by the same community cert; APK metadata matches size/SHA; 0 owner hits |
| Windows desktop | `cargo test --offline`; Credential Manager round-trip; exe `--self-test` against a mock hub | 34 pass, 1 ignored; DPAPI round-trip passed; self-test 10/10; real window not verified |
| Web UI | UI workstream's jsdom harness against a real local hub + mock upstream (126 + 23 checks) | 0 failures; no page script errors. Harness was temporary and not rerun independently by the Lead. |
| Real local model | qwen4-35b-a3b-ultra in the Linux VM: setup provider test, non-streaming chat, streaming chat, memory tool loop; also a local Ollama test during development | Passed; no owner endpoint/key is in the build/config |
| Linux clean VM | Native install, `install.sh --update`, qwen setup/chat, pairing, Docker install, Docker/native uninstall, update-check failure handling | Passed with the fixes above; remaining gaps listed below |
| Windows 11 clean VM | PC install (custom and default path with spaces), setup/chat, desktop HUD window, uninstall; elevated server mode, boot task, firewall rule, reboot, server uninstall | Installer/uninstaller exit 0; boot task started hub before logon; desktop window opened; remaining gaps listed below |
| Live JARVIS integrity | 566-file SHA-256 baseline before/after (private) | 564 files unchanged; 2 volatile logs (`jarvis\pc-gaming-guard.log`, `jarvis\store-sync.log`) changed while background owner tasks ran. Old source/config files were not modified by this work. |

## Release artifact checks

Built files (see `dist/SHA256SUMS.txt`):

- `Jarvis-Setup-0.1.0.exe` — NSIS compile succeeded; tested in the Windows 11 VM above.
- `Jarvis-Portable-0.1.0.zip` — same payload plus launchers; extracted to a path with spaces
  and served health/setup/add-ons headlessly on Windows during development.
- `jarvis-server-0.1.0.zip` — contains `core/`, `docs/`, `runners/`, add-ons, Linux Node
  runtime, `install.sh`, `uninstall.sh`, `update.sh`, `Dockerfile`, `VERSION`,
  `UPDATE_REPO`, and licence files.
- `Jarvis-Android-0.8.3-community.apk`, `Jarvis-Wear-0.2.4-community.apk`.
- `SHA256SUMS.txt` covers all five release files.

The Android APKs' versionCode/size/SHA metadata matches the source artifact and
`mobile/dist/android.json`. The public landing page is `docs/index.html` (GitHub Pages
from `main` / `docs`); it documents capabilities and limits in plain language.

## What was NOT verified (important)

1. **Remaining Windows installer/GUI edges.** Silent PC and elevated server-mode install,
   boot task, firewall rule, setup/chat, default path with spaces, desktop window and
   uninstall passed. The interactive installer pages were not clicked through (silent
   component flags were tested); a custom non-default path with spaces was not tested;
   the auto-update installer path was not run; external LAN access needs a Private/Domain
   network profile and was not verified because the test VM's network was Public.
2. **Desktop behavior beyond window creation.** The Tauri window opened and was responsive,
   with its Settings view visible, but tray, global hotkey, sign-out and live WebView
   interactions were not exercised.
3. **Linux update/GitHub apply and boot persistence.** Native install/update and Docker
   install/uninstall passed, but applying a real GitHub release via `update.sh`, Docker
   updates, systemd restart after reboot, and Docker host networking were not run.
4. **Real devices.** No phone/watch installation, QR pairing through the APK, voice,
   notifications, watch relay or Android self-update was exercised on hardware; no
   emulator is present. Compile/sign/scan and API checks passed.
5. **Real DSH and real external runners.** Runner tests use a fake DSH. DSH headless
   execution and POSIX process-group cancellation were not run; systemd/Task Scheduler
   examples are unverified. `DSH` is not bundled.
6. **Real GitHub update/release.** The repository is public and Release **v0.1.0** is
   published with all five assets and `SHA256SUMS.txt`. Update check/download/checksum
   logic was tested with a mock GitHub service and a mock installer, and the HUD's
   update-check endpoint was exercised against the live release after publication. The
   automatic installer apply path was not run end-to-end. A public repo and published
   Release are required for unauthenticated update checks.
7. **Code signing.** Windows installer/exe and mobile APKs are unsigned (community debug
   key for mobile). SmartScreen will warn; no production code signing.
8. **Security review limits.** The audit is pattern/artifact based, not a penetration
   test. No formal threat model review by a third party. The app is a single-owner test
   build, not a hardened multi-user service.

## Maintainer tooling added after v0.1.0

The guarded maintainer workflow in [MAINTAINING.md](MAINTAINING.md) was added to `main`
after the v0.1.0 Release was published; it is not part of the v0.1.0 release assets. On
2026-12-17 the maintainer gate's full local `Verify` rebuilt the desktop HUD, both APKs,
installer, server ZIP and portable ZIP from the then-current tree and passed:

- core 13/13, runner 8/8, desktop 34 passed + 1 ignored;
- source audit: 194 files, 0 findings;
- full source + artifact audit: 1,127 files, 0 findings (1 vendor PEM parser false
  positive suppressed);
- the rebuilt desktop executable was checked for owner paths after Rust
  `--remap-path-prefix` was applied; the release tag and assets were left unchanged.

`Verify` and `Publish` delete and recreate `dist/`, so any later release must be built and
audited again with the gate. Default no-GitHub-change checks use `-Action Check`; the
guarded publishing path is documented in [MAINTAINING.md](MAINTAINING.md). The GitHub
Actions CI run for the setup commit passed on Linux and Windows (core and runner tests plus
ShellCheck), and the Pages build succeeded. The pre-push guard and the `Publish` action were
tested: publishing without `-ConfirmRelease` was refused, and a dry-run refused to move the
existing `v0.1.0` tag.

## Before sharing with friends

- Complete the remaining manual acceptance in [MANUAL-TEST.md](MANUAL-TEST.md), especially
  a real phone + watch pair, tray/hotkey desktop behavior, real DSH if offered, the
  interactive installer pages, and a LAN server on a Private/Domain network.
- The repository is public under the MIT licence, Release **v0.1.0** is the update source,
  and the homepage is served from this tree's `docs/index.html` via GitHub Pages. Future
  releases must attach all five assets and `SHA256SUMS.txt` with a matching version tag.
- Keep the private mobile signing key (under the ignored project `.audit/` folder) backed
  up; without it, future APK updates will not install over this build.
- Do not distribute the `.audit` folder, `GITHUB-DETAILS.local.env`, the owner's old
  folders, or any old APK/installer.

If any of the unverified areas fails, fix before wider distribution and re-run the audit.
