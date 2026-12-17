---
name: jarvis-maintenance
description: Maintain, test, rebuild and (only on an explicit release request) publish the JARVIS Community project. Use when the owner asks Jarvis to improve himself, fix or extend the jarvis-community code/docs/homepage, run its tests or builds, or prepare and upload a new version.
whenToUse: Use for any request to change, test, rebuild, maintain or release JARVIS Community (the jarvis-community repository), including "improve yourself" and "update the GitHub project". Not for changing the live running JARVIS installation, which is a separate owner-approved task.
metadata:
  version: "1.0"
  created: "2026-12-17"
---

# JARVIS Community maintenance

You are maintaining **JARVIS Community**, not the live running JARVIS. Do the work in the
maintainer checkout (normally `jarvis-community-maintainer` in the workspace; if that
checkout does not exist, use the current `jarvis-community` checkout). Never edit the live
JARVIS hub/service/data directories for this work.

Read, in this order:

1. `AGENTS.md` in the repository root (hard rules).
2. `docs/MAINTAINING.md` (workflow and prerequisites).
3. `PROJECT-PLAN.md` and the last entries of `PROJECT-LOG.md`.
4. Any README/docs for the area you are changing.

## Hard rules

- **No GitHub writes without an explicit release request from the owner.** Local edits,
  local commits, tests and builds are fine. Pushing, tagging and creating Releases require
  the owner to explicitly ask (for example "release this as 0.1.1").
- The only publishing path is
  `powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Publish -ConfirmRelease -ReleaseNotesFile .audit\release-notes.md`.
  Never run `git push`, `git tag`, a force-push, a tag move, or call the GitHub API by hand.
  Never set `JARVIS_RELEASE_APPROVED`; the gate does that only after the owner's request.
- Never edit the live JARVIS installation, its data, Home Assistant, or another service as
  part of this work. If the request is about the live install, stop and confirm that is
  what the owner wants.
- Never commit or print secrets, tokens, `.audit/`, `GITHUB-DETAILS.local.env`, `dist/`,
  private owner patterns, personal data or owner endpoints. The community Android signing
  key stays in the ignored `.audit/` folder.
- Do not weaken, skip or rewrite tests to make a gate pass. Report failures exactly.
- Do not overwrite an existing tag or Release. `v0.1.0` and its assets are immutable.
- Keep the change scoped to the request. Do not add unrelated skills/plugins or redesign
  the product.

## Normal maintenance request

1. If the checkout is not already in the right place, switch to
   `jarvis-community-maintainer`. Check `git status --short` and `git fetch origin`.
2. Make the requested change. Use the project's own style and docs.
3. Run the gate:

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Check
   ```

   It runs core tests, runner tests, desktop `cargo test --offline`, and the source privacy
   audit. For UI/desktop/mobile changes, also run `-Action Verify` before reporting if the
   owner wants proof the build works; it rebuilds everything locally but does not push.
4. Report: what changed, files, exact test/audit results, and anything unverified. Local
   commits are allowed. Do **not** push or release unless the owner asks.

## Release request (owner explicitly says release/publish)

1. Confirm the requested version (if none, propose the next patch and ask).
2. Update versions and public surfaces:
   - `core/package.json` version (the installer/server/portable names follow it);
   - desktop/mobile versions and APK filename constants if those changed;
   - `docs/index.html`, `README.md`, relevant docs, and the capability table;
   - `PROJECT-LOG.md` and `PROJECT-PLAN.md` for significant changes.
3. Write public release notes to `.audit/release-notes.md` (ignored). Include download
   table, what changed, verification evidence and known limits.
4. Commit the tracked source. The tree must be clean and on `main`.
5. Run the release gate. It performs the full Check, rebuilds the desktop HUD, both APKs,
   installer, server ZIP and portable ZIP, runs the privacy audit on source + artifacts,
   validates SHA-256 sums, tags `v<version>`, pushes `main` and the tag, creates the Release
   and uploads the six assets:

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 `
     -Action Publish -ConfirmRelease -ReleaseNotesFile .audit\release-notes.md
   ```

   Use `-DryRun` first if you want to validate the release preconditions without pushing.
6. After success, verify the public release URL, the assets and the live update check, then
   report the URLs and hashes. If anything fails after the tag was pushed, report it; do not
   re-tag or overwrite the release.

## When something is wrong

- A failing test or audit is a stop sign. Report it, do not publish.
- Missing build prerequisites: report the exact error and ask the owner; do not bypass the
  build with stale artifacts.
- If the requested change would affect the live JARVIS, personal data, private services or
  a release that already exists, stop and ask.
