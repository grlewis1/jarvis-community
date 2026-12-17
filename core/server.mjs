#!/usr/bin/env node
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import {
  VERSION, appendLog, contentTypeFor, ensureDir, hmac, isLoopback, isWindows, lanAddresses,
  nowIso, parseCookies, randomId, randomToken, readJson, readJsonBody, readRequestBody,
  safeEqual, safeErrorText, safeJoin, shortCode, trimSlash, writeJsonPrivate, clientIp,
} from './lib/util.mjs';
import {
  blankConfig, addonFiles, addonsDir, configPath, detectedLocale, detectedTimezone, generateTokens,
  installMode, loadState, publicSettings, readAndroidUpdate, resolvePublicUrl, resolveRuntime,
  saveState, setupState, validateProvider, validateSetupPayload, settingsInputToConfig, PRESETS,
} from './lib/config.mjs';
import { createStore } from './lib/store.mjs';
import { createHome, testHome } from './lib/home.mjs';
import { runChat } from './lib/chat.mjs';
import { testProvider, transcribe, synthesize, testVoice, normalizeBase } from './lib/providers.mjs';
import { requestHomeService, resolveProposal } from './lib/approvals.mjs';
import {
  checkForUpdate, downloadVerifiedInstaller, fetchLatest, launchInstaller, pickAssets,
} from './lib/update.mjs';

const __filename = fileURLToPath(import.meta.url);
const runtime = resolveRuntime(process.argv.slice(2), process.env);
const state = loadState(runtime);
// Once a config exists, the network choices persisted in it are authoritative. The
// installer/launcher only supplies the initial host/port for first-run setup.
if (state.saved?.network?.host && ['127.0.0.1', '0.0.0.0', '::1', '::'].includes(state.saved.network.host)) {
  runtime.host = state.saved.network.host;
}
if (state.saved?.network?.port && Number.isInteger(Number(state.saved.network.port))) {
  runtime.port = Number(state.saved.network.port);
}
const store = createStore(runtime);
const home = createHome({ getConfig: () => state.config });
const logPath = path.join(runtime.dataDir, 'hub.log');
const secrets = () => [state.config.token, state.config.provider?.apiKey, state.config.homeAssistant?.token, state.config.runnerToken, state.config.voice?.stt?.apiKey, state.config.voice?.tts?.apiKey].filter(Boolean);

function log(message) {
  const line = `[${new Date().toISOString()}] ${message}`;
  console.log(line);
  appendLog(logPath, line);
}

function secretError(error) {
  return safeErrorText(error, secrets());
}

// ── Simple in-memory rate limiting ───────────────────────────────────────────
const rateBuckets = new Map();
function rateLimit(key, max, windowMs) {
  const now = Date.now();
  let bucket = rateBuckets.get(key);
  if (!bucket || now - bucket.start > windowMs) {
    bucket = { start: now, count: 0 };
    rateBuckets.set(key, bucket);
  }
  bucket.count += 1;
  if (rateBuckets.size > 5000) {
    for (const [k, v] of rateBuckets) {
      if (now - v.start > windowMs) rateBuckets.delete(k);
    }
  }
  return bucket.count <= max;
}

