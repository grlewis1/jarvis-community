#!/usr/bin/env node
// JARVIS Community optional DSH runner.
//
// Polls a JARVIS Community hub for queued agent tasks and runs each one through a local
// `dsh --profile headless` invocation. DSH, its profiles/models and its sandbox are external
// prerequisites: this file installs nothing and never carries a model key.
//
// Node.js >= 22, no npm dependencies. See README.md and EXTERNAL-RUNNER-PROTOCOL.md.

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';

const VERSION = '0.1.0';
const MIN_NODE_MAJOR = 22;
const REQUEST_TIMEOUT_MS = 15000;
const PROGRESS_TICK_MS = 1000;
const NOTE_MIN_GAP_MS = 2000;
const HEARTBEAT_MS = 30000;
const KILL_WAIT_MS = 6000;
const RESULT_LIMIT = 20000;
const ERROR_LIMIT = 4000;
const NOTE_TITLE_LIMIT = 120;
const NOTE_DETAIL_LIMIT = 500;
const OUTPUT_READ_LIMIT = 2 * 1024 * 1024;

const control = {
  shutdown: false,
  signalName: '',
  abort: new AbortController(),
  killActive: null,
};

class RunnerError extends Error {
  constructor(message, exitCode = 1) {
    super(message);
    this.name = 'RunnerError';
    this.exitCode = exitCode;
  }
}

function log(...args) {
  console.log(new Date().toISOString(), '[dsh-runner]', ...args);
}

function warn(...args) {
  console.warn(new Date().toISOString(), '[dsh-runner]', ...args);
}

let lastProgressWarnAt = 0;
function warnProgress(message) {
  const now = Date.now();
  if (now - lastProgressWarnAt < 30000) return;
  lastProgressWarnAt = now;
  warn(message);
}

function capText(value, max) {
  const text = String(value ?? '');
  if (text.length <= max) return text;
  const marker = `\n[truncated; ${text.length} chars total]`;
  const room = Math.max(0, max - marker.length);
  return text.slice(0, room) + marker;
}

function formatSeconds(ms) {
  const seconds = ms / 1000;
  return Number.isInteger(seconds) ? `${seconds}s` : `${seconds.toFixed(1)}s`;
}

function stripAnsi(text) {
  // CSI and other common terminal escape sequences.
  return String(text ?? '')
    .replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    .replace(/\u001b\][^\u0007]*(?:\u0007|\u001b\\)/g, '');
}

function hubErrorText(response) {
  if (response && response.json && typeof response.json.error === 'string' && response.json.error.trim()) {
    return response.json.error.trim().slice(0, 240);
  }
  if (response && typeof response.status === 'number') return `HTTP ${response.status}`;
  return 'unknown error';
}

function authMessage(response) {
  if (response.status === 401) {
    return 'Hub rejected the runner token or agent runners are disabled (HTTP 401). Check that Agents is enabled in Settings -> Agents and that JARVIS_RUNNER_TOKEN matches; if the token was rotated, copy the new one and restart the runner.';
  }
  return `Hub refused the runner request (HTTP 403): ${hubErrorText(response)}. Agent runners may be disabled in Settings -> Agents.`;
}

function parseCli(argv) {
  const opts = { help: false, once: false, check: false };
  for (const arg of argv) {
    if (arg === '--help' || arg === '-h') opts.help = true;
    else if (arg === '--once') opts.once = true;
    else if (arg === '--check') opts.check = true;
    else throw new RunnerError(`Unknown argument: ${arg}\nRun with --help for usage.`, 2);
  }
  if (opts.once && opts.check) throw new RunnerError('Use either --once or --check, not both.', 2);
  return opts;
}

function printHelp() {
  console.log(`JARVIS Community DSH runner ${VERSION}

Polls a JARVIS Community hub for queued agent tasks and runs each one through the local
DSH CLI in headless mode. DSH is not bundled: install and configure DSH (including its
own model/provider and permissions) on this machine before using this runner.

Usage:
  node dsh-runner.mjs              Poll forever and process tasks one at a time
  node dsh-runner.mjs --once       Claim and process at most one queued task, then exit
  node dsh-runner.mjs --check      Verify the hub URL and token, print queue status, claim nothing
  node dsh-runner.mjs --help       Show this help

Environment:
  JARVIS_HUB_URL        Hub base URL (required), for example http://127.0.0.1:8099 or
                        https://hub.example. A full .../api/agent/tasks URL is also accepted.
  JARVIS_RUNNER_TOKEN   Runner token from Settings -> Agents (required unless the fallback is set).
  JARVIS_HUB_TOKEN      Fallback hub token, used only when JARVIS_RUNNER_TOKEN is empty. It has
                        full hub privileges; prefer the runner token.
  DSH_BIN               DSH executable or JS entry point (default: dsh). On Windows, the npm
                        dsh.cmd shim is resolved to its Node entry point without a shell.
  DSH_PROFILE           DSH profile to boot (default: headless). If started from inside a DSH
                        session, set this explicitly or the inherited profile may be used.
  DSH_EXTRA_ARGS        Extra DSH options, whitespace-separated; double/single quotes group a
                        value. Example: --patch "C:\\path\\to\\overlay.yml". The task prompt is
                        never accepted here; it is sent to DSH on stdin.
  RUNNER_ID             Runner identity sent to the hub (default: hostname).
  RUNNER_POLL_SECONDS   Seconds between queue polls (default: 15).
  TASK_TIMEOUT_MS       Per-task timeout in milliseconds (default: 900000 = 15 minutes).

Exit codes:
  0    completed / cancelled task, or no task in --once mode
  1    runtime failure: task failed, timed out, or --check could not reach the hub
  2    configuration or usage error
  3    token rejected or agent runners disabled
  130  interrupted by SIGINT/SIGTERM

The runner posts progress notes and the final result to the hub. This edition has no
interactive runner approval: DSH's own tools run under whatever permissions and sandbox
you gave DSH. The DSH child does not receive the hub runner token.`);
}

