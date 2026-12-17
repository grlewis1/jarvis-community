# Maintaining JARVIS Community

This page is the runbook for Jarvis (or any maintainer) improving and releasing the
JARVIS Community project. It is deliberately conservative: the live JARVIS installation
is never the thing being edited, and nothing reaches GitHub until the owner explicitly
asks for a release.

## Working copy and boundaries

- Work in a **separate maintainer checkout**, normally `jarvis-community-maintainer`
  beside this repository. The owner's running JARVIS (its hub, services and data) is
  off-limits for maintenance.
- The checkout needs its own gitignored `GITHUB-DETAILS.local.env` (update repository and
  a scoped GitHub token) and `.audit/` folder. `.audit/` holds the community Android
  signing keystore and the private owner-data audit patterns. Neither is ever committed
  or copied into an artifact.
- The checked-in `AGENTS.md`, `.dsh/skills/jarvis-maintenance/SKILL.md` and this page are
  the maintainer policy. `docs/AGENT-RUNNERS.md` is product documentation for the runner
  feature, not this policy.
- Changes to JARVIS's own live installation are a separate, owner-approved task. They are
  not part of "improve the community repo" and must not happen from this workflow.

## What the maintainer can do

With the maintainer setup in place, Jarvis has:

- **Project skills and instructions**: `project-planning` (plan/log discipline) and
  `jarvis-maintenance` (this workflow, loaded from the DSH skill catalog).
- **Local development access**: file editing, shell/PowerShell, git, the project's tests
  and build scripts in the maintainer checkout.
- **GitHub access** only through the guarded publishing script: a fine-grained token with
  repository `Contents` read/write (and `Workflows` read/write if the CI workflow changes).
  The token is read from the local, gitignored GitHub details file and never printed.
- **A full rebuild path**: Cargo/Tauri for the desktop HUD, Gradle/Android SDK for both
  APKs, and the NSIS/server/portable build for the release artifacts.
- **A CI check** on every push and pull request (`.github/workflows/ci.yml`).

It does **not** get auto-approved permission for arbitrary shell commands on the live
machine. The existing DSH/hub approval flow remains in place for any tool call that asks
for it. Nothing about the maintainer role requires disabling those approvals.

## Local prerequisites

The release gate runs on the Windows build PC and needs:

