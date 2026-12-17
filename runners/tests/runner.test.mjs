// Self-contained tests for runners/dsh-runner.mjs.
//
// Run directly:  node runners/tests/runner.test.mjs
//
// A local fake hub records the protocol calls. A fake DSH script stands in for the real CLI.
// No network beyond 127.0.0.1, no real secrets and no real DSH are used. The runner talks to
// the fake hub over HTTP; the fake DSH is the only child process the runner launches.

import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const RUNNER = path.resolve(HERE, '..', 'dsh-runner.mjs');
const FAKE_DSH = path.join(HERE, 'fake-dsh.mjs');
const TEST_RUNNER_TOKEN = 'test-runner-token-not-a-real-secret';
const TEST_HUB_TOKEN = 'test-hub-token-not-a-real-secret';

function cleanBaseEnv() {
  const env = { ...process.env };
  for (const key of Object.keys(env)) {
    // Runner settings: tests set their own. DSH/FAKE_DSH vars could otherwise make the
    // runner inherit an active DSH session or fake mode from the developer's shell.
    // Provider credentials are removed so the fake DSH can never observe real keys.
    if (
      /^(JARVIS_|DSH_|RUNNER_|FAKE_DSH_|TASK_TIMEOUT_MS$)/.test(key)
      || /^(DEEPSEEK|OPENAI|OPENROUTER|GROQ|GEMINI|GOOGLE|ANTHROPIC)_/.test(key)
    ) {
      delete env[key];
    }
  }
  return env;
}

function killTree(child) {
  if (!child || child.exitCode !== null) return;
  if (process.platform === 'win32') {
    try {
      spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], {
        stdio: 'ignore',
        windowsHide: true,
        timeout: 5000,
      });
    } catch {
      // Best effort; child.kill below is the fallback.
    }
  }
  try { child.kill('SIGKILL'); } catch { /* already gone */ }
}

function runRunner(extraEnv, args = [], { timeoutMs = 30000 } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [RUNNER, ...args], {
      cwd: HERE,
      env: { ...cleanBaseEnv(), ...extraEnv },
      stdio: ['ignore', 'inherit', 'inherit'],
      windowsHide: true,
    });
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      killTree(child);
    }, timeoutMs);
    child.on('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.on('close', (code, signal) => {
      clearTimeout(timer);
      resolve({ code, signal, timedOut });
    });
  });
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let text = '';
    req.on('data', (chunk) => {
      text += chunk;
      if (text.length > 2 * 1024 * 1024) reject(new Error('test request body too large'));
    });
    req.on('end', () => {
      if (!text) return resolve({});
      try { resolve(JSON.parse(text)); } catch (error) { reject(error); }
    });
    req.on('error', reject);
  });
}

/**
 * Minimal fake of the hub's agent/runner API, matching core/server.mjs 0.1.0 shapes.
 * Accepted tokens are the runner token and the hub token (the real hub accepts both on
 * runner routes). Everything else gets 401.
 */