function normalizeHubBase(raw) {
  let url;
  try {
    url = new URL(String(raw || '').trim());
  } catch {
    throw new RunnerError('JARVIS_HUB_URL is not a valid URL. Use e.g. http://127.0.0.1:8099.', 2);
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new RunnerError('JARVIS_HUB_URL must start with http:// or https://.', 2);
  }
  if (url.username || url.password) {
    throw new RunnerError('JARVIS_HUB_URL must not contain credentials; use JARVIS_RUNNER_TOKEN.', 2);
  }
  url.hash = '';
  url.search = '';
  let pathname = url.pathname.replace(/\/+$/, '');
  // Accept the exact runner URL shown by the hub as well as the hub base.
  pathname = pathname.replace(/\/api\/agent\/tasks$/i, '');
  pathname = pathname.replace(/\/+$/, '');
  url.pathname = pathname || '/';
  return url.toString().replace(/\/+$/, '');
}

function readPositiveNumber(raw, fallback, name) {
  const text = raw === undefined || raw === null ? '' : String(raw).trim();
  if (!text) return fallback;
  const value = Number(text);
  if (!Number.isFinite(value) || value <= 0) {
    throw new RunnerError(`${name} must be a positive number.`, 2);
  }
  return value;
}

function splitExtraArgs(raw) {
  const text = String(raw || '');
  const out = [];
  let current = '';
  let quote = '';
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (quote) {
      if (ch === quote) quote = '';
      else current += ch;
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (/\s/.test(ch)) {
      if (current) {
        out.push(current);
        current = '';
      }
    } else {
      current += ch;
    }
  }
  if (quote) throw new RunnerError('DSH_EXTRA_ARGS has an unmatched quote.', 2);
  if (current) out.push(current);
  return out;
}

function validateExtraArgs(args) {
  const forbidden = new Set([
    '--json',
    '--profile',
    '--help',
    '-h',
    '--version',
    '-V',
    '--dump-config',
    '--dump-default-config',
    '--dump-config-schema',
    '--from-default-profile',
    'plugin',
    '--',
  ]);
  for (const arg of args) {
    if (forbidden.has(arg) || arg.startsWith('--profile=') || arg.startsWith('--from-default-profile=')) {
      throw new RunnerError(
        `DSH_EXTRA_ARGS must contain only DSH options for the task run; "${arg}" is not allowed. ` +
        'Do not put the prompt, --json, or another profile in DSH_EXTRA_ARGS.',
        2,
      );
    }
  }
}

function readConfig(env) {
  const rawUrl = String(env.JARVIS_HUB_URL || '').trim();
  if (!rawUrl) {
    throw new RunnerError('JARVIS_HUB_URL is not set. Copy the hub URL from Settings -> Agents.', 2);
  }
  const hubBase = normalizeHubBase(rawUrl);
  const runnerToken = String(env.JARVIS_RUNNER_TOKEN || '').trim();
  const hubToken = String(env.JARVIS_HUB_TOKEN || '').trim();
  const token = runnerToken || hubToken;
  if (!token) {
    throw new RunnerError('No runner token. Set JARVIS_RUNNER_TOKEN (or JARVIS_HUB_TOKEN as a fallback).', 2);
  }
  const dshBin = String(env.DSH_BIN || '').trim() || 'dsh';
  const dshProfile = String(env.DSH_PROFILE || '').trim() || 'headless';
  if (!/^[A-Za-z0-9._-]+$/.test(dshProfile)) {
    throw new RunnerError('DSH_PROFILE must contain only letters, digits, dot, dash or underscore.', 2);
  }
  const extraArgs = splitExtraArgs(env.DSH_EXTRA_ARGS || '');
  validateExtraArgs(extraArgs);
  const pollSeconds = readPositiveNumber(env.RUNNER_POLL_SECONDS, 15, 'RUNNER_POLL_SECONDS');
  const timeoutMs = readPositiveNumber(env.TASK_TIMEOUT_MS, 15 * 60 * 1000, 'TASK_TIMEOUT_MS');
  const runnerId = String(env.RUNNER_ID || os.hostname() || 'runner').trim().slice(0, 100) || 'runner';
  return {
    hubBase,
    token,
    tokenKind: runnerToken ? 'runner' : 'hub',
    usingFallbackToken: !runnerToken,
    runnerId,
    pollMs: Math.max(100, Math.round(pollSeconds * 1000)),
    timeoutMs,
    dshBin,
    dshProfile,
    extraArgs,
  };
}