- Node.js 22 or newer and Git;
- Rust/Cargo and the Tauri dependencies (the project's existing desktop toolchain). If the
  build PC keeps an offline Cargo registry beside the checkout (`.cargo-home`), the gate
  uses it automatically when `CARGO_HOME` is not set;
- NSIS 3.13 at `%LOCALAPPDATA%\tauri\NSIS-3.13\makensis.exe` (installed by the Tauri
  toolchain);
- JDK 21 and an Android SDK. The gate finds `ANDROID_HOME`, `ANDROID_SDK_ROOT`, or an
  `android-sdk` folder beside the checkout (`..\android-sdk`). If `.gradle-home` and
  `.android` folders exist beside the checkout, it uses them for `GRADLE_USER_HOME` and
  `ANDROID_USER_HOME` so a sandboxed build does not need to write into the user profile;
- the community debug keystore at `.audit/mobile-debug.keystore` plus
  `.audit/mobile-debug.keystore.properties`;
- the private owner-pattern file at `.audit/owner-patterns.json` (or the sibling private
  audit folder used by `scripts/audit.ps1`).

The build PC currently has these; a fresh checkout needs the ignored dependencies restored
(`desktop/node_modules`, prior `target/` caches, `..\android-sdk`, `.audit`).

Enable the push guard once in a maintainer checkout:

```powershell
git config core.hooksPath .githooks
```

## Daily flow (no GitHub changes)

1. `git fetch origin` and check `git status --short`.
2. Make the requested change in the maintainer checkout.
3. Run the gate:

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Check
   ```

   This runs core tests, runner tests, desktop `cargo test --offline`, and the source
   privacy audit.
4. Report the diff and test output. Local commits are allowed. **No push, tag or Release
   until the owner explicitly asks.**

If the work changes the desktop app or Android/Wear code, the binary rebuild only happens
when the owner asks for a release; run `-Action Verify` locally first if you want to prove
the build before then.

## Release flow (only on an explicit owner request)

The owner's instruction must be explicit (for example "release this as 0.1.1"). If they
did not name a version, propose the next version and get agreement.

1. Do the work and commit it locally.
2. Bump `version` in `core/package.json` (and any changed desktop/mobile version in their
   build files). Update `docs/index.html`, the README and docs for the new version and
   capability status. If an APK version changes, update the APK filenames in
   `scripts/build-windows.ps1`, `scripts/build-server.ps1`, `scripts/build-release.ps1`,
   and this gate's expected set as needed. Record the change in `PROJECT-LOG.md` and
   `PROJECT-PLAN.md`.
3. Write the public release notes to `.audit/release-notes.md` (ignored; not committed).
4. Commit all tracked changes; the tree must be clean. Ensure the branch is `main`.
5. Publish:

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 `
     -Action Publish -ConfirmRelease -ReleaseNotesFile .audit\release-notes.md
   ```

   `Publish` runs the full Check, rebuilds desktop + mobile + installer/server/portable,
   runs the privacy audit against source and artifacts, validates `dist\SHA256SUMS.txt`,
   refuses an existing tag/Release, tags `v<version>`, pushes `main` and the tag through
   the guarded pre-push hook, creates the GitHub Release and uploads the assets.
6. After it succeeds, verify:
   - the release URL and all six assets;
   - the unauthenticated HUD update check reports the new version;
   - `docs/index.html` and the README are live on the new commit.

Never run `git push`, create tags, or call the Releases API by hand for a maintainer
release. Never force-push, rewrite main, or move an existing tag. The `v0.1.0` release and
its assets are immutable history.

## Gate reference

| Command | What it does | GitHub changes |
|---|---|---|
| `-Action Check` | Core/runner/desktop tests + source privacy audit | none |
| `-Action Verify` | Check + clean rebuild + full artifact audit + checksum validation | none |
| `-Action Publish -ConfirmRelease ...` | Verify + tag + push + Release upload | only after explicit owner request |
| `-Action Publish -DryRun ...` | Verify + release preconditions against GitHub | none |

`Verify` and `Publish` delete and recreate `dist/` and `mobile/dist/` so an old version's
files cannot leak into a new release. Run them in the maintainer checkout, not alongside a
live installation. The pre-push hook refuses direct pushes unless the gate has set the
release approval for that exact invocation.

## What the gate checks

- `node core/tests/hub.test.mjs` and `node runners/tests/runner.test.mjs`.
- `cargo test --offline` in `desktop/src-tauri`.
- The privacy audit with the private owner patterns plus generic credential rules.
- Android + Wear APKs are rebuilt, signed with the same community certificate, and
  `mobile/dist/android.json` is refreshed.
- The desktop HUD executable is rebuilt from source (Tauri `--no-bundle`) with Rust
  `--remap-path-prefix` enabled so the builder's profile/checkout paths are not embedded
  in the public binary.
- Installer, server ZIP and portable ZIP are rebuilt from the current tree.
- `dist/` contains exactly the expected six assets with matching SHA-256 hashes.

The CI workflow runs the core and runner tests on Linux and Windows and ShellCheck on Linux
when the repository is pushed. It is a second safety net, not a substitute for the local
gate.

## Troubleshooting

- **`Blocked: direct git push is disabled`** — use the Publish action; do not set
  `JARVIS_RELEASE_APPROVED` by hand.
- **Android SDK not found** — set `ANDROID_HOME` or place the SDK at `..\android-sdk`.
- **Community signing material missing** — restore `.audit/mobile-debug.keystore*`; do not
  generate a new key for an existing app identity.
- **Cargo/Tauri fails** — install/restore the Rust toolchain and `desktop/node_modules`;
  report the error rather than skipping the build.
- **Privacy audit finds something** — stop. Do not commit, push or publish until the
  finding is resolved and the private patterns are checked.
