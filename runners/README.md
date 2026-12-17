# Optional DSH runner

JARVIS Community can queue long-running work for an **external runner**. The hub does not
run agent tools itself: it stores tasks, and a runner you control polls for them and reports
results. The hub, its chat, Home Assistant, voice and phone apps all work without any runner.

This directory contains one optional runner: a small Node.js client that runs tasks through
the local **DSH** CLI (`@deepseek-ai/dsh`) in headless mode. It is a DSH-specific runner.

- **DSH is not installed or bundled here.** This runner requires a working DSH installation on
  the runner machine, with its own profile, model/provider credentials, tools and sandbox.
  The hub's AI provider key is never sent to the runner and the runner does not configure DSH.
- **The runner is not required.** Other runners (in any language) can implement the small HTTP
  protocol in [`EXTERNAL-RUNNER-PROTOCOL.md`](EXTERNAL-RUNNER-PROTOCOL.md). They can be on the
  same machine or on another machine that can reach the hub.
- **No npm dependencies** are needed for the runner itself. Node.js 22 or newer is required.

## Requirements

| Where | Requirement |
|---|---|
| Hub | JARVIS Community 0.1.0 or newer, configured, with **Agents** enabled. |
| Hub network | The runner must be able to reach the hub's runner URL. A runner on another machine needs a LAN/VPN/public address, not just `127.0.0.1`. |
| Runner machine | Node.js 22+ on `PATH`; outbound HTTP(S) to the hub. No inbound port is needed on the runner. |
| DSH | DSH installed and configured for the same OS user that runs this process. Verify it runs headless once before wiring the runner. See [DSH prerequisite](#dsh-prerequisite). |
| Token | The **runner token** from Settings -> Agents. Keep it secret. |

## 1. Enable the hub side

1. Complete hub setup. In the setup wizard's **Agent runners** step you can enable runners; if
   you do, the completion screen shows a runner token. You can also enable or inspect this later.
2. In the hub UI open **Settings -> Agents**. Turn on **Enable agent runners** if it is off.
3. Copy the **Runner URL** and the **Runner token** shown there. The runner accepts either the
   hub base URL (for example `http://127.0.0.1:8099`) or the full runner URL
   (`http://127.0.0.1:8099/api/agent/tasks`). Copying the displayed Runner URL is fine.
4. If the runner is on another machine, open **Settings -> Network** and make the hub reachable
   from that machine (allow network devices and/or set a hub address, or put the hub behind a
   reverse proxy/VPN). The default bind is localhost only.
5. Queue work in the **Agents** tab, or ask chat to delegate a task when Agents is enabled.
   Tasks wait in the queue until a runner claims them.

**Runner token scope.** The runner token can list queued tasks and claim/note/transcript/result
for tasks. It cannot read chat, settings or memory, queue new tasks, or cancel a task. The full
hub token also works on runner endpoints, but it has all owner privileges; use it only as a
fallback and prefer the runner token.

**Rotating the token.** Use **Settings -> Agents -> Rotate runner token** if the token is ever
exposed. The old runner token stops working immediately. Update the runner's env file and
restart the runner. Rotating the runner token does not invalidate the hub token.

## 2. Prepare the runner machine

### DSH prerequisite

Install DSH using its own instructions and configure a model/provider for the user that will
run this service. DSH profiles live under the user's DSH home; a different service account or
`SYSTEM` will usually not see the same profile or credentials. Confirm a task works manually,
for example:

```sh
dsh --profile headless "Reply with OK."
```

The runner targets the current DSH headless CLI, which reads the task from stdin when passed a
lone `-` (it invokes `dsh --profile <profile> [extra options] -` and writes the prompt to
stdin). It does not use `--json`. If your DSH version differs, check the headless help and run
the manual command above before relying on the runner.

DSH's model/provider, API keys, tool permissions and sandbox are **yours to configure**. The
hub does not provide them, and in this release the hub has no interactive tool-approval loop for
runners. Headless mode is one task per invocation; each hub task gets a fresh DSH session.

### Configure the runner

Copy this `runners/` directory to the runner machine (or just `dsh-runner.mjs` plus
`.env.example`). Keep the structure if you want the example service files. Then:

```sh
cd jarvis-community
cp runners/.env.example runners/.env
# edit runners/.env: set JARVIS_HUB_URL and JARVIS_RUNNER_TOKEN
node --env-file=runners/.env runners/dsh-runner.mjs --check
```

`runners/.env` is ignored by the repository's `.gitignore`. Never commit it, and keep it
readable only by the runner account.

`--check` verifies the URL, the token and that agents are enabled, prints queue counts, and
**claims nothing**. It does not need DSH. It does mark this runner as "seen" on the hub.

To run one queued task and exit (useful for a first test):

```sh
node --env-file=runners/.env runners/dsh-runner.mjs --once
```

To poll forever and process tasks one at a time:

```sh
node --env-file=runners/.env runners/dsh-runner.mjs
```

Start the runner from the directory you want DSH to treat as the workspace (its invoking
directory is DSH's default workspace root), or configure DSH's own working directory. On
Windows, use the same commands in PowerShell; Node's `--env-file` flag is built in.

### Environment variables

| Variable | Default | Meaning |
|---|---|---|
| `JARVIS_HUB_URL` | *(required)* | Hub base URL, or the full `/api/agent/tasks` URL. A trailing slash is tolerated. Credentials in the URL are rejected. |
| `JARVIS_RUNNER_TOKEN` | *(empty)* | Runner token from Settings -> Agents. Required unless `JARVIS_HUB_TOKEN` is set. |
| `JARVIS_HUB_TOKEN` | *(empty)* | Fallback only: full hub token. Used only when `JARVIS_RUNNER_TOKEN` is empty. Has full hub privileges. |
| `DSH_BIN` | `dsh` | DSH executable or JS entry point. On Windows, an npm `dsh.cmd` shim is resolved to its Node entry point. You can also point it at `dsh.exe` or `...\node_modules\@deepseek-ai\dsh\lib\bin.js`. |
| `DSH_PROFILE` | `headless` | DSH profile to boot. Use a custom headless-style profile only if you created one. |
| `DSH_EXTRA_ARGS` | *(empty)* | Extra DSH options, whitespace-separated; single or double quotes group a value. Put launcher options such as `--patch` before app options. Do not include the prompt, `--json`, `--profile` or short-circuit options such as `--help`; the runner rejects those. |
| `RUNNER_ID` | hostname | Identity sent to the hub on polls/claims. Use distinct IDs for multiple runners. |
| `RUNNER_POLL_SECONDS` | `15` | Seconds between queue polls. |
| `TASK_TIMEOUT_MS` | `900000` | Per-task timeout (15 minutes). On timeout the DSH process tree is stopped and the task is reported failed. |

The prompt is never put in `DSH_EXTRA_ARGS` or a shell command line. The runner writes the
task text to a temporary file, passes `-` to DSH, and DSH reads that file through stdin. The
DSH child also does **not** inherit `JARVIS_RUNNER_TOKEN`, `JARVIS_HUB_TOKEN` or
`JARVIS_HUB_URL`, and DSH session-identity variables are cleared so a runner started from
inside a DSH shell does not attach to that session.

**One DSH-session caveat:** DSH itself exports variables such as `DSH_PROFILE` inside its own
sessions, and this runner also uses `DSH_PROFILE` as its configuration setting. If you start
the runner from inside a DSH session, that inherited value can select the wrong profile; the
runner prints a warning when it detects DSH session variables. Start runners from a clean
shell/service (recommended), or explicitly unset inherited `DSH_*` variables / set
`DSH_PROFILE` in the invoking environment. Node's `--env-file` does **not** override variables
already exported by the parent shell, so a `DSH_PROFILE` line in `runners/.env` will not beat
an inherited value. The DSH child is always started with the profile passed on its command
line, not from its inherited environment.

Example extra argument (a DSH overlay patch file):

```sh
DSH_EXTRA_ARGS=--patch "C:\Jarvis\dsh\agents-local.yml"
```

### Exit codes and status

| Code | Meaning |
|---|---|
| `0` | Task done/cancelled, `--check` OK, or no queued task in `--once` mode. |
| `1` | Task failed/timed out, or the hub could not be reached/`--check` failed. |
| `2` | Configuration or usage error (missing URL/token, bad value, DSH not found). |
| `3` | Token rejected or agent runners disabled. |
| `130` | Interrupted by SIGINT/SIGTERM. A running task is stopped and reported cancelled. |

The runner logs task IDs and outcomes, never the token. A task that exits 0 but prints no
final answer is reported **failed**, not done.

## 3. Running as a service

A runner only makes outbound HTTP(S) requests to the hub. No inbound port is required. Use a
dedicated user/account and a directory it can read/write; give DSH only the permissions it
needs.

### Linux (systemd)

A starter unit is in [`examples/jarvis-dsh-runner.service`](examples/jarvis-dsh-runner.service).
Edit the user, paths and WorkingDirectory, put the env file at a mode-600 location, then:

```sh
sudo install -d -m 700 /etc/jarvis-runner
sudo install -m 600 runners/.env /etc/jarvis-runner/runner.env
sudo cp runners/examples/jarvis-dsh-runner.service /etc/systemd/system/jarvis-dsh-runner.service
sudo systemctl daemon-reload
sudo systemctl enable --now jarvis-dsh-runner
journalctl -u jarvis-dsh-runner -f
```

Run the service as the user whose DSH profile and model credentials are configured. If a
private CA is needed for an HTTPS hub, set `NODE_EXTRA_CA_CERTS` in the unit.

### Windows (Task Scheduler)

A wrapper example is in [`examples/jarvis-dsh-runner.cmd`](examples/jarvis-dsh-runner.cmd). It
loads the env file with `node --env-file` and redirects the runner log; it contains no secrets.
Edit its paths, copy `dsh-runner.mjs` beside it, then register a task that runs as the same user
who configured DSH (At logon is simplest; "Run whether user is logged on or not" also needs the
user's profile and password). For example:

```powershell
$action = New-ScheduledTaskAction -Execute 'C:\ProgramData\JarvisRunner\jarvis-dsh-runner.cmd'
$trigger = New-ScheduledTaskTrigger -AtLogOn
Register-ScheduledTask -TaskName 'JARVIS DSH runner' -Action $action -Trigger $trigger `
  -Description 'Polls the JARVIS hub for agent tasks and runs them through local DSH.' -Force
```

Do not embed the token in the task action; keep it in the ACL-restricted env file. Running as
`SYSTEM` usually means DSH has no user profile or model login. If the hub is on another machine,
confirm the Runner URL is reachable from that machine before starting the task.

## 4. Limits and safety

- **DSH can execute tools and commands.** The runner does not sandbox DSH and the hub has no
  interactive runner approval in this release. Treat anyone who can queue tasks on the hub as
  able to direct DSH within its configured permissions. Run DSH with its own sandbox/allowlist
  and use a dedicated runner account, container or VM with only the files and network access
  it needs.
- **Connect only to a hub you control.** The runner token can read queued task text and claim
  tasks. Use HTTPS or a trusted LAN/VPN; avoid exposing the hub to the public internet without
  TLS and access control.
- **One task at a time per runner.** Additional runners may poll the same hub; task claiming is
  atomic, so only one wins a task. Distinct `RUNNER_ID`s make it easier to see who claimed what.
- **A crashed runner can leave a task "running".** The hub has no automatic requeue. Cancel
  that task in the hub (owner UI) and queue a new one. `--once` and the polling loop report
  failures; the hub does not retry failed tasks.
- **No conversation continuity.** DSH headless runs one fresh session per task. The runner
  passes only the task text; hub chat history, memory and tools are not given to DSH.
- **Progress notes are stored on the hub.** The runner sends the start, short stderr-derived
  progress lines, and a 30-second "still running" heartbeat. Treat task text, notes and results
  as data visible to the hub owner. The hub caps result text at 20,000 characters, errors at
  4,000 and note detail at 500.
- **Token rotation disconnects the runner.** A revoked token causes the next poll to exit with
  code 3; update the env file and restart. A token rotated during a running task may prevent
  the final result from being recorded; cancel/re-queue as needed.
- **DSH version compatibility is your check.** The runner invokes the documented headless
  interface and reads only the final answer from stdout; `--json` is intentionally rejected.
  Verify your installed DSH version with the manual command above.

## 5. Tests

```sh
node runners/tests/runner.test.mjs
```

The test script is self-contained and uses a local fake hub (bound to `127.0.0.1`) and a fake
DSH script, not the real DSH or any owner service. It covers: `--help`, `--check` (including
the full-URL form and hub-token fallback), token rejection, a successful end-to-end task with
argument/stdin and credential-isolation checks, non-zero failure with stderr, timeout/kill,
hub-side cancellation/kill, and Windows npm `dsh.cmd` resolution. It prints one `PASS`/`FAIL`
line per case and exits non-zero if any fail.

The repository tests use a fake DSH. **Real DSH execution, the systemd unit and the Windows
scheduled task are not exercised by this test suite** — verify those on your runner machine.

See [`EXTERNAL-RUNNER-PROTOCOL.md`](EXTERNAL-RUNNER-PROTOCOL.md) for the generic HTTP protocol
that other runners can implement.