function isFile(file) {
  try {
    return fs.statSync(file).isFile();
  } catch {
    return false;
  }
}

function findExecutable(setting) {
  const value = String(setting || '').trim();
  if (!value) return null;
  const hasSeparator = value.includes('/') || value.includes('\\') || path.isAbsolute(value);
  if (hasSeparator) {
    const resolved = path.resolve(value);
    return isFile(resolved) ? resolved : null;
  }
  const pathVar = process.env.PATH || process.env.Path || '';
  const dirs = pathVar.split(path.delimiter)
    .map((item) => item.replace(/^"|"$/g, ''))
    .filter(Boolean);
  const hasExt = Boolean(path.extname(value));
  if (process.platform === 'win32') {
    const pathext = (process.env.PATHEXT || '.COM;.EXE;.BAT;.CMD')
      .split(';').map((item) => item.trim()).filter(Boolean);
    for (const dir of dirs) {
      const names = hasExt ? [value] : pathext.map((ext) => value + ext);
      for (const name of names) {
        const candidate = path.join(dir, name);
        if (isFile(candidate)) return candidate;
      }
    }
    return null;
  }
  for (const dir of dirs) {
    const candidate = path.join(dir, value);
    if (isFile(candidate)) return candidate;
  }
  return null;
}

/**
 * npm's Windows launcher is a .cmd shim that runs a Node entry point. Find that entry so the
 * runner can call node directly and keep every argument out of cmd.exe's shell parsing.
 */
function findNodeEntryFromShim(shimPath) {
  let text;
  try {
    text = fs.readFileSync(shimPath, 'utf8');
  } catch {
    return null;
  }
  const dir = path.dirname(shimPath);
  const candidates = [];
  const relativeRe = /["']?((?:%dp0%|%~dp0)[^"'\r\n]*?\.(?:m?js|cjs))["']?/gi;
  for (const match of text.matchAll(relativeRe)) {
    const rel = match[1]
      .replace(/^%(?:~)?dp0%/i, '')
      .replace(/^%~dp0/i, '')
      .replace(/^[\\/]+/, '');
    candidates.push(path.join(dir, rel));
  }
  const absoluteRe = /["']([A-Za-z]:\\[^"'\r\n]*?\.(?:m?js|cjs))["']/g;
  for (const match of text.matchAll(absoluteRe)) candidates.push(match[1]);
  for (const candidate of candidates) {
    if (isFile(candidate)) return candidate;
  }
  return null;
}

function resolveDsh(setting) {
  const found = findExecutable(setting);
  if (!found) {
    throw new RunnerError(
      `DSH executable not found: ${setting}. Install DSH and/or set DSH_BIN to the DSH executable ` +
      'or to ...\\node_modules\\@deepseek-ai\\dsh\\lib\\bin.js.',
      2,
    );
  }
  const ext = path.extname(found).toLowerCase();
  if (ext === '.js' || ext === '.mjs' || ext === '.cjs') {
    return { command: process.execPath, prefixArgs: [found], label: `${process.execPath} ${found}` };
  }
  if (process.platform === 'win32' && (ext === '.cmd' || ext === '.bat')) {
    const entry = findNodeEntryFromShim(found);
    if (!entry) {
      throw new RunnerError(
        `DSH_BIN points at a Windows shim (${found}) whose Node entry point could not be found. ` +
        'Set DSH_BIN to the DSH executable or to ...\\node_modules\\@deepseek-ai\\dsh\\lib\\bin.js.',
        2,
      );
    }
    return { command: process.execPath, prefixArgs: [entry], label: `${process.execPath} ${entry}` };
  }
  if (ext === '.ps1') {
    throw new RunnerError(
      'DSH_BIN points at a PowerShell shim; set DSH_BIN to dsh.cmd, dsh.exe, or the DSH bin.js entry point.',
      2,
    );
  }
  return { command: found, prefixArgs: [], label: found };
}

const CHILD_ENV_STRIP = [
  'JARVIS_HUB_URL',
  'JARVIS_RUNNER_TOKEN',
  'JARVIS_HUB_TOKEN',
  'DSH_SESSION_ID',
  'DSH_PARENT_SESSION_ID',
  'DSH_PROFILE',
  'DSH_PROFILE_DIR',
  'DSH_SHELL',
  'DSH_WEB_URL',
];

function childEnv() {
  const env = { ...process.env };
  for (const key of CHILD_ENV_STRIP) delete env[key];
  return env;
}