async function createFakeHub({ autoCancelMs = 0, agentEnabled = true } = {}) {
  const accepted = new Set([TEST_RUNNER_TOKEN, TEST_HUB_TOKEN]);
  const tasks = [];
  const requests = [];
  const claims = [];
  const notes = [];
  const results = [];
  const timers = new Set();
  let runnerSeenAt = null;
  let nextId = 1;

  function addTask(text) {
    const task = {
      id: `t${nextId}:${Date.now().toString(36)}`,
      text,
      status: 'queued',
      source: 'test',
      session: 'main',
      createdAt: new Date().toISOString(),
      startedAt: null,
      completedAt: null,
      runnerHost: null,
      activity: null,
      progress: [],
      transcript: '',
      result: null,
      error: null,
      cancelRequested: false,
    };
    nextId += 1;
    tasks.push(task);
    return task;
  }

  function send(res, status, payload) {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(payload));
  }

  function authorized(req) {
    return accepted.has(String(req.headers.authorization || '').replace(/^Bearer\s+/i, ''));
  }

  async function handle(req, res) {
    const url = new URL(req.url, 'http://127.0.0.1');
    const pathname = url.pathname;
    let status = 200;
    let payload;
    try {
      if (req.method === 'GET' && pathname === '/api/health') {
        payload = { ok: true, app: 'jarvis-community', version: '0.1.0-test', configured: true };
        return send(res, status, payload);
      }
      if (!pathname.startsWith('/api/')) {
        status = 404;
        payload = { ok: false, error: 'Not found' };
        return send(res, status, payload);
      }
      if (!authorized(req)) {
        status = 401;
        payload = { ok: false, error: 'Authentication required.' };
        return send(res, status, payload);
      }

      if (req.method === 'GET' && pathname === '/api/agent/tasks') {
        if (!agentEnabled) {
          status = 403;
          payload = { ok: false, error: 'Agent runners are disabled.' };
          return send(res, status, payload);
        }
        runnerSeenAt = new Date().toISOString();
        const queued = tasks.filter((task) => task.status === 'queued');
        payload = {
          ok: true,
          tasks: queued,
          paused: false,
          reason: null,
          queue: {
            running: tasks.filter((task) => task.status === 'running').length,
            waiting: queued.length,
          },
          recent: tasks.slice(-10).reverse(),
          now: new Date().toISOString(),
        };
        return send(res, 200, payload);
      }

      const taskMatch = pathname.match(/^\/api\/task\/([^/]+)(?:\/([a-z]+))?$/);
      if (taskMatch) {
        const id = decodeURIComponent(taskMatch[1]);
        const verb = taskMatch[2] || '';
        const task = tasks.find((item) => item.id === id);
        if (!task) {
          status = 404;
          payload = { ok: false, error: 'Task not found.' };
          return send(res, status, payload);
        }
        if (req.method === 'GET' && !verb) {
          payload = { ok: true, task };
          return send(res, 200, payload);
        }
        if (req.method === 'POST' && verb === 'claim') {
          if (task.status !== 'queued') {
            status = 409;
            payload = { ok: false, error: 'Task is not available to claim.' };
            return send(res, status, payload);
          }
          task.status = 'running';
          task.startedAt = new Date().toISOString();
          task.runnerHost = url.searchParams.get('host') || 'runner';
          claims.push({ id: task.id, host: task.runnerHost });
          if (autoCancelMs > 0) {
            const timer = setTimeout(() => {
              if (task.status === 'running') {
                task.status = 'cancelled';
                task.cancelRequested = true;
                task.completedAt = new Date().toISOString();
              }
            }, autoCancelMs);
            timers.add(timer);
          }
          payload = { ok: true, task };
          return send(res, 200, payload);
        }
        if (req.method === 'POST' && (verb === 'note' || verb === 'transcript' || verb === 'result')) {
          const body = await readBody(req);
          if (verb === 'note') {
            const note = {
              at: new Date().toISOString(),
              title: String(body.title || '').slice(0, 120),
              detail: String(body.detail || body.text || '').slice(0, 500),
            };
            task.activity = note;
            task.progress.push(note);
            notes.push({ id: task.id, ...note });
            payload = { ok: true, task };
            return send(res, 200, payload);
          }
          if (verb === 'transcript') {
            task.transcript = (task.transcript + '\n' + String(body.text || '')).trim().slice(-20000);
            payload = { ok: true, task };
            return send(res, 200, payload);
          }
          results.push({
            id: task.id,
            status: body.status,
            result: body.result,
            error: body.error,
            at: new Date().toISOString(),
          });
          // Mirror core/store.finishTask: a cancelled task stays cancelled; its cancel flag clears.
          if (task.status === 'cancelled') {
            task.cancelRequested = false;
          } else {
            task.status = ['done', 'failed', 'cancelled'].includes(body.status) ? body.status : 'failed';
            task.completedAt = new Date().toISOString();
            task.result = body.result == null ? null : String(body.result).slice(0, 20000);
            task.error = body.error == null ? null : String(body.error).slice(0, 4000);
          }
          payload = { ok: true, task };
          return send(res, 200, payload);
        }
        status = 404;
        payload = { ok: false, error: 'Unknown task action.' };
        return send(res, status, payload);
      }

      status = 404;
      payload = { ok: false, error: 'Unknown endpoint.' };
      return send(res, status, payload);
    } catch (error) {
      status = 400;
      payload = { ok: false, error: `bad request: ${error.message}` };
      return send(res, status, payload);
    } finally {
      requests.push({ method: req.method, pathname, status });
    }
  }

  const server = http.createServer((req, res) => { void handle(req, res); });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const address = server.address();
  const url = `http://127.0.0.1:${address.port}`;

  async function close() {
    for (const timer of timers) clearTimeout(timer);
    timers.clear();
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
  }

  return {
    url,
    tasks,
    requests,
    claims,
    notes,
    results,
    addTask,
    close,
    get seen() { return runnerSeenAt; },
  };
}

function makeFixture(prefix) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  return { dir, marker: path.join(dir, 'marker') };
}

function rmSafe(dir) {
  try { fs.rmSync(dir, { recursive: true, force: true }); } catch { /* best effort */ }
}

const tests = [];
function test(name, fn) {
  tests.push({ name, fn });
}

test('--help prints usage and exits 0 without any environment', async () => {
  const result = await runRunner({}, ['--help'], { timeoutMs: 10000 });
  assert.equal(result.timedOut, false, 'runner should exit on --help');
  assert.equal(result.code, 0);
});