// ── Response helpers ─────────────────────────────────────────────────────────
function commonHeaders(res) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Permissions-Policy', 'camera=(), geolocation=(), microphone=(self)');
}
function json(res, status, value, headers = {}) {
  if (res.writableEnded) return;
  commonHeaders(res);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    ...headers,
  });
  res.end(JSON.stringify(value));
}
function html(res, status, body, headers = {}) {
  if (res.writableEnded) return;
  commonHeaders(res);
  res.writeHead(status, {
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Security-Policy': "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
    ...headers,
  });
  res.end(body);
}
function redirect(res, location, status = 302) {
  res.writeHead(status, { Location: location, 'Cache-Control': 'no-store' });
  res.end();
}
function notFound(res) {
  json(res, 404, { ok: false, error: 'Not found' });
}
function sendFile(res, file, headers = {}) {
  if (!file || !fs.existsSync(file) || !fs.statSync(file).isFile()) return false;
  const stat = fs.statSync(file);
  commonHeaders(res);
  res.writeHead(200, {
    'Content-Type': contentTypeFor(file),
    'Content-Length': stat.size,
    'Cache-Control': 'no-cache',
    ...headers,
  });
  fs.createReadStream(file).pipe(res);
  return true;
}
function escapeHtml(value) {
  return String(value ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// ── Auth ─────────────────────────────────────────────────────────────────────
const SESSION_COOKIE = 'jarvis_session';
function sessionValue(token) {
  return hmac('jarvis-session-v1', token);
}
function cookieString(req, value, maxAge = 60 * 60 * 24 * 30) {
  const parts = [
    `${SESSION_COOKIE}=${encodeURIComponent(value)}`,
    'Path=/', 'HttpOnly', 'SameSite=Lax', `Max-Age=${maxAge}`,
  ];
  if (req.headers['x-forwarded-proto'] === 'https' || req.socket.encrypted) parts.push('Secure');
  return parts.join('; ');
}
function clearCookie(req) {
  const parts = [`${SESSION_COOKIE}=`, 'Path=/', 'HttpOnly', 'SameSite=Lax', 'Max-Age=0'];
  if (req.headers['x-forwarded-proto'] === 'https' || req.socket.encrypted) parts.push('Secure');
  return parts.join('; ');
}
function bearer(req) {
  const header = String(req.headers.authorization || '');
  const m = header.match(/^Bearer\s+(.+)$/i);
  return m ? m[1].trim() : '';
}
function isAuthed(req) {
  if (!state.configured || !state.config.token) return false;
  const supplied = bearer(req);
  if (supplied && safeEqual(supplied, state.config.token)) return true;
  const cookies = parseCookies(req);
  if (cookies[SESSION_COOKIE] && safeEqual(cookies[SESSION_COOKIE], sessionValue(state.config.token))) return true;
  return false;
}
function isRunnerAuthed(req) {
  if (!state.configured) return false;
  const supplied = bearer(req);
  if (!supplied) return false;
  if (state.config.token && safeEqual(supplied, state.config.token)) return true;
  if (state.config.agent?.enabled && state.config.runnerToken && safeEqual(supplied, state.config.runnerToken)) return true;
  return false;
}
function isRunnerEndpoint(method, pathname) {
  if (pathname === '/api/agent/tasks' || pathname === '/api/agent/permission' || pathname.startsWith('/api/agent/permission/')) return true;
  if (pathname.startsWith('/api/task/')) {
    if (method === 'GET') return true;
    return /^\/api\/task\/[^/]+\/(claim|note|transcript|result)$/.test(pathname);
  }
  return false;
}
function setupAuthorized(req, url) {
  if (state.configured) return false;
  if (isLoopback(req)) return true;
  const code = String(req.headers['x-setup-code'] || url.searchParams.get('code') || '');
  if (state.setupCode && code && safeEqual(code, state.setupCode)) return true;
  return false;
}
function authFail(res) {
  return json(res, 401, { ok: false, error: 'Authentication required. Add your hub token in Settings.' });
}

// ── Network rebinding (only when the owner explicitly changes host/port) ──────
let server = null;
async function applyNetwork() {
  if (!server) return;
  const wantHost = state.config.network?.host || runtime.host;
  const wantPort = Number(state.config.network?.port || runtime.port);
  if (wantHost === runtime.host && wantPort === runtime.port) return;
  const oldHost = runtime.host;
  const oldPort = runtime.port;
  log(`network change requested: ${oldHost}:${oldPort} → ${wantHost}:${wantPort}`);
  await new Promise((resolve) => {
    try {
      server.close(() => resolve());
      server.closeAllConnections?.();
    } catch {
      resolve();
    }
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(wantPort, wantHost, () => {
      server.removeListener('error', reject);
      resolve();
    });
  });
  runtime.host = wantHost;
  runtime.port = wantPort;
  log(`listening on http://${wantHost === '0.0.0.0' ? '0.0.0.0' : wantHost}:${wantPort}`);
}
function scheduleNetworkApply() {
  const wantHost = state.config.network?.host || runtime.host;
  const wantPort = Number(state.config.network?.port || runtime.port);
  if (wantHost !== runtime.host || wantPort !== runtime.port) {
    setTimeout(() => {
      applyNetwork().catch((e) => log(`network change failed: ${secretError(e)}`));
    }, 250);
  }
}

// ── Setup helpers ────────────────────────────────────────────────────────────
function voiceFromFlat(input, existing = null) {
  const v = input || {};
  const source = v.voice && typeof v.voice === 'object' ? v.voice : v;
  const stt = source.stt && typeof source.stt === 'object' ? source.stt : source;
  const tts = source.tts && typeof source.tts === 'object' ? source.tts : source;
  const keep = (value, current) => (value === null ? '' : (value === undefined || String(value).trim() === '' ? current : String(value).trim()));
  return {
    enabled: source.enabled === undefined ? Boolean(existing?.enabled) : Boolean(source.enabled),
    stt: {
      baseUrl: trimSlash(source.sttBaseUrl ?? source.stt?.baseUrl ?? existing?.stt?.baseUrl ?? ''),
      model: String(source.sttModel ?? source.stt?.model ?? existing?.stt?.model ?? '').trim(),
      apiKey: keep(source.sttApiKey ?? source.stt?.apiKey, existing?.stt?.apiKey || ''),
    },
    tts: {
      baseUrl: trimSlash(source.ttsBaseUrl ?? source.tts?.baseUrl ?? existing?.tts?.baseUrl ?? ''),
      model: String(source.ttsModel ?? source.tts?.model ?? existing?.tts?.model ?? '').trim(),
      voice: String(source.ttsVoice ?? source.tts?.voice ?? existing?.tts?.voice ?? '').trim(),
      format: String(source.ttsFormat ?? source.tts?.format ?? existing?.tts?.format ?? 'wav').trim(),
      apiKey: keep(source.ttsApiKey ?? source.tts?.apiKey, existing?.tts?.apiKey || ''),
    },
  };
}

function providerFromInput(input, existing = null) {
  const p = input || {};
  const useExistingKey = (p.apiKey === undefined || String(p.apiKey).trim() === '');
  return {
    ...(existing || {}),
    preset: String(p.preset ?? existing?.preset ?? 'custom'),
    baseUrl: trimSlash(p.baseUrl ?? existing?.baseUrl ?? ''),
    model: String(p.model ?? existing?.model ?? '').trim(),
    apiKey: p.apiKey === null ? '' : (useExistingKey ? (existing?.apiKey || '') : String(p.apiKey).trim()),
  };
}

function setupUrlFor(req) {
  const base = resolvePublicUrl(runtime, state.config, req);
  const localBase = `http://127.0.0.1:${state.config.network?.port || runtime.port}`;
  return { base, localBase };
}

function addonPage(req) {
  const base = resolvePublicUrl(runtime, state.config, req);
  const files = addonFiles(runtime);
  const rows = [];
  if (files.android) {
    rows.push(`<li><a href="/addons/download/Jarvis-Android.apk">Download JARVIS for Android</a> <span>— chat, voice, notifications and approvals on your phone.</span></li>`);
  }
  if (files.wear) {
    rows.push(`<li><a href="/addons/download/Jarvis-Wear.apk">Download JARVIS for Wear OS</a> <span>— the watch app works through your paired Android phone. Installing it usually needs ADB sideloading or an internal-testing track; see the install guide.</span></li>`);
  }
  if (!rows.length) rows.push('<li>No add-on packages are installed. Choose the Mobile and Watch add-ons in the JARVIS installer, or add the APKs to the <code>addons/</code> folder beside the hub.</li>');
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>JARVIS add-ons</title>
  <style>body{font-family:system-ui,Segoe UI,Roboto,sans-serif;background:#06090f;color:#e8f1ff;max-width:760px;margin:0 auto;padding:36px 22px;line-height:1.55}a{color:#61c8ff}code{background:#101a29;padding:2px 5px;border-radius:4px}li{margin:14px 0}.muted{color:#8fa3bb}.card{border:1px solid #1e344b;border-radius:14px;padding:22px;background:#0b1320}</style></head><body>
  <div class="card"><h1>JARVIS add-ons</h1><p class="muted">Hub: <code>${escapeHtml(base)}</code></p><ul>${rows.join('')}</ul>
  <h2>Pairing</h2><ol><li>Install the Android app and open it.</li><li>Open the JARVIS HUD on your hub → <strong>Add-ons</strong> → <strong>Pair phone</strong> and scan the QR code (or paste the hub URL and token in the phone's settings).</li><li>For the watch: install the Wear OS APK on the watch, keep the phone app installed, then pair the watch with the phone.</li></ol>
  <p class="muted">Phone and watch must be built with the same application id and signing key. If an old testing build is installed, uninstall it first. Updates are checked from the hub's add-on payload and from your phone's JARVIS settings.</p></div>
  </body></html>`;
}

function updatePage(req) {
  const base = resolvePublicUrl(runtime, state.config, req);
  const repo = state.config.updates?.repo;
  const link = repo ? `https://github.com/${repo}/releases/latest` : '';
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>JARVIS updates</title>
  <style>body{font-family:system-ui,Segoe UI,Roboto,sans-serif;background:#06090f;color:#e8f1ff;max-width:760px;margin:0 auto;padding:36px 22px;line-height:1.55}a{color:#61c8ff}code{background:#101a29;padding:2px 5px;border-radius:4px}.muted{color:#8fa3bb}.card{border:1px solid #1e344b;border-radius:14px;padding:22px;background:#0b1320}</style></head><body><div class="card">
  <h1>Updating JARVIS</h1><p>Open the JARVIS HUD, sign in, and choose <strong>Check for updates</strong>. On an installed Windows build, the HUD can download and run the signed release installer for you. On a server, download the new server archive and run its update step, or update with Docker Compose.</p>
  <p>Your data folder is kept during an update.</p><p class="muted">This hub: <code>${escapeHtml(base)}</code></p>${link ? `<p><a href="${escapeHtml(link)}" rel="noreferrer noopener">Open the latest GitHub release</a></p>` : '<p class="muted">No GitHub update repository is configured yet. Set owner/repo in Settings.</p>'}
  </div></body></html>`;
}

// ── HTTP handler ─────────────────────────────────────────────────────────────
async function handler(req, res) {
  const started = Date.now();
  const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  const pathname = url.pathname;
  const method = (req.method || 'GET').toUpperCase();

  // Access log (never include query strings, headers or bodies).
  res.on('finish', () => {
    if (!pathname.startsWith('/api/health') && !pathname.startsWith('/api/notifications/stream')) {
      appendLog(logPath, `${nowIso()} ${method} ${pathname} ${res.statusCode} ${Date.now() - started}ms`);
    }
  });

  try {
    // ── Health / status ───────────────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/health') {
      return json(res, 200, { ok: true, app: 'jarvis-community', version: VERSION, configured: state.configured });
    }
    if (method === 'GET' && pathname === '/api/setup/status') {
      return json(res, 200, {
        ok: true,
        configured: state.configured,
        setupRequired: !state.configured,
        codeRequired: !state.configured && !isLoopback(req),
        version: VERSION,
      });
    }
    if (method === 'POST' && pathname === '/api/login') {
      if (!state.configured) return json(res, 409, { ok: false, error: 'JARVIS is not set up yet.' });
      if (!rateLimit(`login:${clientIp(req)}`, 10, 5 * 60 * 1000)) {
        return json(res, 429, { ok: false, error: 'Too many sign-in attempts. Wait a few minutes and try again.' });
      }
      const body = await readJsonBody(req, 16 * 1024);
      const token = String(body.token || '').trim();
      if (!token || !safeEqual(token, state.config.token)) {
        store.audit({ actor: 'web', action: 'login.failed', target: 'web', outcome: 'denied' });
        return json(res, 401, { ok: false, error: 'That access token is not correct.' });
      }
      res.setHeader('Set-Cookie', cookieString(req, sessionValue(state.config.token)));
      store.audit({ actor: 'web', action: 'login', target: 'web', outcome: 'ok' });
      return json(res, 200, { ok: true });
    }
    if (method === 'POST' && pathname === '/api/logout') {
      res.setHeader('Set-Cookie', clearCookie(req));
      return json(res, 200, { ok: true });
    }

    // ── Public add-on / update downloads ─────────────────────────────────
    if (method === 'GET' && pathname === '/addons') {
      return html(res, 200, addonPage(req));
    }
    if (method === 'GET' && (pathname === '/addons/download/Jarvis-Android.apk' || pathname === '/addons/download/Jarvis-Wear.apk')) {
      const files = addonFiles(runtime);
      const file = pathname.endsWith('Wear.apk') ? files.wear : files.android;
      if (file && sendFile(res, file, { 'Content-Disposition': `attachment; filename="${path.basename(file)}"` })) return;
      return json(res, 404, { ok: false, error: 'That add-on is not installed on this hub.' });
    }
    if (method === 'GET' && pathname === '/update/android.json') {
      const meta = readAndroidUpdate(runtime);
      if (!meta) return json(res, 404, { ok: false, error: 'No Android update is published.' });
      return json(res, 200, meta);
    }
    if (method === 'GET' && pathname === '/update/JARVIS-latest.apk') {
      const files = addonFiles(runtime);
      if (files.android && sendFile(res, files.android, { 'Content-Disposition': 'attachment; filename="JARVIS-latest.apk"' })) return;
      return json(res, 404, { ok: false, error: 'No Android update is published.' });
    }
    if (method === 'GET' && pathname === '/update') {
      return html(res, 200, updatePage(req));
    }

    // ── Browser pages ────────────────────────────────────────────────────
    if (method === 'GET' && pathname === '/setup') {
      if (state.configured) return redirect(res, '/');
      return servePage(res, 'setup.html');
    }
    if (method === 'GET' && pathname === '/login') {
      if (!state.configured) return redirect(res, '/setup');
      if (isAuthed(req)) return redirect(res, '/');
      return servePage(res, 'login.html');
    }
    if (method === 'GET' && pathname === '/') {
      if (!state.configured) return redirect(res, '/setup');
      if (!isAuthed(req)) return redirect(res, '/login');
      return servePage(res, 'index.html');
    }
    if (method === 'GET' && pathname === '/favicon.ico') {
      const icon = path.join(runtime.publicDir, 'favicon.ico');
      if (fs.existsSync(icon)) return sendFile(res, icon);
      res.writeHead(204);
      return res.end();
    }
    if (method === 'GET' && !pathname.startsWith('/api/') && pathname !== '/setup' && pathname !== '/login' && pathname !== '/') {
      const staticFile = safeJoin(runtime.publicDir, pathname);
      if (staticFile && fs.existsSync(staticFile) && fs.statSync(staticFile).isFile()) {
        // Never serve server-side files by accident.
        return sendFile(res, staticFile);
      }
    }

    // ── Setup APIs (unconfigured only) ────────────────────────────────────
    if (pathname.startsWith('/api/setup/')) {
      if (state.configured) return json(res, 403, { ok: false, error: 'Setup is already complete.' });
      if (!setupAuthorized(req, url)) return json(res, 403, { ok: false, error: 'This setup request needs the setup code shown by the installer or hub console.' });
      if (method === 'GET' && pathname === '/api/setup/state') {
        return json(res, 200, { ok: true, ...setupState(runtime, state) });
      }
      if (method === 'POST' && pathname === '/api/setup/test-provider') {
        if (!rateLimit(`setuptest:${clientIp(req)}`, 60, 5 * 60 * 1000)) return json(res, 429, { ok: false, error: 'Too many tests. Wait a moment.' });
        const body = await readJsonBody(req);
        const provider = validateProvider(body);
        try {
          const result = await testProvider(provider);
          return json(res, 200, { ok: true, latencyMs: result.latencyMs, model: result.model });
        } catch (e) {
          return json(res, 400, { ok: false, error: secretError(e) });
        }
      }
      if (method === 'POST' && pathname === '/api/setup/test-home') {
        const body = await readJsonBody(req);
        try {
          const result = await testHome(String(body.url || '').trim(), String(body.token || '').trim());
          return json(res, 200, { ok: true, message: result.message, entities: result.entities });
        } catch (e) {
          return json(res, 400, { ok: false, error: secretError(e) });
        }
      }
      if (method === 'POST' && pathname === '/api/setup/test-voice') {
        const body = await readJsonBody(req);
        const voice = voiceFromFlat(body, { enabled: true });
        voice.enabled = true;
        try {
          const result = await testVoice(voice);
          return json(res, 200, { ok: result.ok, stt: result.stt, tts: result.tts, notes: result.notes });
        } catch (e) {
          return json(res, 400, { ok: false, error: secretError(e) });
        }
      }
      if (method === 'POST' && pathname === '/api/setup/complete') {
        try {
          const body = await readJsonBody(req);
          const validated = validateSetupPayload(runtime, body);
          if (validated.addons.watch) validated.addons.mobile = true;
          const tokens = generateTokens();
          const fresh = blankConfig(runtime);
          state.config = {
            ...fresh,
            ...validated,
            configured: true,
            setupCompletedAt: nowIso(),
            createdAt: fresh.createdAt,
            token: tokens.token,
            runnerToken: tokens.runnerToken,
          };
          state.configured = true;
          state.setupCode = null;
          home.invalidate();
          saveState(runtime, state);
          res.setHeader('Set-Cookie', cookieString(req, sessionValue(state.config.token)));
          store.audit({ actor: 'setup', action: 'hub.configured', target: 'hub', outcome: 'ok' });
          const hubUrl = resolvePublicUrl(runtime, state.config, req);
          const addons = addonFiles(runtime);
          scheduleNetworkApply();
          return json(res, 200, {
            ok: true,
            token: state.config.token,
            runnerToken: state.config.runnerToken,
            hubUrl,
            version: VERSION,
            addons: {
              android: Boolean(addons.android), watch: Boolean(addons.wear),
              androidUrl: addons.android ? `${hubUrl}/addons/download/Jarvis-Android.apk` : null,
              watchUrl: addons.wear ? `${hubUrl}/addons/download/Jarvis-Wear.apk` : null,
              page: `${hubUrl}/addons`,
            },
          });
        } catch (e) {
          return json(res, 400, { ok: false, error: secretError(e) });
        }
      }
      return notFound(res);
    }

    // Unauthenticated pairing exchange.
    if (method === 'POST' && pathname === '/api/pair') {
      if (!state.configured) return json(res, 409, { ok: false, error: 'JARVIS is not set up yet.' });
      if (!rateLimit(`pair:${clientIp(req)}`, 20, 5 * 60 * 1000)) return json(res, 429, { ok: false, error: 'Too many pairing attempts. Wait a few minutes.' });
      const body = await readJsonBody(req, 16 * 1024);
      const code = String(body.code || '').trim().toUpperCase();
      const list = store.createPairingCode();
      const record = list.codes.find((c) => c.code === code && !c.used && c.expiresAt > Date.now());
      if (!record) {
        store.audit({ actor: 'android', action: 'pair.failed', target: 'hub', outcome: 'denied' });
        return json(res, 401, { ok: false, error: 'That pairing code is invalid or has expired. Generate a new one in the JARVIS HUD.' });
      }
      record.used = true;
      record.usedAt = nowIso();
      store.savePairingCodes();
      store.audit({ actor: 'android', action: 'pair', target: 'hub', outcome: 'ok' });
      const hubUrl = resolvePublicUrl(runtime, state.config, req);
      return json(res, 200, {
        ok: true,
        hubUrl,
        token: state.config.token,
        assistantName: state.config.profile?.assistantName || 'Jarvis',
      });
    }

    // ── Authenticated API ────────────────────────────────────────────────
    if (pathname.startsWith('/api/') && pathname !== '/api/health' && pathname !== '/api/setup/status') {
      const runnerEndpoint = isRunnerEndpoint(method, pathname);
      if (!isAuthed(req) && !(runnerEndpoint && isRunnerAuthed(req))) return authFail(res);
    }

    if (method === 'GET' && pathname === '/api/capabilities') {
      return json(res, 200, {
        ok: true,
        hubVersion: VERSION,
        api: 1,
        client: 'jarvis-community',
        features: ['chat', 'streaming', 'notifications', 'voice', 'home-assistant', 'agents', 'updates', 'pairing', 'memory'],
      });
    }

    if (method === 'GET' && pathname === '/api/settings') {
      const pub = publicSettings(runtime, state);
      return json(res, 200, {
        ok: true,
        settings: {
          ...pub,
          pairing: {
            available: true,
            hubUrl: resolvePublicUrl(runtime, state.config, req),
          },
        },
      });
    }

    if (method === 'PUT' && pathname === '/api/settings') {
      try {
        const body = await readJsonBody(req);
        const before = { host: runtime.host, port: runtime.port };
        const next = settingsInputToConfig(state.config, body, runtime);
        if (next.agent.enabled && !next.runnerToken) next.runnerToken = randomToken(32);
        if (!next.runnerToken) next.runnerToken = randomToken(32);
        if (next.addons.watch) next.addons.mobile = true;
        state.config = next;
        home.invalidate();
        saveState(runtime, state);
        store.audit({ actor: 'owner', action: 'settings.updated', target: 'hub', outcome: 'ok' });
        const changedNetwork = before.host !== (state.config.network?.host || runtime.host) || before.port !== Number(state.config.network?.port || runtime.port);
        if (changedNetwork) scheduleNetworkApply();
        return json(res, 200, { ok: true, restartingNetwork: changedNetwork, settings: { ...publicSettings(runtime, state), pairing: { available: true, hubUrl: resolvePublicUrl(runtime, state.config, req) } } });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }

    if (method === 'POST' && pathname === '/api/settings/test-provider') {
      const body = await readJsonBody(req);
      const provider = providerFromInput(body, state.config.provider);
      try {
        const result = await testProvider(provider);
        return json(res, 200, { ok: true, latencyMs: result.latencyMs, model: result.model });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }
    if (method === 'POST' && pathname === '/api/settings/test-home') {
      const body = await readJsonBody(req);
      const url = String(body.url || state.config.homeAssistant?.url || '').trim();
      const token = String(body.token || state.config.homeAssistant?.token || '').trim();
      try {
        const result = await testHome(url, token);
        return json(res, 200, { ok: true, message: result.message, entities: result.entities });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }
    if (method === 'POST' && pathname === '/api/settings/test-voice') {
      const body = await readJsonBody(req);
      const voice = voiceFromFlat(body, state.config.voice);
      voice.enabled = true;
      const result = await testVoice(voice);
      return json(res, 200, { ok: result.ok, stt: result.stt, tts: result.tts, notes: result.notes });
    }
    if (method === 'POST' && pathname === '/api/settings/rotate-token') {
      const token = randomToken(32);
      state.config.token = token;
      saveState(runtime, state);
      res.setHeader('Set-Cookie', cookieString(req, sessionValue(token)));
      store.audit({ actor: 'owner', action: 'token.rotated', target: 'hub', outcome: 'ok' });
      return json(res, 200, { ok: true, token });
    }
    if (method === 'POST' && pathname === '/api/settings/rotate-runner-token') {
      state.config.runnerToken = randomToken(32);
      saveState(runtime, state);
      store.audit({ actor: 'owner', action: 'runner-token.rotated', target: 'hub', outcome: 'ok' });
      return json(res, 200, { ok: true, runnerToken: state.config.runnerToken });
    }

    // ── Voice (raw audio in, raw audio out) ──────────────────────────────
    if (method === 'POST' && pathname === '/api/stt') {
      try {
        if (!state.config.voice?.enabled) return json(res, 503, { ok: false, error: 'Voice is not enabled. Turn it on in Settings.' });
        const mime = String(req.headers['content-type'] || 'audio/wav').split(';')[0].trim() || 'audio/wav';
        const audio = await readRequestBody(req, 25 * 1024 * 1024);
        if (!audio.length) return json(res, 400, { ok: false, error: 'No audio was received.' });
        const result = await transcribe(state.config.voice, audio, mime);
        return json(res, 200, { ok: true, text: result.text, provider: result.provider, model: result.model, ms: result.ms });
      } catch (e) {
        const status = e?.status && Number.isInteger(e.status) ? e.status : 502;
        return json(res, status, { ok: false, error: secretError(e) });
      }
    }
    if (method === 'POST' && pathname === '/api/tts') {
      try {
        const body = await readJsonBody(req, 64 * 1024);
        const result = await synthesize(state.config.voice, String(body.text || ''));
        res.writeHead(200, {
          'Content-Type': result.contentType,
          'Content-Length': result.audio.length,
          'Cache-Control': 'no-store',
          'X-Content-Type-Options': 'nosniff',
        });
        return res.end(result.audio);
      } catch (e) {
        const status = e?.status && Number.isInteger(e.status) ? e.status : 502;
        return json(res, status, { ok: false, error: secretError(e) });
      }
    }

    // ── Chat ─────────────────────────────────────────────────────────────
    if (method === 'POST' && pathname === '/v1/chat/completions') {
      const body = await readJsonBody(req, 1024 * 1024);
      if (!Array.isArray(body.messages) || !body.messages.length) return json(res, 400, { ok: false, error: 'messages[] is required.' });
      const session = String(body.session || req.headers['x-jarvis-session'] || 'main').slice(0, 80) || 'main';
      let result;
      try {
        result = await runChat({
          config: state.config,
          store,
          home,
          session,
          messages: body.messages,
          agentStatus: store.progressView(state.config.provider?.model || '').runnerSeenAt ? { runnerSeenAt: store.progressView().runnerSeenAt } : null,
        });
      } catch (e) {
        const message = secretError(e);
        appendLog(logPath, `${nowIso()} chat failed: ${message}`);
        return json(res, 502, { ok: false, error: message });
      }
      const created = Math.floor(Date.now() / 1000);
      const id = `chatcmpl-${randomId('c')}`;
      const jarvis = {
        model: result.model,
        source: result.provider,
        requested: state.config.provider.model,
        actual: result.model,
        fallback: false,
        fallbackChain: [],
        tools: result.tools.map((name) => ({ name, ok: true, summary: 'called' })),
        usage: result.usage,
        timing: { firstMs: result.timing.totalMs, totalMs: result.timing.totalMs },
        tps: result.timing.totalMs > 0 ? Math.round((result.usage.completion_tokens || 0) / (result.timing.totalMs / 1000)) : 0,
        tpsEstimated: true,
      };
      if (body.stream === true) {
        res.writeHead(200, {
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache, no-transform',
          Connection: 'keep-alive',
          'X-Accel-Buffering': 'no',
        });
        const write = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
        const text = result.content;
        const chars = Array.from(text);
        for (let i = 0; i < chars.length; i += 24) {
          write({
            id,
            object: 'chat.completion.chunk',
            created,
            model: result.model,
            choices: [{ index: 0, delta: { content: chars.slice(i, i + 24).join('') }, finish_reason: null }],
          });
        }
        write({
          id, object: 'chat.completion.chunk', created, model: result.model,
          choices: [{ index: 0, delta: {}, finish_reason: 'stop' }],
        });
        res.write(`data: ${JSON.stringify({ id, object: 'chat.completion.chunk', created, model: result.model, choices: [], usage: result.usage, jarvis })}\n\n`);
        res.write('data: [DONE]\n\n');
        return res.end();
      }
      return json(res, 200, {
        id,
        object: 'chat.completion',
        created,
        model: result.model,
        choices: [{ index: 0, message: { role: 'assistant', content: result.content }, finish_reason: 'stop' }],
        usage: result.usage,
        jarvis,
        session,
      });
    }

    // ── Conversation convenience ─────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/conversation') {
      const session = String(url.searchParams.get('session') || 'main').slice(0, 80);
      return json(res, 200, { ok: true, session, messages: store.getConversation(session) });
    }

    // ── Notifications ────────────────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/notifications/stream') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        Connection: 'keep-alive',
        'X-Accel-Buffering': 'no',
      });
      const send = (item) => {
        if (res.writableEnded) return;
        res.write(`data: ${JSON.stringify(store.notificationsForResponse([item])[0])}\n\n`);
      };
      res.write(': connected\n\n');
      const cutoff = Date.now() - 24 * 60 * 60 * 1000;
      for (const n of store.listNotifications(100).reverse()) {
        if (new Date(n.createdAt).getTime() > cutoff) send(n);
      }
      const unsubscribe = store.subscribeNotifications(send);
      const ping = setInterval(() => {
        if (!res.writableEnded) res.write(': ping\n\n');
      }, 25000);
      const cleanup = () => {
        clearInterval(ping);
        unsubscribe();
      };
      req.on('close', cleanup);
      res.on('close', cleanup);
      return;
    }
    if (method === 'GET' && pathname === '/api/notifications') {
      const limit = Number(url.searchParams.get('limit') || 50);
      return json(res, 200, { ok: true, notifications: store.notificationsForResponse(store.listNotifications(limit)) });
    }
    if (method === 'POST' && pathname.startsWith('/api/notification/') && pathname.includes('/action/')) {
      const parts = pathname.split('/').filter(Boolean); // api, notification, id, action, actionId
      const notificationId = parts[2];
      const action = parts[4];
      const notification = store.getNotification(notificationId);
      if (!notification) return json(res, 404, { ok: false, error: 'Notification not found.' });
      if (!notification.proposalId) return json(res, 400, { ok: false, error: 'That notification has no action.' });
      if (action !== 'accept' && action !== 'decline') return json(res, 400, { ok: false, error: 'Unknown notification action.' });
      const result = await resolveProposal({ store, home, id: notification.proposalId, decision: action, actor: 'notification' });
      return json(res, result.ok ? 200 : (result.status || 400), result);
    }

    // ── Approvals / proposals ────────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/approvals') {
      const proposals = store.pendingProposals().map((p) => ({
        id: p.id, question: p.question, source: p.source, ageSec: Math.max(0, Math.floor((Date.now() - new Date(p.createdAt).getTime()) / 1000)), createdAt: p.createdAt,
      }));
      return json(res, 200, {
        ok: true,
        count: proposals.length,
        proposals,
        tasks: [],
        route: { mode: 'both', effective: 'both', reason: 'Phone and HUD may both answer.' },
      });
    }
    if (method === 'GET' && pathname === '/api/proposals') {
      const list = store.listProposals(50);
      return json(res, 200, {
        ok: true,
        proposals: list.map((p) => ({ id: p.id, question: p.question, status: p.status, at: p.createdAt })),
        recent: list.map((p) => ({ id: p.id, question: p.question, status: p.status, at: p.createdAt })),
      });
    }
    if (method === 'POST' && pathname.startsWith('/api/proposal/')) {
      const parts = pathname.split('/').filter(Boolean); // api, proposal, id, verb
      const id = parts[2];
      const verb = parts[3];
      if (verb !== 'accept' && verb !== 'decline') return json(res, 400, { ok: false, error: 'Unknown proposal action.' });
      const result = await resolveProposal({ store, home, id, decision: verb, actor: 'owner' });
      return json(res, result.ok ? 200 : (result.status || 400), result);
    }
    if (method === 'GET' && pathname === '/api/jobs/progress') {
      return json(res, 200, store.progressView(state.config.provider?.model || ''));
    }

    // ── Home Assistant ───────────────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/home') {
      const view = await home.states();
      return json(res, 200, view);
    }
    if (method === 'POST' && pathname === '/api/home/service') {
      try {
        if (!state.config.homeAssistant?.allowControl) return json(res, 403, { ok: false, error: 'Home Assistant control is disabled. Enable it in Settings first.' });
        const body = await readJsonBody(req);
        const result = await home.callService(body);
        store.audit({ actor: 'owner', action: 'ha.service', target: `${body.domain}.${body.service}`, outcome: 'ok' });
        return json(res, 200, result);
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }

    // ── Memory ───────────────────────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/memory') {
      return json(res, 200, { ok: true, facts: store.listFacts() });
    }
    if (method === 'POST' && pathname === '/api/memory') {
      try {
        const body = await readJsonBody(req);
        const fact = store.addFact(body.text);
        return json(res, 200, { ok: true, fact });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }
    if (method === 'DELETE' && pathname.startsWith('/api/memory/')) {
      const id = pathname.split('/').filter(Boolean)[2];
      const removed = store.removeFact(id);
      return json(res, removed ? 200 : 404, removed ? { ok: true } : { ok: false, error: 'Fact not found.' });
    }

    // ── Agent tasks / runner protocol ────────────────────────────────────
    if (method === 'GET' && pathname === '/api/tasks') {
      return json(res, 200, { ok: true, tasks: store.listTasks(Number(url.searchParams.get('limit') || 50)) });
    }
    if (method === 'POST' && pathname === '/api/tasks') {
      try {
        const body = await readJsonBody(req, 256 * 1024);
        if (!state.config.agent?.enabled) return json(res, 403, { ok: false, error: 'Agent runners are disabled in Settings.' });
        const task = store.createTask({ text: body.text, source: 'hud' });
        store.addNotification({
          title: 'JARVIS · agent task queued', message: task.text.slice(0, 300), open: '/', actions: [],
          kind: 'agent', key: `agent:${task.id}`, taskId: task.id,
        });
        store.audit({ actor: 'owner', action: 'agent.queued', target: task.id, outcome: 'queued' });
        return json(res, 200, { ok: true, task });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }
    if (pathname.startsWith('/api/agent/')) {
      if (method === 'GET' && pathname === '/api/agent/status') {
        return json(res, 200, { ok: true, enabled: Boolean(state.config.agent?.enabled), hasRunnerToken: Boolean(state.config.runnerToken), runnerSeenAt: store.progressView().runnerSeenAt });
      }
      if (method === 'GET' && pathname === '/api/agent/tasks') {
        if (!state.config.agent?.enabled) return json(res, 403, { ok: false, error: 'Agent runners are disabled.' });
        store.markRunnerSeen(url.searchParams.get('host') || req.headers['x-jarvis-runner'] || 'runner');
        return json(res, 200, {
          ok: true,
          tasks: store.queuedTasks().slice(0, 20),
          paused: false,
          reason: null,
          queue: { running: store.runningTasks().length, waiting: store.queuedTasks().length },
          recent: store.listTasks(10),
          now: nowIso(),
        });
      }
      if (pathname === '/api/agent/permission' || pathname.startsWith('/api/agent/permission/')) {
        if (method === 'POST') return json(res, 200, { ok: true, pending: false, message: 'This edition has no interactive runner permissions. Runners should use their own sandbox.' });
        return json(res, 404, { ok: false, error: 'No pending runner permission.' });
      }
      return notFound(res);
    }
    if (pathname.startsWith('/api/task/')) {
      const parts = pathname.split('/').filter(Boolean); // api, task, id, verb
      const id = parts[2];
      const verb = parts[3] || '';
      const task = store.getTask(id);
      if (!task) return json(res, 404, { ok: false, error: 'Task not found.' });
      if (method === 'GET' && !verb) return json(res, 200, { ok: true, task });
      if (method === 'POST' && verb === 'cancel') {
        if (!isAuthed(req)) return authFail(res);
        const result = store.cancelTask(id);
        return json(res, result.already ? 409 : 200, { ok: !result.already, task: result.task, message: result.already ? 'That task is already finished.' : 'Task cancelled.' });
      }
      if (method === 'POST' && verb === 'approve') return json(res, 200, { ok: true, text: 'Approved. This version has no coded task approval to apply.' });
      if (method === 'POST' && verb === 'decline') return json(res, 200, { ok: true, text: 'Declined.' });
      // Runner-scoped mutations
      if (method === 'POST' && ['claim', 'note', 'transcript', 'result'].includes(verb)) {
        if (!isRunnerAuthed(req)) return authFail(res);
        if (verb === 'claim') {
          const claimed = store.claimTask(id, url.searchParams.get('host') || req.headers['x-jarvis-runner'] || 'runner');
          if (!claimed) return json(res, 409, { ok: false, error: 'Task is not available to claim.' });
          store.audit({ actor: 'runner', action: 'agent.claim', target: id, outcome: 'running' });
          return json(res, 200, { ok: true, task: claimed });
        }
        if (verb === 'note') {
          const body = await readJsonBody(req, 64 * 1024);
          const updated = store.noteTask(id, { title: body.title, detail: body.detail || body.text });
          return json(res, 200, { ok: true, task: updated });
        }
        if (verb === 'transcript') {
          const body = await readJsonBody(req, 256 * 1024);
          const updated = store.transcriptTask(id, body.text);
          return json(res, 200, { ok: true, task: updated });
        }
        if (verb === 'result') {
          const body = await readJsonBody(req, 512 * 1024);
          const status = body.status === 'done' ? 'done' : body.status === 'cancelled' ? 'cancelled' : 'failed';
          const updated = store.finishTask(id, { status, result: body.result, error: body.error });
          store.audit({ actor: 'runner', action: 'agent.result', target: id, outcome: status });
          if (updated && updated.status === 'done') {
            store.addNotification({
              title: 'JARVIS · done', message: String(body.result || 'The agent finished the task.').slice(0, 500),
              open: '/', actions: [], kind: 'agent', key: `agent:${id}:done`, taskId: id,
            });
          } else if (updated && updated.status === 'failed') {
            store.addNotification({
              title: 'JARVIS · task failed', message: String(body.error || 'The agent could not finish.').slice(0, 500),
              open: '/', actions: [], kind: 'agent', key: `agent:${id}:failed`, taskId: id,
            });
          }
          return json(res, 200, { ok: true, task: updated });
        }
      }
      return notFound(res);
    }

    // ── Compatibility shapes for the Android app ─────────────────────────
    if (method === 'GET' && pathname === '/api/state') {
      return json(res, 200, {
        ok: true,
        store: { state: { disks: {}, containers: { faulted: '' }, alerts: [], updatedAt: nowIso() } },
        containers: { faulted: [] },
        alerts: [],
        brain: { mode: 'community' },
        profile: { assistantName: state.config.profile?.assistantName || 'Jarvis' },
      });
    }
    if (method === 'GET' && pathname === '/api/brief') {
      return json(res, 200, { ok: true, title: `${state.config.profile?.assistantName || 'Jarvis'} is ready`, body: 'Ask me anything. Home Assistant and agent runners can be configured in Settings.', verdict: '' });
    }
    if (method === 'GET' && pathname === '/api/todo') return json(res, 200, { ok: true, sections: [] });
    if (method === 'GET' && pathname === '/api/lanes') return json(res, 200, { ok: true, lanes: [], machine: {}, guards: { online: true }, updatedAt: nowIso() });
    if (method === 'GET' && pathname === '/api/activity') {
      return json(res, 200, {
        ok: true,
        columns: { running: [], waiting: [], attention: [], done: [] },
        counts: {},
        events: [],
        items: [],
        held: false,
        paused: false,
        updatedAt: nowIso(),
      });
    }
    if (method === 'GET' && pathname === '/api/audit') {
      const limit = Math.max(1, Math.min(200, Number(url.searchParams.get('limit') || 20)));
      let actions = [];
      try {
        actions = fs.readFileSync(store.paths.audit, 'utf8').trim().split('\n').filter(Boolean).slice(-limit).reverse().map((line) => {
          try { return JSON.parse(line); } catch { return null; }
        }).filter(Boolean);
      } catch {
        actions = [];
      }
      return json(res, 200, { ok: true, actions });
    }
    if (method === 'GET' && pathname === '/api/parcels') {
      return json(res, 200, { ok: true, inTransit: [], delivered: [], parcels: [] });
    }
    if (method === 'POST' && (pathname === '/api/action/propose' || pathname === '/api/action/apply')) {
      return json(res, 503, { ok: false, error: 'Device and container actions are not available in this edition.' });
    }

    // ── Update check / install ───────────────────────────────────────────
    if (method === 'GET' && pathname === '/api/update/check') {
      const result = await checkForUpdate({
        runtime,
        config: state.config,
        refresh: url.searchParams.get('refresh') === '1' || url.searchParams.get('refresh') === 'true',
      });
      return json(res, 200, result);
    }
    if (method === 'POST' && pathname === '/api/update/install') {
      if (!isAuthed(req)) return authFail(res);
      try {
        const check = await checkForUpdate({ runtime, config: state.config, refresh: true });
        if (!check.ok) return json(res, 400, { ok: false, error: check.reason || 'Update check failed.' });
        if (!check.updateAvailable) return json(res, 409, { ok: false, error: 'JARVIS is already up to date.' });
        if (!check.installable) {
          return json(res, 400, { ok: false, error: isWindows() ? 'Automatic installation is not available for this installation. Download the new installer from the release page and run it; your data folder is kept.' : 'Automatic installation is only available on Windows. Download the release for your server and follow the update instructions.' });
        }
        const repo = String(state.config.updates?.repo || '').trim();
        const release = await fetchLatest(repo, true);
        const download = await downloadVerifiedInstaller({
          runtime, release, destDir: path.join(runtime.dataDir, 'updates'),
        });
        const launched = launchInstaller({ runtime, installerPath: download.installerPath });
        store.audit({ actor: 'owner', action: 'update.started', target: check.latest, outcome: 'started' });
        log(`update installer started for v${check.latest} (pid ${launched.pid})`);
        return json(res, 200, { ok: true, started: true, version: check.latest, sha256: download.sha256, installer: download.installerPath });
      } catch (e) {
        return json(res, 400, { ok: false, error: secretError(e) });
      }
    }

    // ── Pairing code (authenticated) ─────────────────────────────────────
    if (method === 'POST' && pathname === '/api/pairing/new') {
      if (!rateLimit(`pairnew:${clientIp(req)}`, 60, 5 * 60 * 1000)) return json(res, 429, { ok: false, error: 'Too many pairing codes. Wait a moment.' });
      const list = store.createPairingCode();
      const code = shortCode(8);
      const expiresAt = Date.now() + 5 * 60 * 1000;
      list.codes.push({ code, expiresAt, createdAt: nowIso(), used: false });
      list.codes = list.codes.slice(-10);
      store.savePairingCodes();
      const hubUrl = resolvePublicUrl(runtime, state.config, req);
      const pairUrl = `jarvis://pair?url=${encodeURIComponent(hubUrl)}&code=${encodeURIComponent(code)}`;
      return json(res, 200, { ok: true, code, expiresAt: new Date(expiresAt).toISOString(), hubUrl, pairUrl, qrPayload: pairUrl });
    }

    return notFound(res);
  } catch (e) {
    const message = secretError(e);
    log(`error ${method} ${pathname}: ${message}`);
    if (!res.headersSent) {
      const status = e?.status && Number.isInteger(e.status) ? e.status : 500;
      return json(res, status, { ok: false, error: status >= 500 ? `Server error: ${message}` : message });
    }
    try { res.end(); } catch { /* ignore */ }
  }
}

function servePage(res, name) {
  const file = path.join(runtime.publicDir, name);
  if (!fs.existsSync(file)) {
    html(res, 503, `<!doctype html><meta charset="utf-8"><title>JARVIS</title><body style="background:#06090f;color:#e8f1ff;font-family:system-ui;padding:40px"><h1>JARVIS is starting</h1><p>The UI files are not installed yet (${escapeHtml(name)} missing). Reinstall or extract the full release.</p></body>`);
    return;
  }
  return sendFile(res, file, {
    'Content-Security-Policy': "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
  });
}

// ── Startup ──────────────────────────────────────────────────────────────────
function startupBanner() {
  const base = `http://127.0.0.1:${state.config.network?.port || runtime.port}`;
  if (!state.configured) {
    log(`JARVIS Community ${VERSION} — first-run setup`);
    log(`Data folder: ${runtime.dataDir}`);
    log(`Open on this PC: ${base}/setup?code=${state.setupCode}`);
    log(`Setup code (needed from another device): ${state.setupCode}`);
    for (const item of lanAddresses()) {
      log(`LAN setup URL: http://${item.address}:${state.config.network?.port || runtime.port}/setup?code=${state.setupCode}`);
    }
  } else {
    log(`JARVIS Community ${VERSION} is running`);
    log(`HUD: ${base}/`);
    log(`Data folder: ${runtime.dataDir}`);
  }
}

const pidFile = path.join(runtime.dataDir, 'hub.pid');
fs.writeFileSync(pidFile, String(process.pid), 'utf8');

server = http.createServer((req, res) => {
  handler(req, res).catch((e) => {
    log(`unhandled request error: ${secretError(e)}`);
    if (!res.headersSent) json(res, 500, { ok: false, error: 'Server error' });
    else try { res.end(); } catch { /* ignore */ }
  });
});
server.keepAliveTimeout = 65000;
server.headersTimeout = 70000;
server.requestTimeout = 0;
server.on('clientError', (err, socket) => {
  try { socket.end('HTTP/1.1 400 Bad Request\r\n\r\n'); } catch { /* ignore */ }
});
server.on('error', (e) => {
  if (e.code === 'EADDRINUSE') {
    console.error(`JARVIS cannot start: port ${runtime.port} is already in use. Choose another port or stop the other program.`);
  } else {
    console.error(`JARVIS server error: ${secretError(e)}`);
  }
  process.exit(1);
});
server.listen(runtime.port, runtime.host, () => {
  startupBanner();
  for (const addon of ['android', 'wear']) {
    const present = addon === 'android' ? addonFiles(runtime).android : addonFiles(runtime).wear;
    if (present) log(`${addon === 'android' ? 'Android' : 'Wear OS'} add-on payload present`);
  }
});

function shutdown(signal = 'SIGTERM') {
  log(`shutting down (${signal})`);
  try { fs.rmSync(pidFile, { force: true }); } catch { /* ignore */ }
  try { server.close(); server.closeAllConnections?.(); } catch { /* ignore */ }
  setTimeout(() => process.exit(0), 300).unref();
}
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('uncaughtException', (e) => {
  log(`uncaught exception: ${secretError(e)}`);
});
process.on('unhandledRejection', (e) => {
  log(`unhandled rejection: ${secretError(e)}`);
});