function terminateChild(child) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  if (process.platform === 'win32') {
    try {
      spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], {
        stdio: 'ignore',
        windowsHide: true,
        timeout: 5000,
      });
    } catch {
      // Fall through to child.kill below.
    }
    try { child.kill(); } catch { /* already gone */ }
    return;
  }
  try {
    process.kill(-child.pid, 'SIGTERM');
  } catch {
    try { child.kill('SIGTERM'); } catch { /* already gone */ }
  }
  const force = setTimeout(() => {
    try { process.kill(-child.pid, 'SIGKILL'); } catch {
      try { child.kill('SIGKILL'); } catch { /* already gone */ }
    }
  }, 2000);
  if (typeof force.unref === 'function') force.unref();
}

function readTail(file, maxBytes) {
  try {
    const stat = fs.statSync(file);
    const start = Math.max(0, stat.size - maxBytes);
    const length = stat.size - start;
    if (length <= 0) return '';
    const fd = fs.openSync(file, 'r');
    try {
      const buffer = Buffer.alloc(length);
      fs.readSync(fd, buffer, 0, length, start);
      return buffer.toString('utf8');
    } finally {
      fs.closeSync(fd);
    }
  } catch {
    return '';
  }
}

function readHead(file, maxBytes) {
  try {
    const fd = fs.openSync(file, 'r');
    try {
      const buffer = Buffer.alloc(maxBytes);
      const read = fs.readSync(fd, buffer, 0, maxBytes, 0);
      return buffer.subarray(0, read).toString('utf8');
    } finally {
      fs.closeSync(fd);
    }
  } catch {
    return '';
  }
}

function lastStderrLine(file) {
  const tail = readTail(file, 16384);
  const lines = stripAnsi(tail).split(/\r?\n/).map((line) => line.trim()).filter(Boolean);
  if (!lines.length) return '';
  return lines[lines.length - 1].replace(/^dsh:\s*reasoning:\s*/i, '').trim();
}

function capNoteTitle(title) {
  return capText(String(title || '').replace(/\s+/g, ' ').trim(), NOTE_TITLE_LIMIT);
}

function capNoteDetail(detail) {
  return capText(String(detail || '').replace(/\s+/g, ' ').trim(), NOTE_DETAIL_LIMIT);
}

async function apiRequest(config, method, pathname, {
  body,
  timeoutMs = REQUEST_TIMEOUT_MS,
  auth = true,
  useShutdownSignal = true,
} = {}) {
  const signals = [AbortSignal.timeout(timeoutMs)];
  if (useShutdownSignal) signals.push(control.abort.signal);
  const headers = { Accept: 'application/json' };
  if (auth) headers.Authorization = `Bearer ${config.token}`;
  let payload;
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }
  let response;
  let text = '';
  try {
    response = await fetch(config.hubBase + pathname, {
      method,
      headers,
      body: payload,
      signal: AbortSignal.any(signals),
    });
    text = await response.text();
  } catch (error) {
    if (control.shutdown) {
      const stopped = new RunnerError('Runner stopped.', 130);
      stopped.shutdown = true;
      throw stopped;
    }
    throw new RunnerError(
      `Hub request failed (${method} ${pathname}): ${error && error.message ? error.message : String(error)}`,
      1,
    );
  }
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* non-JSON response */ }
  return { status: response.status, ok: response.ok, json, text };
}

async function pollTasks(config) {
  try {
    const response = await apiRequest(config, 'GET', `/api/agent/tasks?host=${encodeURIComponent(config.runnerId)}`);
    if (response.status === 401 || response.status === 403) {
      return { kind: 'auth', message: authMessage(response) };
    }
    if (!response.ok) {
      return {
        kind: 'error',
        message: `Hub returned HTTP ${response.status} from /api/agent/tasks: ${hubErrorText(response)}`,
      };
    }
    const payload = response.json;
    if (!payload || payload.ok !== true || !Array.isArray(payload.tasks)) {
      return { kind: 'error', message: 'Hub returned an unexpected response from /api/agent/tasks.' };
    }
    return { kind: 'ok', data: payload };
  } catch (error) {
    if (error && error.shutdown) return { kind: 'shutdown' };
    return { kind: 'error', message: error && error.message ? error.message : String(error) };
  }
}

async function claimTask(config, taskId) {
  try {
    const response = await apiRequest(
      config,
      'POST',
      `/api/task/${encodeURIComponent(taskId)}/claim?host=${encodeURIComponent(config.runnerId)}`,
      { body: {} },
    );
    if (response.status === 401 || response.status === 403) {
      return { kind: 'auth', message: authMessage(response) };
    }
    if (response.status === 409) {
      return { kind: 'conflict', message: hubErrorText(response) };
    }
    if (!response.ok) {
      return {
        kind: 'error',
        message: `Hub returned HTTP ${response.status} claiming task ${taskId}: ${hubErrorText(response)}`,
      };
    }
    const task = response.json && response.json.ok === true ? response.json.task : null;
    if (!task || !task.id) {
      return { kind: 'error', message: 'Hub returned an unexpected claim response.' };
    }
    return { kind: 'claimed', task };
  } catch (error) {
    if (error && error.shutdown) return { kind: 'shutdown' };
    return { kind: 'error', message: error && error.message ? error.message : String(error) };
  }
}