test('--check verifies the endpoint/token, claims nothing, and accepts the hub-token fallback', async () => {
  const hub = await createFakeHub();
  try {
    hub.addTask('check me');
    let result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'check-runner',
    }, ['--check']);
    assert.equal(result.code, 0);
    assert.equal(hub.claims.length, 0, '--check must not claim');
    assert.equal(hub.tasks[0].status, 'queued');
    assert.ok(hub.requests.some((r) => r.method === 'GET' && r.pathname === '/api/agent/tasks'));
    assert.ok(hub.seen, 'the hub should record the runner poll');

    result = await runRunner({
      JARVIS_HUB_URL: `${hub.url}/api/agent/tasks/`,
      JARVIS_HUB_TOKEN: TEST_HUB_TOKEN,
      RUNNER_ID: 'fallback-runner',
    }, ['--check']);
    assert.equal(result.code, 0, 'full runner URL and JARVIS_HUB_TOKEN fallback should work');
    assert.equal(hub.claims.length, 0);
  } finally {
    await hub.close();
  }
});

test('a rejected token exits 3 without claiming or launching DSH', async () => {
  const hub = await createFakeHub();
  const fixture = makeFixture('jarvis-runner-token-test-');
  try {
    hub.addTask('not for this runner');
    const result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: 'wrong-token',
      RUNNER_ID: 'token-test',
      DSH_BIN: FAKE_DSH,
      FAKE_DSH_MODE: 'quick',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.code, 3);
    assert.equal(hub.claims.length, 0);
    assert.equal(hub.tasks[0].status, 'queued');
    assert.equal(fs.existsSync(`${fixture.marker}.args.json`), false, 'DSH must not start on auth failure');
  } finally {
    rmSafe(fixture.dir);
    await hub.close();
  }
});

test('--once claims, runs fake DSH, records progress, and posts a done result end-to-end', async () => {
  const hub = await createFakeHub();
  const fixture = makeFixture('jarvis-runner-success-test-');
  const taskText = 'Check the fake runner.\nSecond line with "quotes" & symbols.';
  try {
    const task = hub.addTask(taskText);
    const result = await runRunner({
      JARVIS_HUB_URL: `${hub.url}/api/agent/tasks`,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'test-runner',
      DSH_BIN: FAKE_DSH,
      DSH_PROFILE: 'headless',
      DSH_EXTRA_ARGS: '--patch "C:\\Program Files\\dsh\\overlay.yml"',
      RUNNER_POLL_SECONDS: '15',
      TASK_TIMEOUT_MS: '10000',
      FAKE_DSH_MODE: 'success',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.timedOut, false);
    assert.equal(result.code, 0);
    assert.equal(task.status, 'done');
    assert.equal(task.result, 'Fake DSH final answer.');
    assert.equal(task.runnerHost, 'test-runner');
    assert.equal(hub.claims.length, 1);
    assert.equal(hub.results.at(-1).status, 'done');
    assert.ok(task.progress.some((row) => row.title === 'DSH started'), 'start note expected');
    assert.ok(task.progress.some((row) => /working on it/.test(row.detail)), 'stderr progress note expected');

    const args = JSON.parse(fs.readFileSync(`${fixture.marker}.args.json`, 'utf8'));
    assert.deepEqual(args, [
      '--profile',
      'headless',
      '--patch',
      'C:\\Program Files\\dsh\\overlay.yml',
      '-',
    ], 'DSH must receive flags via an argument array and read the prompt from stdin');
    assert.equal(fs.readFileSync(`${fixture.marker}.stdin.txt`, 'utf8'), taskText);
    const childEnv = JSON.parse(fs.readFileSync(`${fixture.marker}.env.json`, 'utf8'));
    assert.deepEqual(childEnv, {
      runnerTokenPresent: false,
      hubTokenPresent: false,
      hubUrlPresent: false,
    }, 'DSH must not inherit the runner/hub credentials');
  } finally {
    rmSafe(fixture.dir);
    await hub.close();
  }
});

test('a non-zero DSH exit posts a failed result with the stderr tail', async () => {
  const hub = await createFakeHub();
  const fixture = makeFixture('jarvis-runner-fail-test-');
  try {
    const task = hub.addTask('fail this task');
    const result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'fail-runner',
      DSH_BIN: FAKE_DSH,
      TASK_TIMEOUT_MS: '10000',
      FAKE_DSH_MODE: 'fail',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.code, 1);
    assert.equal(task.status, 'failed');
    assert.match(task.error, /exited with code 7/);
    assert.match(task.error, /test failure detail/);
    assert.equal(hub.results.at(-1).status, 'failed');
  } finally {
    rmSafe(fixture.dir);
    await hub.close();
  }
});

