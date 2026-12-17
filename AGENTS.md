# JARVIS Community maintainer instructions

These are the working rules for a coding/agent session in this repository. They apply to
JARVIS itself when asked to improve or maintain the project. `docs/AGENT-RUNNERS.md` is
product documentation about the runner feature and is not this policy.

## Scope and safety

- This repository is the **maintainer working copy** of JARVIS Community. Never edit the
  owner's live JARVIS installation (the hub/service/data directories) for maintenance work.
  Work here or in a dedicated maintainer checkout.
- If this workspace has a dedicated maintainer checkout (for example
  `jarvis-community-maintainer`), do the work there rather than in another copy. If there is
  no such checkout, this repository is the working copy.
- Keep changes to the request. Do not redesign the product, weaken tests, or add unrelated
  skills/plugins as part of a maintenance task.
- Never copy owner personal data, credentials, tokens, keys, private endpoints, `.audit/`,
  `GITHUB-DETAILS.local.env`, `dist/` or test data into a commit or public artifact.
- The community mobile signing keystore lives only in the ignored `.audit/` folder. Never
  print, move or commit it.

## Workflow

1. Load the `jarvis-maintenance` skill and read `docs/MAINTAINING.md`, `PROJECT-PLAN.md` and
   the last entries of `PROJECT-LOG.md`.
2. Make the requested change locally. Use the existing project's tools and tests.
3. Before reporting work as done, run:
   `powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Check`
4. For a release request, bump the version and update the homepage/docs/release notes,
   commit the source, and run
   `powershell -ExecutionPolicy Bypass -File scripts\jarvis-maintain.ps1 -Action Publish -ConfirmRelease -ReleaseNotesFile .audit\release-notes.md`.
   That runs a full rebuild/tests/audit before it pushes.

## GitHub guard

- **Never push, tag or create/update a GitHub Release unless the owner explicitly asks for a
  release.** Local edits, local commits, tests and builds are allowed without that request.
- Publishing is only allowed through `scripts/jarvis-maintain.ps1 -Action Publish
  -ConfirmRelease`. Never run `git push`, `git tag`, force-push, move a tag, or call the
  GitHub API directly to publish.
- Never bypass the pre-push hook. Do not set `JARVIS_RELEASE_APPROVED` yourself.
- The gate rebuilds the desktop HUD, both APKs, the installer, server and portable ZIP,
  runs tests, checks the privacy audit and verifies SHA-256 sums before publishing.
- If a command or build fails, report the exact failure and do not publish. Do not weaken
  tests to make a gate pass.
- A release must never overwrite an existing tag or Release. If a previous release is
  broken, report it and wait for the owner; do not rewrite history.