async function fetchTaskState(config, taskId) {
  try {
    const response = await apiRequest(
      config,
      'GET',
      `/api/task/${encodeURIComponent(taskId)}`,
      { timeoutMs: 10000 },
    );
    if (response.ok && response.json && response.json.task) return response.json.task;
  } catch {
    // A transient status-read failure must not kill a running task.
  }
  return null;
}

async function postNote(config, taskId, title, detail) {
  try {
    const response = await apiRequest(
      config,
      'POST',
      `/api/task/${encodeURIComponent(taskId)}/note`,
      { body: { title: capNoteTitle(title), detail: capNoteDetail(detail) }, timeoutMs: 10000 },
    );
    if (response.status === 401 || response.status === 403) {
      warnProgress(`progress note rejected: ${authMessage(response)}`);
      return false;
    }
    if (!response.ok) {
      warnProgress(`progress note failed: ${hubErrorText(response)}`);
      return false;
    }
    return true;
  } catch (error) {
    if (error && error.shutdown) return false;
    warnProgress(`progress note failed: ${error && error.message ? error.message : String(error)}`);
    return false;
  }
}

function delay(ms) {
  return new Promise((resolve) => { setTimeout(resolve, Math.max(0, ms)); });
}

async function postResult(config, taskId, payload) {
  for (let attempt = 1; attempt <= 3; attempt += 1) {
    try {
      const response = await apiRequest(
        config,
        'POST',
        `/api/task/${encodeURIComponent(taskId)}/result`,
        { body: payload, timeoutMs: 15000, useShutdownSignal: false },
      );
      if (response.ok && response.json && response.json.ok === true) return { ok: true };
      if (response.status === 401 || response.status === 403) {
        warn(`result post rejected: ${authMessage(response)}`);
        return { ok: false };
      }
      if (response.status >= 400 && response.status < 500 && response.status !== 429) {
        warn(`result post refused (HTTP ${response.status}): ${hubErrorText(response)}`);
        return { ok: false };
      }
      warn(`result post failed (HTTP ${response.status}): ${hubErrorText(response)}`);
    } catch (error) {
      warn(`result post failed: ${error && error.message ? error.message : String(error)}`);
    }
    if (attempt < 3) await delay(1000 * attempt);
  }
  return { ok: false };
}

function sleepWithShutdown(ms) {
  return new Promise((resolve) => {
    if (control.shutdown) return resolve();
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      control.abort.signal.removeEventListener('abort', finish);
      resolve();
    };
    const timer = setTimeout(finish, Math.max(0, ms));
    control.abort.signal.addEventListener('abort', finish, { once: true });
  });
}

function installSignalHandlers() {
  let count = 0;
  const handle = (name) => {
    count += 1;
    if (count > 1) {
      console.error('dsh-runner: second signal received; exiting immediately.');
      process.exit(130);
    }
    control.shutdown = true;
    control.signalName = name;
    warn(`${name} received; stopping.`);
    control.abort.abort();
    if (typeof control.killActive === 'function') {
      try {
        control.killActive({ kind: 'cancelled', message: `Runner stopped by ${name}.` });
      } catch {
        // The child-exit path will still finish the task.
      }
    }
  };
  process.on('SIGINT', () => handle('SIGINT'));
  process.on('SIGTERM', () => handle('SIGTERM'));
}

