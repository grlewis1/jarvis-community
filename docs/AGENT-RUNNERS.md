# Agents and runners

Agent work is optional. The hub can queue tasks; a **runner** on this or another machine
claims them, executes them with its own tools/models, reports progress and posts the
result. The hub itself never runs a shell command or installs an agent engine.

Two ways to create a task:

- In the HUD's **Agents** panel, enter the task text and queue it.
- Ask JARVIS in chat (e.g. "delegate this to the agent…"). The model has a
  `delegate_to_agent` tool when agents are enabled. This queues a task; the assistant
  should say it is queued, not that it is done.

## Configure it during setup

In the setup wizard's **Agent runners** step, tick **Enable agent runners**. After setup
(and in **Settings → Agents**) the hub shows:

- **Runner endpoint** — the hub's base URL plus `/api/agent/tasks`.
- **Runner token** — a separate 64-hex credential. It can poll/claim tasks and post
  progress/results; it cannot read settings, change the hub, or call Home Assistant.
- **Rotate runner token** — invalidates old runners.

The runner can be on another machine. It needs HTTP(S) reachability to the hub and the
runner token. No inbound access to the runner is required: it polls the hub. On a
LAN-only hub, use it on the same LAN or connect via a VPN/TLS address; do not expose the
hub to the public internet just to run an agent.

## Included DSH runner

The `runners/` folder contains an optional runner that uses the **DSH** CLI that is
already installed on the runner machine:

- Start it with environment variables for hub URL, runner token and (optionally) DSH
  binary/profile.
- It runs `dsh headless` with the task prompt, captures the result, and posts it back.
- **DSH is not bundled.** You need your own DSH installation and its model/provider
  configuration. The runner machine's DSH setup is what determines which model or
  profile is used. Agent work is not sent to the hub's chat provider by the hub.
- Run it under an account with only the access you intend; a runner can execute code
  and use the tools its DSH profile permits.

See [runners/README.md](../runners/README.md) for the exact command, env vars and
troubleshooting, and [EXTERNAL-RUNNER-PROTOCOL.md](../runners/EXTERNAL-RUNNER-PROTOCOL.md)
if you want to implement a runner in another language or use a different agent runtime.

## Protocol summary

All runner calls use `Authorization: Bearer <runner-token>` (or the hub token; prefer the
scoped runner token). JSON shapes; errors are non-2xx with `{ok:false,error}`.

| Call | Purpose |
|---|---|
| `GET /api/agent/tasks?host=<runner-id>` | list queued tasks, queue counts, paused flag |
| `POST /api/task/<id>/claim?host=<runner-id>` | take a queued task (409 if unavailable) |
| `POST /api/task/<id>/note` | progress: `{title?, detail?}` |
| `POST /api/task/<id>/transcript` | append transcript text |
| `POST /api/task/<id>/result` | `{status:"done"|"failed"|"cancelled", result?, error?}` |
| `GET /api/task/<id>` | read task state (runner or hub token) |

Completed/failed tasks send a notification to the paired phone and show in the HUD.
Task statuses are `queued`, `running`, `done`, `failed`, `cancelled`. If you cancel a
task from the HUD/phone, a running runner is not forcibly killed; it should treat the
task as cancelled, and late results are ignored where possible.

**Permissions:** this community edition has no interactive runner approval flow. The
runner should use its own sandbox/permissions; do not give it access to data or systems
you would not let a local process use. Treat the runner token as high-value.

## DSH runner configuration (quick reference)

```text
JARVIS_HUB_URL=http://<hub>:8099
JARVIS_RUNNER_TOKEN=<token from Settings → Agents>
DSH_BIN=dsh
DSH_PROFILE=          # optional
DSH_EXTRA_ARGS=       # optional, space-separated
RUNNER_ID=my-pc
RUNNER_POLL_SECONDS=15
TASK_TIMEOUT_MS=900000
```

Run once: `node runners/dsh-runner.mjs --once`; run continuously:
`node runners/dsh-runner.mjs`; check auth/endpoint: `node runners/dsh-runner.mjs --check`.
Use a process manager (systemd, Task Scheduler, etc.) to keep it running. The runner
does not need to run on the hub host.

## Limits

- The hub's queue is in-memory/file-backed and intended for single-user testing.
- One runner at a time is enough for the test build; the claim endpoint prevents two
  runners taking the same queued task.
- No remote shell approval cards; the runner is trusted infrastructure.
- Agent results are text. No file upload/download API is included. If a runner needs
  files, arrange that on the runner machine itself.
- Runner tokens are separate from the hub token but still grant task execution; rotate
  them if a runner host is compromised. Rotating the hub token also invalidates old
  clients but does not change the runner token.
- Agent tasks do not have access to the hub's Home Assistant tools; only chat does.

See [Security and privacy](SECURITY-PRIVACY.md) for how to isolate a runner.