test('TASK_TIMEOUT_MS kills a hanging DSH and posts a failed result', async () => {
  const hub = await createFakeHub();
  const fixture = makeFixture('jarvis-runner-timeout-test-');
  try {
    const task = hub.addTask('take too long');
    const result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'timeout-runner',
      DSH_BIN: FAKE_DSH,
      TASK_TIMEOUT_MS: '700',
      FAKE_DSH_MODE: 'sleep',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.code, 1);
    assert.equal(task.status, 'failed');
    assert.match(task.error, /timed out after/i);
    assert.equal(hub.results.at(-1).status, 'failed');
    // The fake would write this after ~1.8s if it survived; wait past that point.
    await new Promise((resolve) => { setTimeout(resolve, 1600); });
    assert.equal(fs.existsSync(`${fixture.marker}.finished`), false, 'the fake DSH child must have been killed');
  } finally {
    rmSafe(fixture.dir);
    await hub.close();
  }
});

test('hub-side cancellation stops the child and the runner reports cancelled', async () => {
  const hub = await createFakeHub({ autoCancelMs: 300 });
  const fixture = makeFixture('jarvis-runner-cancel-test-');
  try {
    const task = hub.addTask('cancel this task');
    const result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'cancel-runner',
      DSH_BIN: FAKE_DSH,
      TASK_TIMEOUT_MS: '10000',
      FAKE_DSH_MODE: 'sleep',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.code, 0);
    assert.equal(task.status, 'cancelled');
    assert.ok(hub.results.length >= 1, 'a cancellation result should be posted');
    assert.equal(hub.results.at(-1).status, 'cancelled');
    await new Promise((resolve) => { setTimeout(resolve, 1600); });
    assert.equal(fs.existsSync(`${fixture.marker}.finished`), false, 'the fake DSH child must have been killed');
  } finally {
    rmSafe(fixture.dir);
    await hub.close();
  }
});

test('Windows npm dsh.cmd shim is resolved to its Node entry point without a shell', async () => {
  if (process.platform !== 'win32') {
    console.log('SKIP: Windows shim test only runs on Windows');
    return;
  }
  const hub = await createFakeHub();
  const fixture = makeFixture('jarvis-runner-shim-test-');
  const shimRoot = makeFixture('jarvis-runner-shim-pkg-');
  try {
    const pkgRoot = path.join(shimRoot.dir, 'node_modules', '@deepseek-ai', 'dsh');
    fs.mkdirSync(path.join(pkgRoot, 'lib'), { recursive: true });
    fs.writeFileSync(path.join(pkgRoot, 'package.json'), JSON.stringify({
      name: '@deepseek-ai/dsh',
      version: '0.0.0-test',
      type: 'module',
    }), 'utf8');
    fs.copyFileSync(FAKE_DSH, path.join(pkgRoot, 'lib', 'bin.js'));
    const shim = path.join(shimRoot.dir, 'dsh.cmd');
    fs.writeFileSync(shim, [
      '@ECHO off',
      'SET dp0=%~dp0',
      'node "%dp0%\\node_modules\\@deepseek-ai\\dsh\\lib\\bin.js" %*',
      '',
    ].join('\r\n'), 'utf8');

    const task = hub.addTask('run through the Windows shim');
    const result = await runRunner({
      JARVIS_HUB_URL: hub.url,
      JARVIS_RUNNER_TOKEN: TEST_RUNNER_TOKEN,
      RUNNER_ID: 'shim-runner',
      DSH_BIN: shim,
      TASK_TIMEOUT_MS: '10000',
      FAKE_DSH_MODE: 'quick',
      FAKE_DSH_MARKER: fixture.marker,
    }, ['--once']);
    assert.equal(result.code, 0);
    assert.equal(task.status, 'done');
    assert.equal(task.result, 'Fake DSH quick answer.');
    assert.equal(hub.claims.length, 1);
  } finally {
    rmSafe(fixture.dir);
    rmSafe(shimRoot.dir);
    await hub.close();
  }
});

const watchdog = setTimeout(() => {
  console.error('test suite timed out');
  process.exit(1);
}, 120000);
if (typeof watchdog.unref === 'function') watchdog.unref();

const failures = [];
for (const item of tests) {
  const started = Date.now();
  try {
    await item.fn();
    console.log(`PASS  ${item.name} (${Date.now() - started}ms)`);
  } catch (error) {
    failures.push({ name: item.name, error });
    console.error(`FAIL  ${item.name} (${Date.now() - started}ms)`);
    console.error(error && error.stack ? error.stack : String(error));
  }
}
clearTimeout(watchdog);

if (failures.length) {
  console.error(`\n${failures.length} of ${tests.length} test(s) failed.`);
  process.exit(1);
}
console.log(`\nAll ${tests.length} tests passed.`);
process.exit(0);