function runDshProcess(config, dsh, prompt, taskId) {
  return new Promise((resolve) => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'jarvis-dsh-runner-'));
    const promptPath = path.join(tmpDir, 'prompt.txt');
    const stdoutPath = path.join(tmpDir, 'stdout.txt');
    const stderrPath = path.join(tmpDir, 'stderr.txt');
    let inFd = null;
    let outFd = null;
    let errFd = null;
    let child = null;
    let settled = false;
    let killReason = null;
    let timeoutTimer = null;
    let progressTimer = null;
    let killFallbackTimer = null;
    let tickBusy = false;
    let lastOutputLine = '';
    let lastOutputNoteAt = 0;
    let lastHeartbeatAt = Date.now();

    const cleanup = () => {
      for (const fd of [inFd, outFd, errFd]) {
        if (typeof fd === 'number') {
          try { fs.closeSync(fd); } catch { /* already closed */ }
        }
      }
      inFd = null;
      outFd = null;
      errFd = null;
      try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch { /* best effort */ }
    };

    const finish = (code, signal, spawnError = null) => {
      if (settled) return;
      settled = true;
      if (timeoutTimer) clearTimeout(timeoutTimer);
      if (progressTimer) clearInterval(progressTimer);
      if (killFallbackTimer) clearTimeout(killFallbackTimer);
      if (control.killActive === requestKill) control.killActive = null;
      const result = {
        code: typeof code === 'number' ? code : null,
        signal: signal || null,
        stdout: readHead(stdoutPath, OUTPUT_READ_LIMIT),
        stderr: readTail(stderrPath, 4000),
        killReason,
        spawnError,
      };
      cleanup();
      resolve(result);
    };

    const requestKill = (reason) => {
      if (settled || killReason) return;
      killReason = reason;
      log(`stopping DSH for task ${taskId}: ${reason.message}`);
      terminateChild(child);
      killFallbackTimer = setTimeout(() => {
        if (!settled) finish(null, null);
      }, KILL_WAIT_MS);
      if (typeof killFallbackTimer.unref === 'function') killFallbackTimer.unref();
    };
    control.killActive = requestKill;

    const tick = async () => {
      if (settled || killReason || tickBusy) return;
      tickBusy = true;
      try {
        const state = await fetchTaskState(config, taskId);
        if (settled || killReason) return;
        if (state && (state.status === 'cancelled' || state.cancelRequested === true)) {
          requestKill({ kind: 'cancelled', message: 'Task was cancelled in the hub.' });
          return;
        }
        const now = Date.now();
        const line = lastStderrLine(stderrPath);
        if (line && line !== lastOutputLine && now - lastOutputNoteAt >= NOTE_MIN_GAP_MS) {
          const display = capNoteDetail(line);
          const ok = await postNote(config, taskId, 'dsh working', display);
          if (ok) {
            lastOutputLine = line;
            lastOutputNoteAt = now;
            lastHeartbeatAt = now;
          }
        } else if (now - lastHeartbeatAt >= HEARTBEAT_MS) {
          const elapsed = Math.round((now - startedAt) / 1000);
          const ok = await postNote(config, taskId, 'dsh running', `No new output (${elapsed}s elapsed).`);
          if (ok) lastHeartbeatAt = now;
        }
      } catch (error) {
        if (!control.shutdown) warnProgress(`progress check failed: ${error && error.message ? error.message : String(error)}`);
      } finally {
        tickBusy = false;
      }
    };

    const startedAt = Date.now();

    try {
      fs.writeFileSync(promptPath, String(prompt), { encoding: 'utf8', mode: 0o600 });
      inFd = fs.openSync(promptPath, 'r');
      outFd = fs.openSync(stdoutPath, 'w');
      errFd = fs.openSync(stderrPath, 'w');
      const args = [...dsh.prefixArgs, '--profile', config.dshProfile, ...config.extraArgs, '-'];
      child = spawn(dsh.command, args, {
        cwd: process.cwd(),
        env: childEnv(),
        stdio: [inFd, outFd, errFd],
        windowsHide: true,
        detached: process.platform !== 'win32',
      });
    } catch (error) {
      control.killActive = null;
      const result = { code: null, signal: null, stdout: '', stderr: '', killReason: null, spawnError: error && error.message ? error.message : String(error) };
      cleanup();
      resolve(result);
      return;
    }

    // The child has its own copies of these handles; close ours now.
    for (const fd of [inFd, outFd, errFd]) {
      if (typeof fd === 'number') {
        try { fs.closeSync(fd); } catch { /* ignore */ }
      }
    }
    inFd = null;
    outFd = null;
    errFd = null;

    child.on('error', (error) => {
      finish(null, null, error && error.message ? error.message : String(error));
    });
    child.on('close', (code, signal) => {
      finish(code, signal);
    });

    timeoutTimer = setTimeout(() => {
      requestKill({
        kind: 'failed',
        message: `DSH timed out after ${formatSeconds(config.timeoutMs)} and was stopped.`,
      });
    }, config.timeoutMs);
    if (typeof timeoutTimer.unref === 'function') timeoutTimer.unref();

    progressTimer = setInterval(() => { void tick(); }, PROGRESS_TICK_MS);
    if (typeof progressTimer.unref === 'function') progressTimer.unref();

    if (control.shutdown) {
      requestKill({ kind: 'cancelled', message: `Runner stopped by ${control.signalName || 'signal'}.` });
    }
  });
}

function buildFailure(run, config) {
  const parts = [];
  if (run.spawnError) {
    parts.push(`Could not start DSH: ${run.spawnError}`);
  } else if (run.killReason) {
    parts.push(run.killReason.message);
  } else if (run.code === 0) {
    parts.push('DSH exited with code 0 but printed no final answer.');
  } else if (run.signal) {
    parts.push(`DSH was terminated by signal ${run.signal}.`);
  } else {
    parts.push(`DSH exited with code ${run.code}.`);
  }
  const tail = stripAnsi(run.stderr || '').trim();
  if (tail) parts.push(`stderr tail:\n${tail}`);
  return capText(parts.join('\n'), ERROR_LIMIT);
}

async function runTask(config, dsh, task) {
  const taskId = String(task.id);
  const prompt = String(task.text || '');
  const startedAt = Date.now();
  if (!taskId) {
    return { status: 'failed', postFailed: true };
  }
  if (!prompt.trim()) {
    const payload = { status: 'failed', error: 'The hub task had no prompt text.' };
    const posted = await postResult(config, taskId, payload);
    return { status: 'failed', postFailed: !posted.ok };
  }
  if (control.shutdown) {
    const payload = { status: 'cancelled', error: `Runner stopped by ${control.signalName || 'signal'}.` };
    const posted = await postResult(config, taskId, payload);
    return { status: 'cancelled', postFailed: !posted.ok };
  }

  await postNote(config, taskId, 'DSH started', `profile=${config.dshProfile}`);
  if (control.shutdown) {
    const payload = { status: 'cancelled', error: `Runner stopped by ${control.signalName || 'signal'}.` };
    const posted = await postResult(config, taskId, payload);
    return { status: 'cancelled', postFailed: !posted.ok };
  }

  let run;
  try {
    run = await runDshProcess(config, dsh, prompt, taskId);
  } catch (error) {
    run = {
      code: null,
      signal: null,
      stdout: '',
      stderr: '',
      killReason: null,
      spawnError: error && error.message ? error.message : String(error),
    };
  }

  let payload;
  if (run.killReason && run.killReason.kind === 'cancelled') {
    payload = { status: 'cancelled', error: capText(run.killReason.message, ERROR_LIMIT) };
  } else if (run.killReason && run.killReason.kind === 'failed') {
    payload = { status: 'failed', error: buildFailure(run, config) };
  } else if (run.spawnError) {
    payload = { status: 'failed', error: buildFailure(run, config) };
  } else if (run.code === 0 && String(run.stdout || '').trim()) {
    payload = { status: 'done', result: capText(String(run.stdout).trim(), RESULT_LIMIT) };
  } else {
    payload = { status: 'failed', error: buildFailure(run, config) };
  }

  const posted = await postResult(config, taskId, payload);
  const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);
  if (payload.status === 'done') {
    log(`task ${taskId} done in ${elapsed}s`);
  } else if (payload.status === 'cancelled') {
    log(`task ${taskId} cancelled after ${elapsed}s`);
  } else {
    log(`task ${taskId} failed after ${elapsed}s: ${String(payload.error || '').split('\n')[0]}`);
  }
  if (!posted.ok) warn(`task ${taskId}: result was not accepted by the hub.`);
  return { status: payload.status, postFailed: !posted.ok };
}

async function runCheck(config) {
  let health = null;
  try {
    const response = await apiRequest(config, 'GET', '/api/health', { auth: false, timeoutMs: 10000 });
    if (response.ok && response.json) health = response.json;
  } catch (error) {
    if (error && error.shutdown) return 130;
  }
  const poll = await pollTasks(config);
  if (poll.kind === 'shutdown') return 130;
  if (poll.kind === 'auth') {
    console.error(`dsh-runner: ${poll.message}`);
    return 3;
  }
  if (poll.kind === 'error') {
    console.error(`dsh-runner: ${poll.message}`);
    return 1;
  }
  if (health) {
    log(`health: ${health.app || 'hub'} ${health.version || ''}${health.configured === false ? ' (not configured)' : ''}`.trim());
  } else {
    warn('health endpoint was not available; continuing with the runner endpoint.');
  }
  log('auth: bearer token accepted');
  const data = poll.data;
  const queue = data.queue && typeof data.queue === 'object' ? data.queue : {};
  const waiting = Number.isFinite(Number(queue.waiting)) ? Number(queue.waiting) : data.tasks.length;
  const running = Number.isFinite(Number(queue.running)) ? Number(queue.running) : null;
  log(
    `agents: enabled | queued listed=${data.tasks.length} waiting=${waiting}` +
    `${running === null ? '' : ` running=${running}`} | paused=${Boolean(data.paused)}`,
  );
  if (data.paused) log(`queue is paused${data.reason ? `: ${data.reason}` : ''}`);
  if (health && health.configured === false) warn('Hub is not configured yet; complete setup first.');
  log('check OK - nothing was claimed');
  return 0;
}

async function runOnce(config, dsh) {
  const poll = await pollTasks(config);
  if (poll.kind === 'shutdown') return 130;
  if (poll.kind === 'auth') {
    console.error(`dsh-runner: ${poll.message}`);
    return 3;
  }
  if (poll.kind === 'error') {
    console.error(`dsh-runner: ${poll.message}`);
    return 1;
  }
  if (poll.data.paused) {
    log(`queue is paused${poll.data.reason ? `: ${poll.data.reason}` : ''}; nothing claimed`);
    return 0;
  }
  const tasks = poll.data.tasks;
  if (!tasks.length) {
    log('no queued tasks');
    return 0;
  }
  for (const listed of tasks) {
    if (control.shutdown) return 130;
    const claim = await claimTask(config, listed.id);
    if (claim.kind === 'shutdown') return 130;
    if (claim.kind === 'auth') {
      console.error(`dsh-runner: ${claim.message}`);
      return 3;
    }
    if (claim.kind === 'conflict') {
      log(`task ${listed.id} was claimed by another runner; trying the next`);
      continue;
    }
    if (claim.kind === 'error') {
      console.error(`dsh-runner: ${claim.message}`);
      return 1;
    }
    const outcome = await runTask(config, dsh, claim.task);
    if (control.shutdown) return 130;
    if (outcome.postFailed) return 1;
    return outcome.status === 'failed' ? 1 : 0;
  }
  log('no claimable tasks');
  return 0;
}

async function runLoop(config, dsh) {
  let lastErrorLogAt = 0;
  while (!control.shutdown) {
    const poll = await pollTasks(config);
    if (poll.kind === 'shutdown') break;
    if (poll.kind === 'auth') {
      console.error(`dsh-runner: ${poll.message}`);
      return 3;
    }
    if (poll.kind === 'error') {
      if (Date.now() - lastErrorLogAt > 30000) {
        lastErrorLogAt = Date.now();
        warn(`poll failed: ${poll.message}`);
      }
      await sleepWithShutdown(config.pollMs);
      continue;
    }
    if (poll.data.paused) {
      if (Date.now() - lastErrorLogAt > 30000) {
        lastErrorLogAt = Date.now();
        log(`queue is paused${poll.data.reason ? `: ${poll.data.reason}` : ''}; waiting`);
      }
      await sleepWithShutdown(config.pollMs);
      continue;
    }
    if (!poll.data.tasks.length) {
      await sleepWithShutdown(config.pollMs);
      continue;
    }
    let claimedOne = false;
    for (const listed of poll.data.tasks) {
      if (control.shutdown) break;
      const claim = await claimTask(config, listed.id);
      if (claim.kind === 'shutdown') break;
      if (claim.kind === 'auth') {
        console.error(`dsh-runner: ${claim.message}`);
        return 3;
      }
      if (claim.kind === 'conflict') continue;
      if (claim.kind === 'error') {
        warn(claim.message);
        break;
      }
      claimedOne = true;
      const outcome = await runTask(config, dsh, claim.task);
      if (control.shutdown) break;
      if (outcome.postFailed) warn(`task ${claim.task.id}: result could not be posted to the hub.`);
      break;
    }
    if (control.shutdown) break;
    if (!claimedOne) await sleepWithShutdown(config.pollMs);
  }
  return control.shutdown ? 130 : 0;
}

async function main() {
  let opts;
  try {
    opts = parseCli(process.argv.slice(2));
  } catch (error) {
    console.error(`dsh-runner: ${error.message}`);
    return error.exitCode || 2;
  }
  if (opts.help) {
    printHelp();
    return 0;
  }
  installSignalHandlers();

  let config;
  try {
    config = readConfig(process.env);
  } catch (error) {
    console.error(`dsh-runner: ${error.message}`);
    return error.exitCode || 2;
  }

  log(`JARVIS Community DSH runner ${VERSION}`);
  log(`hub ${config.hubBase} | runner ${config.runnerId}`);
  if (config.usingFallbackToken) {
    warn('JARVIS_RUNNER_TOKEN is empty; using JARVIS_HUB_TOKEN (full hub token). Prefer a runner token.');
  }
  if (opts.check) return runCheck(config);

  // DSH exports DSH_* variables inside its own sessions. If this runner was started from such
  // a shell, DSH_PROFILE may be inherited rather than configured for the runner. The child
  // environment is sanitised below, but this process still reads DSH_PROFILE as its own setting.
  if (process.env.DSH_PROFILE && (process.env.DSH_SESSION_ID || process.env.DSH_PARENT_SESSION_ID || process.env.DSH_WEB_URL)) {
    warn(
      `DSH session variables are present in this environment (DSH_PROFILE=${process.env.DSH_PROFILE}). ` +
      'The runner uses DSH_PROFILE as its profile setting; if that value was inherited, set ' +
      'DSH_PROFILE in the invoking environment to the intended profile (usually headless) or clear ' +
      'inherited DSH_* variables and start the runner from a clean shell/service.',
    );
  }

  let dsh;
  try {
    dsh = resolveDsh(config.dshBin);
  } catch (error) {
    console.error(`dsh-runner: ${error.message}`);
    return error.exitCode || 2;
  }
  log(`dsh ${dsh.label} | profile ${config.dshProfile}`);

  if (opts.once) return runOnce(config, dsh);
  log(`polling every ${(config.pollMs / 1000).toFixed(config.pollMs % 1000 === 0 ? 0 : 1)}s; press Ctrl+C to stop`);
  return runLoop(config, dsh);
}

const nodeMajor = Number(String(process.versions.node || '').split('.')[0]);
if (!Number.isFinite(nodeMajor) || nodeMajor < MIN_NODE_MAJOR) {
  console.error(`dsh-runner requires Node.js ${MIN_NODE_MAJOR} or newer; this is ${process.versions.node}.`);
  process.exit(2);
}

main().then((code) => {
  process.exit(typeof code === 'number' ? code : 1);
}).catch((error) => {
  console.error(`dsh-runner: ${error && error.stack ? error.stack : String(error)}`);
  process.exit(1);
});
