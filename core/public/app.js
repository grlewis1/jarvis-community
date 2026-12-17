/* J.A.R.V.I.S. Community Edition — app shell
   Offline-first: this file only talks to its own hub. No external requests.
   Auth is the HttpOnly jarvis_session cookie set by POST /api/login. */
(function () {
  'use strict';

  /* ── Constants ───────────────────────────────────────────────────────── */

  const TABS = [
    { id: 'chat', label: 'Chat' },
    { id: 'home', label: 'Home' },
    { id: 'agents', label: 'Agents' },
    { id: 'addons', label: 'Add-ons' },
    { id: 'settings', label: 'Settings' },
  ];
  const SETTINGS_SECTIONS = ['profile', 'provider', 'voice', 'home', 'agent', 'addons', 'updates', 'network', 'security'];
  // Presets are taken from the contract; /api/setup/state is only available while
  // the hub is unconfigured, so Settings carries the same known list locally.
  const PRESETS = [
    { id: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-chat', needsKey: true },
    { id: 'openai', label: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini', needsKey: true },
    { id: 'openrouter', label: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', model: '', needsKey: true },
    { id: 'groq', label: 'Groq', baseUrl: 'https://api.groq.com/openai/v1', model: '', needsKey: true },
    { id: 'ollama', label: 'Ollama (local)', baseUrl: 'http://127.0.0.1:11434/v1', model: '', needsKey: false },
    { id: 'lmstudio', label: 'LM Studio (local)', baseUrl: 'http://127.0.0.1:1234/v1', model: '', needsKey: false },
    { id: 'custom', label: 'Custom OpenAI-compatible endpoint', baseUrl: '', model: '', needsKey: false },
  ];
  const CHAT_KEY = 'jarvis.community.chat.v1';
  const DISMISS_KEY = 'jarvis.community.updateDismissed';
  const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
  const MAX_CHAT_MESSAGES = 120;

  const TASK_STATUS = {
    queued: { label: 'Queued', cls: 'badge--warn' },
    running: { label: 'Running', cls: 'badge--info' },
    done: { label: 'Done', cls: 'badge--ok' },
    failed: { label: 'Failed', cls: 'badge--danger' },
    cancelled: { label: 'Cancelled', cls: 'badge--muted' },
  };
  const TOOL_LABELS = {
    remember_fact: 'Remembered fact',
    home_list_entities: 'Home entities',
    home_get_state: 'Home state',
    home_call_service: 'Home approval',
    delegate_to_agent: 'Agent task queued',
  };
  const DOMAIN_LABELS = {
    light: 'Light', switch: 'Switch', fan: 'Fan', cover: 'Cover', climate: 'Climate',
    media_player: 'Media', scene: 'Scene', sensor: 'Sensor', binary_sensor: 'Binary sensor',
    lock: 'Lock', alarm_control_panel: 'Alarm', camera: 'Camera', script: 'Script',
    automation: 'Automation', person: 'Person', input_boolean: 'Toggle', humidifier: 'Humidifier',
    vacuum: 'Vacuum', device_tracker: 'Tracker', weather: 'Weather', sun: 'Sun', zone: 'Zone',
  };
  const DOWNLOAD_ICONS = {
    android: '<svg viewBox="0 0 24 24" aria-hidden="true" focusable="false"><rect x="7" y="3" width="10" height="18" rx="2.4" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M10.5 17.6h3" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/><circle cx="12" cy="6.3" r="0.9" fill="currentColor"/></svg>',
    watch: '<svg viewBox="0 0 24 24" aria-hidden="true" focusable="false"><rect x="8" y="6.5" width="8" height="11" rx="2.4" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M9.5 6.5l.6-3h3.8l.6 3M9.5 17.5l.6 3h3.8l.6-3M6 10.5H3.5M6 13.5H3.5M20.5 10.5H18M20.5 13.5H18" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  };

  /* ── State ───────────────────────────────────────────────────────────── */

  const state = {
    booted: false,
    authLost: false,
    tab: null,
    connection: 'checking',
    health: null,
    settings: null,
    settingsSection: 'profile',
    timers: [],
    healthInFlight: false,
    chat: {
      messages: [],
      session: '',
      streaming: false,
      controller: null,
      stream: null,
      runId: 0,
      pinned: true,
      renderQueued: false,
    },
    approvals: { items: [], inFlight: false, loaded: false, pending: null },
    home: { data: null, loaded: false, inFlight: false, error: null, filter: '', actionInFlight: false, override: null },
    agents: { tasks: [], status: null, loaded: false, inFlight: false, error: null, creating: false, cancelling: null },
    pairing: { code: '', pairUrl: '', hubUrl: '', expiresAt: 0, loading: false },
    update: { phase: 'idle', data: null, error: '', reason: '', manual: false, checking: false, installedVersion: '', dismissed: '' },
    pendingManualUpdateCheck: false,
  };

  /* ── Tiny helpers ────────────────────────────────────────────────────── */

  const byId = (id) => document.getElementById(id);
  const qs = (selector, root = document) => root.querySelector(selector);
  const qsa = (selector, root = document) => Array.from(root.querySelectorAll(selector));

  function append(node, children) {
    const list = Array.isArray(children) ? children : [children];
    for (const item of list.flat(Infinity)) {
      if (item === null || item === undefined || item === false) continue;
      node.append(item instanceof Node ? item : document.createTextNode(String(item)));
    }
  }

  function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs)) {
      if (value === null || value === undefined || value === false) continue;
      if (key === 'class') node.className = value;
      else if (key === 'text') node.textContent = value;
      else if (key === 'dataset') Object.assign(node.dataset, value);
      else if (value === true) node.setAttribute(key, '');
      else node.setAttribute(key, String(value));
    }
    append(node, children);
    return node;
  }

  function reduceMotion() {
    try { return window.matchMedia('(prefers-reduced-motion: reduce)').matches; } catch { return false; }
  }

  function toast(message, kind = 'info') {
    const host = byId('toasts');
    if (!host) return;
    const node = el('div', {
      class: 'toast toast--' + (kind === 'error' || kind === 'success' ? kind : 'info'),
      role: kind === 'error' ? 'alert' : 'status',
      text: String(message || ''),
    });
    host.append(node);
    while (host.children.length > 4) host.firstElementChild.remove();
    setTimeout(() => { try { node.remove(); } catch { /* ignore */ } }, kind === 'error' ? 7000 : 4400);
  }

  function setBusy(button, busy) {
    if (!button) return;
    const on = Boolean(busy);
    button.classList.toggle('is-busy', on);
    button.disabled = on;
    if (on) button.setAttribute('aria-busy', 'true');
    else button.removeAttribute('aria-busy');
  }

  function setResult(node, kind, text) {
    if (!node) return;
    node.hidden = false;
    node.dataset.kind = kind;
    node.textContent = String(text || '');
  }

  function clearResult(node) {
    if (!node) return;
    node.hidden = true;
    node.textContent = '';
    node.removeAttribute('data-kind');
  }

  function setBadge(node, text, cls) {
    if (!node) return;
    node.textContent = text || '';
    node.className = 'badge' + (cls ? ' ' + cls : '');
  }

  async function copyText(text) {
    const value = String(text || '');
    if (!value) return false;
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(value);
        return true;
      }
    } catch { /* fall through */ }
    try {
      const area = document.createElement('textarea');
      area.value = value;
      area.setAttribute('readonly', '');
      area.style.position = 'fixed';
      area.style.top = '-1000px';
      area.style.opacity = '0';
      document.body.append(area);
      area.select();
      area.setSelectionRange(0, area.value.length);
      const ok = document.execCommand('copy');
      area.remove();
      return ok;
    } catch {
      return false;
    }
  }

  function isHttpUrl(value) {
    return /^https?:\/\/[^\s]+$/i.test(String(value || '').trim());
  }

  function isValidTimezone(value) {
    try {
      new Intl.DateTimeFormat('en-GB', { timeZone: String(value || '') }).format(new Date());
      return true;
    } catch {
      return false;
    }
  }

  function isLoopbackHost(hostname) {
    return /^(localhost|127\.0\.0\.1|\[::1\]|::1)$/i.test(String(hostname || ''));
  }

  function isLoopbackUrl(value) {
    try { return isLoopbackHost(new URL(value).hostname); } catch { return true; }
  }

  function relativeTime(value) {
    if (!value) return '';
    const t = typeof value === 'number' ? value : Date.parse(value);
    if (!Number.isFinite(t)) return '';
    const diff = Date.now() - t;
    if (diff < 0) return 'just now';
    const sec = Math.floor(diff / 1000);
    if (sec < 10) return 'just now';
    if (sec < 60) return sec + 's ago';
    const min = Math.floor(sec / 60);
    if (min < 60) return min + 'm ago';
    const hr = Math.floor(min / 60);
    if (hr < 24) return hr + 'h ago';
    const days = Math.floor(hr / 24);
    if (days < 7) return days + 'd ago';
    try { return new Date(t).toLocaleDateString(undefined, { day: 'numeric', month: 'short' }); } catch { return ''; }
  }

  function formatTime(iso) {
    const t = Date.parse(iso);
    if (!Number.isFinite(t)) return '';
    try { return new Date(t).toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' }); } catch { return ''; }
  }

  function formatDate(value) {
    const t = Date.parse(value);
    if (!Number.isFinite(t)) return '';
    try { return new Date(t).toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' }); } catch { return ''; }
  }

  function formatDuration(ms) {
    const n = Number(ms);
    if (!Number.isFinite(n)) return '';
    if (n < 1000) return Math.max(0, Math.round(n)) + ' ms';
    return (n / 1000).toFixed(1) + ' s';
  }

  function safeExternalUrl(value, { httpsOnly = false } = {}) {
    try {
      const url = new URL(String(value || ''), location.origin);
      if (url.protocol !== 'https:' && (httpsOnly || url.protocol !== 'http:')) return '';
      return url.href;
    } catch {
      return '';
    }
  }

  function focusSafe(node) {
    if (!node) return;
    try { node.focus(); } catch { /* ignore */ }
  }

  function saveLocal(key, value) {
    try { localStorage.setItem(key, value); } catch { /* storage unavailable */ }
  }

  function readLocal(key) {
    try { return localStorage.getItem(key); } catch { return null; }
  }

  function saveSession(key, value) {
    try { sessionStorage.setItem(key, value); } catch { /* storage unavailable */ }
  }

  function readSession(key) {
    try { return sessionStorage.getItem(key); } catch { return null; }
  }

  /* ── API + connection ────────────────────────────────────────────────── */

  class ApiError extends Error {
    constructor(status, message, data) {
      super(message);
      this.name = 'ApiError';
      this.status = status;
      this.data = data || null;
    }
  }

  async function api(path, { method = 'GET', body, signal } = {}) {
    const init = {
      method,
      credentials: 'same-origin',
      cache: 'no-store',
      signal,
      headers: { Accept: 'application/json' },
    };
    if (body !== undefined) {
      init.headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }
    let res;
    try {
      res = await fetch(path, init);
    } catch (error) {
      if (error && error.name === 'AbortError') throw error;
      setConnection('offline');
      throw new ApiError(0, 'Could not reach the hub. Check that it is running and try again.');
    }
    let data = null;
    const text = await res.text();
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    if (res.status === 401) {
      handleAuthLost();
      throw new ApiError(401, (data && data.error) || 'Your session has expired. Sign in again.', data);
    }
    setConnection('online');
    if (!res.ok) {
      throw new ApiError(res.status, (data && data.error) || `The hub returned an error (${res.status}).`, data);
    }
    return data;
  }

  let authLost = false;
  function handleAuthLost() {
    if (authLost) return;
    authLost = true;
    state.authLost = true;
    try { location.replace('/login'); } catch { location.href = '/login'; }
  }

  function setConnection(next) {
    if (!['online', 'offline', 'checking'].includes(next)) return;
    const prev = state.connection;
    state.connection = next;
    const pill = byId('connPill');
    if (pill) pill.dataset.state = next;
    const text = byId('connText');
    if (text) text.textContent = next === 'online' ? 'Hub online' : next === 'offline' ? 'Hub unreachable' : 'Connecting…';
    const version = byId('connVersion');
    if (version) version.textContent = state.health && state.health.version ? 'v' + state.health.version : '';
    if (prev === 'offline' && next === 'online' && state.booted) {
      toast('Reconnected to the hub.', 'success');
      refreshActiveView();
    }
  }

  async function pollHealth() {
    if (state.healthInFlight) return;
    state.healthInFlight = true;
    try {
      const res = await fetch('/api/health', { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'application/json' } });
      if (!res.ok) throw new Error('health');
      const data = await res.json();
      state.health = data;
      if (data && data.configured === false) {
        try { location.replace('/setup'); } catch { location.href = '/setup'; }
        return;
      }
      setConnection('online');
    } catch {
      setConnection('offline');
    } finally {
      state.healthInFlight = false;
    }
  }

  function refreshActiveView() {
    if (!state.booted) return;
    if (state.tab === 'home') refreshHome({ silent: true });
    if (state.tab === 'agents') refreshAgents({ silent: true });
    if (state.tab === 'addons') { refreshAddonsUI(); updatePairingCountdown(); }
    if (state.tab === 'chat') refreshApprovals({ silent: true });
  }

  /* ── QR (qrcode-generator, MIT, vendored locally) ────────────────────── */

  function makeQrSvg(payload, altText) {
    const factory = window.qrcode;
    if (typeof factory !== 'function') throw new Error('QR library is not available');
    if (factory.stringToBytesFuncs && factory.stringToBytesFuncs['UTF-8']) {
      factory.stringToBytes = factory.stringToBytesFuncs['UTF-8'];
    }
    const qr = factory(0, 'M');
    qr.addData(payload, 'Byte');
    qr.make();
    return qr.createSvgTag({ cellSize: 4, margin: 16, scalable: true, alt: { text: altText } });
  }

  function renderQr(host, payload, altText) {
    if (!host) return false;
    try {
      host.innerHTML = makeQrSvg(payload, altText);
      host.hidden = false;
      return true;
    } catch {
      host.replaceChildren();
      return false;
    }
  }

  /* ── Confirm dialog ──────────────────────────────────────────────────── */

  let pendingConfirm = null;

  function showConfirm({ title, body, confirmLabel = 'Confirm', cancelLabel = 'Cancel', tone = 'danger' }) {
    const dialog = byId('confirmDialog');
    if (!dialog || typeof dialog.showModal !== 'function') {
      return Promise.resolve(window.confirm((title || 'Confirm') + '\n\n' + (body || '')));
    }
    return new Promise((resolve) => {
      pendingConfirm = resolve;
      byId('confirmTitle').textContent = title || 'Confirm';
      byId('confirmBody').textContent = body || '';
      const ok = byId('confirmOkBtn');
      ok.textContent = confirmLabel || 'Confirm';
      ok.className = 'btn ' + (tone === 'danger' ? 'btn-danger' : 'btn-primary');
      const cancel = byId('confirmCancelBtn');
      cancel.textContent = cancelLabel || 'Cancel';
      const icon = qs('.modal-icon', dialog);
      if (icon) icon.dataset.tone = tone === 'danger' ? 'danger' : '';
      try { dialog.showModal(); } catch { settleConfirm(false); return; }
      requestAnimationFrame(() => focusSafe(cancel));
    });
  }

  function settleConfirm(value) {
    const resolve = pendingConfirm;
    pendingConfirm = null;
    const dialog = byId('confirmDialog');
    if (dialog && dialog.open) {
      try { dialog.close(); } catch { /* ignore */ }
    }
    if (resolve) resolve(Boolean(value));
  }

  function bindDialog() {
    const dialog = byId('confirmDialog');
    if (!dialog) return;
    byId('confirmOkBtn').addEventListener('click', () => settleConfirm(true));
    byId('confirmCancelBtn').addEventListener('click', () => settleConfirm(false));
    dialog.addEventListener('cancel', (event) => { event.preventDefault(); settleConfirm(false); });
    dialog.addEventListener('click', (event) => { if (event.target === dialog) settleConfirm(false); });
    dialog.addEventListener('close', () => { if (pendingConfirm) { const resolve = pendingConfirm; pendingConfirm = null; resolve(false); } });
  }

  /* ── Markdown-ish rendering (safe DOM, no HTML injection) ────────────── */

  const INLINE_RE = /(`+)([\s\S]*?)\1|\[([^\]\n]+)\]\(([^)\s]+)\)|(https?:\/\/[^\s<>]+)|(\*\*[^*\n]+\*\*)|(__[^_\n]+__)|(~~[^~\n]+~~)|(\*[^*\n]+\*)|(_[^_\n]+_)/g;

  function countChar(text, ch) {
    let n = 0;
    for (const c of text) if (c === ch) n += 1;
    return n;
  }

  function splitTrailingPunct(raw) {
    let end = raw.length;
    while (end > 0) {
      const ch = raw[end - 1];
      if ('.,;:!?'.includes(ch)) { end -= 1; continue; }
      if (ch === ')' && countChar(raw.slice(0, end), '(') < countChar(raw.slice(0, end), ')')) { end -= 1; continue; }
      if (ch === ']' && countChar(raw.slice(0, end), '[') < countChar(raw.slice(0, end), ']')) { end -= 1; continue; }
      break;
    }
    return [raw.slice(0, end), raw.slice(end)];
  }

  function appendInline(parent, text, depth = 0) {
    const source = String(text === null || text === undefined ? '' : text);
    if (!source) return;
    if (depth > 4) {
      parent.append(document.createTextNode(source));
      return;
    }
    // A fresh RegExp per call keeps lastIndex local across recursive calls.
    const re = new RegExp(INLINE_RE.source, 'g');
    let last = 0;
    let match;
    while ((match = re.exec(source)) !== null) {
      if (match.index > last) parent.append(document.createTextNode(source.slice(last, match.index)));
      last = re.lastIndex;
      if (match[2] !== undefined) {
        parent.append(el('code', { text: match[2].replace(/^ /, '').replace(/ $/, '') }));
      } else if (match[3] !== undefined) {
        const href = safeExternalUrl(match[4]);
        if (href) {
          const link = el('a', { href, target: '_blank', rel: 'noopener noreferrer nofollow' });
          appendInline(link, match[3], depth + 1);
          parent.append(link);
        } else {
          parent.append(document.createTextNode(match[0]));
        }
      } else if (match[5] !== undefined) {
        const [clean, trailing] = splitTrailingPunct(match[5]);
        const href = safeExternalUrl(clean);
        if (href) {
          parent.append(el('a', { href, target: '_blank', rel: 'noopener noreferrer nofollow', text: clean }));
          if (trailing) parent.append(document.createTextNode(trailing));
        } else {
          parent.append(document.createTextNode(match[0]));
        }
      } else if (match[6] !== undefined || match[7] !== undefined) {
        const token = match[6] !== undefined ? match[6] : match[7];
        const strong = el('strong');
        appendInline(strong, token.slice(2, -2), depth + 1);
        parent.append(strong);
      } else if (match[8] !== undefined) {
        const del = el('del');
        appendInline(del, match[8].slice(2, -2), depth + 1);
        parent.append(del);
      } else if (match[9] !== undefined || match[10] !== undefined) {
        const token = match[9] !== undefined ? match[9] : match[10];
        const em = el('em');
        appendInline(em, token.slice(1, -1), depth + 1);
        parent.append(em);
      } else {
        parent.append(document.createTextNode(match[0]));
      }
    }
    if (last < source.length) parent.append(document.createTextNode(source.slice(last)));
  }

  function blockKind(line) {
    if (/^\s{0,3}```/.test(line)) return 'fence';
    if (/^\s{0,3}#{1,6}\s+/.test(line)) return 'heading';
    if (/^\s{0,3}([-*_])(?:\s*\1){2,}\s*$/.test(line)) return 'hr';
    if (/^\s{0,3}>\s?/.test(line)) return 'quote';
    if (/^\s{0,3}[-*+]\s+/.test(line)) return 'ul';
    if (/^\s{0,3}\d+[.)]\s+/.test(line)) return 'ol';
    return '';
  }

  function buildCodeBlock(code, lang, open) {
    const block = el('div', { class: 'code-block' });
    const head = el('div', { class: 'code-head' }, el('span', { class: 'code-lang', text: lang || 'code' }));
    if (!open && code) {
      const button = el('button', { type: 'button', class: 'code-copy', text: 'Copy', 'aria-label': 'Copy code' });
      button.addEventListener('click', async () => {
        const ok = await copyText(code);
        if (ok) {
          button.textContent = 'Copied';
          toast('Code copied.', 'success');
          setTimeout(() => { if (button.isConnected) button.textContent = 'Copy'; }, 1400);
        } else {
          toast('Could not copy. Select the code and copy it manually.', 'error');
        }
      });
      head.append(button);
    }
    block.append(head, el('pre', {}, el('code', { text: code })));
    return block;
  }

  function renderMarkdown(container, text, { streaming = false } = {}) {
    if (!container) return;
    const source = String(text === null || text === undefined ? '' : text).replace(/\r\n?/g, '\n');
    const lines = source.split('\n');
    const fragment = document.createDocumentFragment();
    let i = 0;
    while (i < lines.length) {
      const line = lines[i];
      if (!line.trim()) { i += 1; continue; }

      if (/^\s{0,3}```/.test(line)) {
        const info = line.replace(/^\s{0,3}```+/, '').trim().split(/\s+/)[0] || '';
        const codeLines = [];
        i += 1;
        let closed = false;
        while (i < lines.length) {
          if (/^\s{0,3}```+\s*$/.test(lines[i])) { closed = true; i += 1; break; }
          codeLines.push(lines[i]);
          i += 1;
        }
        fragment.append(buildCodeBlock(codeLines.join('\n'), info, streaming && !closed));
        continue;
      }

      const heading = line.match(/^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$/);
      if (heading) {
        const level = Math.min(6, heading[1].length + 2);
        const node = el('h' + level);
        appendInline(node, heading[2]);
        fragment.append(node);
        i += 1;
        continue;
      }

      if (/^\s{0,3}([-*_])(?:\s*\1){2,}\s*$/.test(line)) {
        fragment.append(el('hr'));
        i += 1;
        continue;
      }

      if (/^\s{0,3}>\s?/.test(line)) {
        const quoteLines = [];
        while (i < lines.length && /^\s{0,3}>\s?/.test(lines[i])) {
          quoteLines.push(lines[i].replace(/^\s{0,3}>\s?/, ''));
          i += 1;
        }
        const quote = el('blockquote');
        quoteLines.forEach((quoteLine, index) => {
          if (index) quote.append(el('br'));
          appendInline(quote, quoteLine);
        });
        fragment.append(quote);
        continue;
      }

      const isOrdered = /^\s{0,3}\d+[.)]\s+/.test(line);
      if (isOrdered || /^\s{0,3}[-*+]\s+/.test(line)) {
        const list = el(isOrdered ? 'ol' : 'ul');
        if (isOrdered) {
          const start = Number(line.trim().match(/^(\d+)/)?.[1]);
          if (Number.isFinite(start) && start !== 1) list.setAttribute('start', String(start));
        }
        while (i < lines.length) {
          const itemMatch = isOrdered
            ? lines[i].match(/^\s{0,3}\d+[.)]\s+(.*)$/)
            : lines[i].match(/^\s{0,3}[-*+]\s+(.*)$/);
          if (!itemMatch) break;
          const item = el('li');
          appendInline(item, itemMatch[1]);
          list.append(item);
          i += 1;
        }
        fragment.append(list);
        continue;
      }

      const paraLines = [];
      while (i < lines.length && lines[i].trim() && !blockKind(lines[i])) {
        paraLines.push(lines[i]);
        i += 1;
      }
      if (!paraLines.length) {
        paraLines.push(line);
        i += 1;
      }
      const paragraph = el('p');
      paraLines.forEach((paraLine, index) => {
        if (index) paragraph.append(el('br'));
        appendInline(paragraph, paraLine);
      });
      fragment.append(paragraph);
    }
    container.replaceChildren(fragment);
    if (streaming) container.append(el('span', { class: 'stream-cursor', 'aria-hidden': 'true' }));
  }

  /* ── Chat ────────────────────────────────────────────────────────────── */

  function assistantName() {
    return (state.settings && state.settings.profile && state.settings.profile.assistantName) || 'Jarvis';
  }

  function newSessionId() {
    let id = '';
    try { if (window.crypto && typeof window.crypto.randomUUID === 'function') id = window.crypto.randomUUID(); } catch { /* ignore */ }
    if (!id) {
      id = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10);
    }
    return ('web-' + id).slice(0, 80);
  }

  function hydrateChat() {
    let stored = null;
    try { stored = JSON.parse(readLocal(CHAT_KEY) || 'null'); } catch { stored = null; }
    const messages = [];
    let session = '';
    if (stored && typeof stored === 'object') {
      if (typeof stored.session === 'string') session = stored.session;
      if (Array.isArray(stored.messages)) {
        for (const item of stored.messages) {
          if (!item || typeof item !== 'object') continue;
          if (item.role !== 'user' && item.role !== 'assistant') continue;
          if (typeof item.content !== 'string' || !item.content.trim()) continue;
          messages.push({ role: item.role, content: item.content, at: typeof item.at === 'string' ? item.at : '' });
        }
      }
    }
    state.chat.messages = messages.slice(-MAX_CHAT_MESSAGES);
    state.chat.session = /^web-[a-z0-9-]{8,}$/i.test(session) ? session : newSessionId();
    state.chat.pinned = true;
    saveChat();
  }

  function saveChat() {
    try {
      const payload = {
        version: 1,
        session: state.chat.session,
        messages: state.chat.messages.slice(-MAX_CHAT_MESSAGES).map((m) => ({ role: m.role, content: m.content, at: m.at || '' })),
      };
      saveLocal(CHAT_KEY, JSON.stringify(payload));
    } catch { /* ignore */ }
  }

  function currentChatMessages() {
    return state.chat.messages
      .filter((m) => (m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string' && m.content.trim())
      .map((m) => ({ role: m.role, content: m.content }));
  }

  function renderMessageMeta(node, meta) {
    if (!node) return;
    node.replaceChildren();
    if (!meta || typeof meta !== 'object') {
      node.hidden = true;
      return;
    }
    if (meta.model) node.append(el('span', { class: 'meta-chip', text: String(meta.model) }));
    if (meta.timing && Number.isFinite(Number(meta.timing.totalMs))) {
      node.append(el('span', { class: 'meta-chip', text: formatDuration(meta.timing.totalMs) }));
    }
    if (Array.isArray(meta.tools)) {
      for (const tool of meta.tools) {
        const name = typeof tool === 'string' ? tool : (tool && tool.name) || '';
        if (!name) continue;
        const ok = typeof tool === 'object' ? tool.ok !== false : true;
        const label = TOOL_LABELS[name] || name;
        node.append(el('span', {
          class: 'meta-chip meta-chip--tool' + (ok ? '' : ' meta-chip--warn'),
          title: (tool && tool.summary) || label,
          text: ok ? label : label + ' (failed)',
        }));
      }
    }
    node.hidden = node.children.length === 0;
  }

  function createMessageElement(message, { streaming = false, getContent = null } = {}) {
    const isUser = message.role === 'user';
    const article = el('article', { class: 'msg msg--' + (isUser ? 'user' : 'assistant') });
    if (!isUser) {
      article.append(el('span', { class: 'msg-avatar' }, el('span', { class: 'reactor-mini', 'aria-hidden': 'true' })));
    }
    const body = el('div', { class: 'msg-body' });
    const head = el('div', { class: 'msg-head' });
    const author = el('span', { class: 'msg-author', text: isUser ? 'You' : assistantName() });
    const timeEl = el('time', { class: 'msg-time', text: message.at ? formatTime(message.at) : '', datetime: message.at || '' });
    const copyBtn = el('button', { type: 'button', class: 'msg-copy', text: 'Copy', 'aria-label': 'Copy message' });
    copyBtn.addEventListener('click', async () => {
      const text = getContent ? getContent() : String(message.content || '');
      const ok = await copyText(text);
      if (ok) {
        copyBtn.textContent = 'Copied';
        toast('Message copied.', 'success');
        setTimeout(() => { if (copyBtn.isConnected) copyBtn.textContent = 'Copy'; }, 1400);
      } else {
        toast('Could not copy. Select the text and copy it manually.', 'error');
      }
    });
    if (isUser) head.append(timeEl, author, copyBtn);
    else head.append(author, timeEl, copyBtn);
    body.append(head);

    const bubble = el('div', { class: 'msg-bubble' });
    const content = el('div', { class: 'msg-content' + (isUser ? '' : ' markdown') });
    if (isUser) {
      content.textContent = String(message.content || '');
    } else if (streaming) {
      content.append(el('span', { class: 'typing', 'aria-hidden': 'true' }, el('span'), el('span'), el('span')));
    } else {
      renderMarkdown(content, String(message.content || ''), { streaming: false });
    }
    bubble.append(content);
    body.append(bubble);

    const meta = el('div', { class: 'msg-meta', hidden: true });
    if (!isUser && !streaming && message.meta) renderMessageMeta(meta, message.meta);
    body.append(meta);
    article.append(body);
    return { article, body, content, meta, timeEl, copyBtn, bubble };
  }

  function updateChatEmpty() {
    const hasMessages = state.chat.messages.length > 0;
    const empty = byId('chatEmpty');
    if (empty) empty.hidden = hasMessages;
    const title = byId('chatEmptyTitle');
    if (title) title.textContent = `Hi, I'm ${assistantName()}.`;
  }

  function renderChat() {
    const list = byId('messageList');
    if (!list) return;
    list.replaceChildren();
    for (const message of state.chat.messages) {
      list.append(createMessageElement(message).article);
    }
    updateChatEmpty();
    updateJumpButton();
  }

  function scrollChatToBottom() {
    const box = byId('messages');
    if (!box) return;
    // Always jump instantly: smooth programmatic scrolling would briefly look
    // "not at bottom" to the scroll handler and break auto-follow during streaming.
    box.scrollTop = box.scrollHeight;
    state.chat.pinned = true;
    updateJumpButton();
  }

  function isChatNearBottom() {
    const box = byId('messages');
    if (!box) return true;
    return box.scrollHeight - box.scrollTop - box.clientHeight < 90;
  }

  function updateJumpButton() {
    const button = byId('jumpLatest');
    if (!button) return;
    const show = state.tab === 'chat' && state.chat.messages.length > 0 && !state.chat.pinned;
    button.hidden = !show;
  }

  function scheduleChatScrollIfPinned() {
    if (!state.chat.pinned) { updateJumpButton(); return; }
    if (state.tab !== 'chat') return;
    const box = byId('messages');
    if (!box) return;
    box.scrollTop = box.scrollHeight;
    updateJumpButton();
  }

  function autoGrowChatInput() {
    const input = byId('chatInput');
    if (!input) return;
    input.style.height = 'auto';
    input.style.height = Math.min(input.scrollHeight, 180) + 'px';
  }

  function announceChat(message) {
    const live = byId('chatLive');
    if (!live) return;
    live.textContent = '';
    setTimeout(() => { if (live.isConnected) live.textContent = message; }, 20);
  }

  function clearChatError() {
    const box = byId('chatError');
    if (!box) return;
    box.hidden = true;
    box.replaceChildren();
  }

  function showChatError(message, { retry = true } = {}) {
    const box = byId('chatError');
    if (!box) return;
    box.replaceChildren();
    box.append(el('span', { text: message || 'The request failed.' }));
    const actions = el('span', { class: 'chat-error-actions' });
    if (retry) {
      const retryBtn = el('button', { type: 'button', class: 'btn btn-ghost btn-sm', text: 'Retry' });
      retryBtn.addEventListener('click', () => {
        clearChatError();
        submitChat({ retry: true });
      });
      actions.append(retryBtn);
    }
    const dismiss = el('button', { type: 'button', class: 'btn btn-ghost btn-sm', text: 'Dismiss' });
    dismiss.addEventListener('click', clearChatError);
    actions.append(dismiss);
    box.append(actions);
    box.hidden = false;
  }

  function setStreamingUI(streaming) {
    const form = byId('chatForm');
    const send = byId('chatSendBtn');
    const stop = byId('chatStopBtn');
    if (form) form.setAttribute('aria-busy', streaming ? 'true' : 'false');
    const list = byId('messageList');
    if (list) list.setAttribute('aria-busy', streaming ? 'true' : 'false');
    if (send) {
      send.hidden = streaming;
      send.disabled = streaming;
    }
    if (stop) stop.hidden = !streaming;
  }

  function processSseBlock(block, { onDelta, onMeta }) {
    let done = false;
    for (const rawLine of String(block).split('\n')) {
      const line = rawLine.trimEnd();
      if (!line.startsWith('data:')) continue;
      const payload = line.slice(5).trimStart();
      if (!payload) continue;
      if (payload === '[DONE]') { done = true; continue; }
      let json;
      try { json = JSON.parse(payload); } catch { continue; }
      if (json && json.jarvis && typeof json.jarvis === 'object') onMeta(json.jarvis);
      const choices = json && Array.isArray(json.choices) ? json.choices : [];
      const delta = choices[0] && choices[0].delta;
      if (delta) {
        let text = delta.content;
        if (Array.isArray(text)) {
          text = text.map((part) => (typeof part === 'string' ? part : (part && typeof part.text === 'string' ? part.text : ''))).join('');
        }
        if (typeof text === 'string' && text) onDelta(text);
      }
    }
    return done;
  }

  async function submitChat({ retry = false } = {}) {
    if (state.chat.streaming) return;
    clearChatError();
    const input = byId('chatInput');
    if (!retry) {
      const text = input ? input.value.trim() : '';
      if (!text) { focusSafe(input); return; }
      if (!state.chat.session) state.chat.session = newSessionId();
      state.chat.messages.push({ role: 'user', content: text, at: new Date().toISOString() });
      if (state.chat.messages.length > MAX_CHAT_MESSAGES) state.chat.messages = state.chat.messages.slice(-MAX_CHAT_MESSAGES);
      if (input) { input.value = ''; autoGrowChatInput(); }
      saveChat();
      renderChat();
      scrollChatToBottom();
      announceChat('Message sent.');
    } else {
      let lastUser = -1;
      for (let idx = state.chat.messages.length - 1; idx >= 0; idx -= 1) {
        if (state.chat.messages[idx].role === 'user') { lastUser = idx; break; }
      }
      if (lastUser < 0) return;
      if (lastUser < state.chat.messages.length - 1) {
        state.chat.messages = state.chat.messages.slice(0, lastUser + 1);
        saveChat();
        renderChat();
      }
      scrollChatToBottom();
    }

    const outgoing = currentChatMessages();
    if (!outgoing.length) return;
    const model = (state.settings && state.settings.provider && state.settings.provider.model) || '';
    const session = state.chat.session || newSessionId();
    const runId = state.chat.runId + 1;
    state.chat.runId = runId;
    state.chat.streaming = true;
    const controller = new AbortController();
    state.chat.controller = controller;

    const placeholder = { role: 'assistant', content: '', at: new Date().toISOString(), meta: null };
    const refs = createMessageElement(placeholder, {
      streaming: true,
      getContent: () => placeholder.content,
    });
    byId('messageList').append(refs.article);
    updateChatEmpty();
    setStreamingUI(true);
    scrollChatToBottom(false);

    const stream = { runId, placeholder, refs, renderQueued: false };
    state.chat.stream = stream;

    const scheduleRender = () => {
      if (stream.renderQueued) return;
      stream.renderQueued = true;
      requestAnimationFrame(() => {
        stream.renderQueued = false;
        if (state.chat.stream !== stream || stream.runId !== state.chat.runId) return;
        if (!placeholder.content) return;
        renderMarkdown(refs.content, placeholder.content, { streaming: true });
        scheduleChatScrollIfPinned();
      });
    };
    const onDelta = (text) => {
      if (stream.runId !== state.chat.runId || state.chat.stream !== stream) return;
      placeholder.content += text;
      scheduleRender();
    };
    const onMeta = (jarvis) => {
      if (stream.runId !== state.chat.runId) return;
      placeholder.meta = jarvis;
    };

    let streamError = null;
    let aborted = false;
    try {
      let res;
      try {
        res = await fetch('/v1/chat/completions', {
          method: 'POST',
          credentials: 'same-origin',
          cache: 'no-store',
          signal: controller.signal,
          headers: {
            'Content-Type': 'application/json',
            Accept: 'text/event-stream',
            'X-Jarvis-Client': 'jarvis-community-web',
          },
          body: JSON.stringify({ model, messages: outgoing, stream: true, session }),
        });
      } catch (error) {
        if (error && error.name === 'AbortError') throw error;
        setConnection('offline');
        throw new ApiError(0, 'Could not reach the hub. Check that it is running and try again.');
      }
      if (res.status === 401) {
        handleAuthLost();
        throw new ApiError(401, 'Your session has expired. Sign in again.');
      }
      if (!res.ok) {
        let data = null;
        try { data = await res.json(); } catch { data = null; }
        setConnection('online');
        throw new ApiError(res.status, (data && data.error) || `Chat failed (${res.status}).`, data);
      }
      setConnection('online');

      const contentType = (res.headers.get('content-type') || '').toLowerCase();
      let finished = false;
      if (contentType.includes('application/json')) {
        const data = await res.json();
        const content = data && data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content;
        if (typeof content === 'string' && content) onDelta(content);
        if (data && data.jarvis) onMeta(data.jarvis);
        finished = true;
      } else {
        const reader = res.body && typeof res.body.getReader === 'function' ? res.body.getReader() : null;
        if (reader) {
          const decoder = new TextDecoder();
          let buffer = '';
          while (!finished) {
            const chunk = await reader.read();
            if (chunk.done) break;
            buffer += decoder.decode(chunk.value, { stream: true });
            buffer = buffer.replace(/\r\n/g, '\n');
            let sep;
            while ((sep = buffer.indexOf('\n\n')) >= 0) {
              const block = buffer.slice(0, sep);
              buffer = buffer.slice(sep + 2);
              if (processSseBlock(block, { onDelta, onMeta })) { finished = true; break; }
            }
            if (stream.runId !== state.chat.runId || state.chat.stream !== stream) return;
          }
          buffer += decoder.decode();
          buffer = buffer.replace(/\r\n/g, '\n');
          if (!finished && buffer.trim()) processSseBlock(buffer, { onDelta, onMeta });
        } else {
          const text = await res.text();
          for (const block of text.replace(/\r\n/g, '\n').split('\n\n')) {
            if (processSseBlock(block, { onDelta, onMeta })) break;
          }
        }
      }

      if (stream.runId !== state.chat.runId || state.chat.stream !== stream) return;
      if (!placeholder.content.trim()) throw new Error('The provider returned an empty response.');
      if (placeholder.content) renderMarkdown(refs.content, placeholder.content, { streaming: false });
      renderMessageMeta(refs.meta, placeholder.meta || null);
      const finalMessage = {
        role: 'assistant',
        content: placeholder.content,
        at: placeholder.at,
        meta: placeholder.meta || null,
      };
      state.chat.messages.push(finalMessage);
      if (state.chat.messages.length > MAX_CHAT_MESSAGES) state.chat.messages = state.chat.messages.slice(-MAX_CHAT_MESSAGES);
      saveChat();
      endStreaming();
      updateChatEmpty();
      scheduleChatScrollIfPinned();
      announceChat('Response complete.');
      if (placeholder.meta && Array.isArray(placeholder.meta.tools) && placeholder.meta.tools.length) refreshApprovals({ silent: true });
    } catch (error) {
      if (stream.runId !== state.chat.runId || state.chat.stream !== stream) return;
      if (error && error.name === 'AbortError') aborted = true;
      else streamError = error;
      if (aborted) {
        if (placeholder.content.trim()) {
          renderMarkdown(refs.content, placeholder.content, { streaming: false });
          const partial = { role: 'assistant', content: placeholder.content, at: placeholder.at, meta: null };
          state.chat.messages.push(partial);
          saveChat();
          renderChat();
        } else {
          refs.article.remove();
        }
      } else {
        const message = (error && error.message) || 'The request failed.';
        refs.article.remove();
        if (placeholder.content.trim()) {
          const partial = {
            role: 'assistant',
            content: placeholder.content,
            at: placeholder.at,
            meta: { error: message, partial: true },
          };
          state.chat.messages.push(partial);
          saveChat();
          renderChat();
        }
      }
      endStreaming();
      updateChatEmpty();
      if (aborted) {
        announceChat('Response stopped.');
      } else {
        showChatError((streamError && streamError.message) || 'The request failed.', { retry: true });
        announceChat('Response failed.');
      }
    } finally {
      if (state.chat.stream === stream) {
        if (state.chat.streaming) endStreaming();
        if (state.chat.runId === runId) state.chat.stream = null;
      }
    }
  }

  function endStreaming() {
    state.chat.streaming = false;
    state.chat.controller = null;
    setStreamingUI(false);
    updateJumpButton();
  }

  function startNewChat() {
    state.chat.runId += 1;
    try { if (state.chat.controller) state.chat.controller.abort(); } catch { /* ignore */ }
    state.chat.stream = null;
    state.chat.streaming = false;
    state.chat.controller = null;
    state.chat.messages = [];
    state.chat.session = newSessionId();
    state.chat.pinned = true;
    clearChatError();
    setStreamingUI(false);
    saveChat();
    renderChat();
    scrollChatToBottom();
    updateChatEmpty();
    updateJumpButton();
    toast('New chat started.', 'info');
    focusSafe(byId('chatInput'));
  }

  async function onNewChat() {
    const hasWork = state.chat.messages.length > 0 || state.chat.streaming;
    if (hasWork) {
      const ok = await showConfirm({
        title: 'Start a new chat?',
        body: (state.chat.streaming ? 'The response in progress will stop. ' : '') +
          'This clears the transcript shown in this browser and starts a fresh hub session, so previous phone or web chats are not mixed in. The old session may remain stored on the hub.',
        confirmLabel: 'Start new chat',
        cancelLabel: 'Keep this chat',
        tone: 'danger',
      });
      if (!ok) return;
    }
    startNewChat();
  }

  async function copyCurrentChat() {
    const text = state.chat.messages.map((m) => (m.role === 'user' ? 'You: ' : assistantName() + ': ') + m.content).join('\n\n');
    const ok = await copyText(text);
    if (ok) toast('Transcript copied.', 'success');
    else toast('Nothing to copy yet.', 'info');
  }

  function refreshChatMetaChip() {
    const chip = byId('chatModelChip');
    if (!chip) return;
    const provider = (state.settings && state.settings.provider) || {};
    const preset = PRESETS.find((p) => p.id === provider.preset);
    const parts = [];
    if (provider.model) parts.push(provider.model);
    if (preset && preset.label) parts.push(preset.label);
    chip.hidden = parts.length === 0;
    chip.textContent = parts.join(' · ');
    chip.title = parts.length ? 'Current AI provider and model' : '';
  }

  /* ── Approvals ───────────────────────────────────────────────────────── */

  function approvalSourceLabel(source) {
    const value = String(source || '').toLowerCase();
    if (value === 'home' || value === 'chat' || value === 'hud') return 'Home Assistant';
    if (value === 'agent') return 'Agent runner';
    if (value === 'delegate') return 'Agent task';
    return value ? value.charAt(0).toUpperCase() + value.slice(1) : 'Assistant';
  }

  function approvalAge(item) {
    if (item.ageSec !== null && item.ageSec !== undefined && Number.isFinite(Number(item.ageSec))) {
      const sec = Math.max(0, Number(item.ageSec));
      if (sec < 10) return 'just now';
      if (sec < 60) return sec + 's ago';
      const min = Math.floor(sec / 60);
      if (min < 60) return min + 'm ago';
      return Math.floor(min / 60) + 'h ago';
    }
    return relativeTime(item.createdAt);
  }

  async function refreshApprovals({ silent = false } = {}) {
    if (state.approvals.inFlight || state.approvals.pending) return;
    state.approvals.inFlight = true;
    try {
      const data = await api('/api/approvals');
      const items = [];
      for (const proposal of Array.isArray(data && data.proposals) ? data.proposals : []) {
        if (!proposal || !proposal.id) continue;
        items.push({
          kind: 'proposal',
          id: String(proposal.id),
          question: String(proposal.question || 'May I do that?'),
          source: proposal.source || 'home',
          ageSec: proposal.ageSec === undefined ? null : Number(proposal.ageSec),
          createdAt: proposal.createdAt || '',
        });
      }
      for (const task of Array.isArray(data && data.tasks) ? data.tasks : []) {
        if (!task || !task.id) continue;
        items.push({
          kind: 'task',
          id: String(task.id),
          question: String(task.question || task.text || 'Approve this task?'),
          source: task.source || 'agent',
          ageSec: task.ageSec === undefined ? null : Number(task.ageSec),
          createdAt: task.createdAt || '',
        });
      }
      state.approvals.items = items;
      state.approvals.loaded = true;
      renderApprovals();
    } catch (error) {
      if (error && error.status !== 401 && !silent) toast(error.message || 'Could not load approvals.', 'error');
    } finally {
      state.approvals.inFlight = false;
    }
  }

  function updateApprovalBadge() {
    const count = state.approvals.items.length;
    const badge = byId('chatApprovalBadge');
    if (badge) {
      badge.hidden = count === 0;
      badge.textContent = count > 99 ? '99+' : String(count);
    }
    const tab = byId('tab-chat');
    if (tab) tab.title = count > 0 ? `${count} approval${count === 1 ? '' : 's'} waiting` : '';
    updateDocumentTitle();
  }

  function buildApprovalCard(item) {
    const card = el('article', { class: 'approval-card' });
    const top = el('div', { class: 'approval-top' });
    top.append(el('span', { class: 'badge badge--warn', text: 'Approval needed' }));
    const age = approvalAge(item);
    top.append(el('span', { class: 'approval-source', text: approvalSourceLabel(item.source) + (age ? ' · ' + age : '') }));
    card.append(top, el('p', { class: 'approval-question', text: item.question }));
    const actions = el('div', { class: 'approval-actions' });
    for (const [decision, label, cls] of [
      ['accept', 'Accept', 'btn btn-primary btn-sm'],
      ['decline', 'Decline', 'btn btn-ghost btn-sm'],
    ]) {
      actions.append(el('button', {
        type: 'button',
        class: cls,
        text: label,
        'data-approval-decision': decision,
        'data-approval-id': item.id,
        'data-approval-kind': item.kind,
      }));
    }
    card.append(actions, el('p', { class: 'approval-error', role: 'alert', hidden: true }));
    return card;
  }

  function renderApprovals() {
    const region = byId('approvalsRegion');
    const list = byId('approvalList');
    const count = state.approvals.items.length;
    if (region) region.hidden = count === 0;
    const countNode = byId('approvalsCount');
    if (countNode) {
      countNode.hidden = count === 0;
      countNode.textContent = String(count);
    }
    if (list) {
      list.replaceChildren();
      for (const item of state.approvals.items) list.append(buildApprovalCard(item));
    }
    updateApprovalBadge();
  }

  async function respondToApproval(button) {
    if (!button || state.approvals.pending) return;
    const id = button.dataset.approvalId;
    const kind = button.dataset.approvalKind;
    const decision = button.dataset.approvalDecision;
    if (!id || !decision || (decision !== 'accept' && decision !== 'decline')) return;
    const card = button.closest('.approval-card');
    const errorNode = card ? card.querySelector('.approval-error') : null;
    const buttons = card ? Array.from(card.querySelectorAll('button')) : [button];
    state.approvals.pending = kind + ':' + id;
    for (const node of buttons) node.disabled = true;
    setBusy(button, true);
    if (errorNode) { errorNode.hidden = true; errorNode.textContent = ''; }
    try {
      const path = (kind === 'task' ? '/api/task/' : '/api/proposal/') + encodeURIComponent(id) + '/' + decision;
      const result = await api(path, { method: 'POST', body: {} });
      toast((result && result.text) || (decision === 'accept' ? 'Approved.' : 'Declined.'), decision === 'accept' ? 'success' : 'info');
      state.approvals.items = state.approvals.items.filter((item) => !(item.kind === kind && item.id === id));
      state.approvals.pending = null;
      renderApprovals();
      if (kind === 'proposal') refreshHome({ silent: true });
      refreshApprovals({ silent: true });
    } catch (error) {
      state.approvals.pending = null;
      for (const node of buttons) node.disabled = false;
      if (error && error.status === 401) return;
      if (errorNode) {
        errorNode.hidden = false;
        errorNode.textContent = (error && error.message) || 'That action failed.';
      }
      toast((error && error.message) || 'That action failed.', 'error');
      if (error && (error.status === 404 || error.status === 409)) refreshApprovals({ silent: true });
    } finally {
      setBusy(button, false);
    }
  }

  /* ── Home Assistant ──────────────────────────────────────────────────── */

  function setHomeAlert(message) {
    const box = byId('homeAlert');
    if (!box) return;
    box.hidden = !message;
    box.textContent = message || '';
  }

  function homeControlFor(domain, stateValue) {
    const value = String(stateValue || '').toLowerCase();
    if (value === 'unavailable' || value === 'unknown') return null;
    switch (domain) {
      case 'scene': return { service: 'turn_on', label: 'Activate' };
      case 'cover':
        if (value === 'open' || value === 'opening') return { service: 'close_cover', label: 'Close' };
        if (value === 'closed' || value === 'closing') return { service: 'open_cover', label: 'Open' };
        return null;
      case 'vacuum':
        if (value === 'cleaning') return { service: 'pause', label: 'Pause' };
        if (value === 'docked' || value === 'idle' || value === 'returning') return { service: 'start', label: 'Start' };
        return null;
      case 'light':
      case 'switch':
      case 'fan':
      case 'input_boolean':
      case 'climate':
      case 'media_player':
      case 'humidifier': {
        const off = value === 'off' || value === 'standby';
        return { service: off ? 'turn_on' : 'turn_off', label: off ? 'Turn on' : 'Turn off' };
      }
      default:
        return null;
    }
  }

  function homeStateTone(value) {
    const s = String(value || '').toLowerCase();
    if (['unavailable', 'unknown', 'offline', 'error'].includes(s)) return 'warn';
    if (['on', 'open', 'opening', 'playing', 'cleaning', 'home', 'active', 'heat', 'cool', 'auto', 'dry', 'fan_only', 'heat_cool', 'unlocked'].includes(s)) return 'on';
    return 'off';
  }

  function normalizeEntities(data) {
    if (!data || !Array.isArray(data.entities)) return [];
    return data.entities.filter((entity) => entity && typeof entity.entity_id === 'string').map((entity) => ({
      entity_id: entity.entity_id,
      state: entity.state === undefined || entity.state === null ? 'unknown' : String(entity.state),
      friendly_name: (entity.attributes && (entity.attributes.friendly_name || entity.attributes.name)) || entity.entity_id,
      last_changed: entity.last_changed || '',
    }));
  }

  // The hub caches /api/home for a few seconds. After this UI saves Home Assistant
  // settings, use the values we just saved for a short window so control buttons
  // and the enabled state update immediately, then refresh from the hub.
  function homeFlags(data) {
    const override = state.home.override && state.home.override.until > Date.now() ? state.home.override : null;
    const baseEnabled = Boolean(data && data.enabled);
    const baseAllowControl = Boolean(data && data.allowControl);
    if (override) {
      return {
        enabled: override.enabled,
        allowControl: override.allowControl,
        refreshing: Boolean(data) && baseEnabled !== override.enabled,
      };
    }
    return { enabled: baseEnabled, allowControl: baseAllowControl, refreshing: false };
  }

  function renderHomeEntities() {
    if (!state.home.data) return;
    const data = state.home.data;
    const flags = homeFlags(data);
    const enabled = flags.enabled;
    const connected = Boolean(data.connected) && enabled && !flags.refreshing;
    const allowControl = flags.allowControl;
    const all = normalizeEntities(data).sort((a, b) => String(a.friendly_name).localeCompare(String(b.friendly_name)));
    const query = state.home.filter.trim().toLowerCase();
    const visible = query
      ? all.filter((entity) => String(entity.friendly_name).toLowerCase().includes(query) || entity.entity_id.toLowerCase().includes(query))
      : all;
    const grid = byId('homeEntities');
    const empty = byId('homeEmpty');
    const noMatch = byId('homeNoMatch');
    const count = byId('homeFilterCount');
    if (!grid) return;
    grid.replaceChildren();
    if (count) count.textContent = !connected ? '' : query ? `${visible.length} of ${all.length} entities` : `${all.length} entit${all.length === 1 ? 'y' : 'ies'}`;
    if (empty) empty.hidden = !(connected && enabled && all.length === 0);
    if (noMatch) noMatch.hidden = !(connected && enabled && all.length > 0 && visible.length === 0);
    if (!connected || !enabled) return;

    for (const entity of visible) {
      const domain = entity.entity_id.split('.')[0] || 'entity';
      const control = allowControl ? homeControlFor(domain, entity.state) : null;
      const card = el('article', {
        class: 'entity-card',
        dataset: { tone: homeStateTone(entity.state), domain, entityId: entity.entity_id },
      });
      const top = el('div', { class: 'entity-top' });
      top.append(el('span', { class: 'entity-domain', text: DOMAIN_LABELS[domain] || domain.replace(/_/g, ' ') }));
      if (allowControl) {
        if (control) {
          top.append(el('button', {
            type: 'button',
            class: 'btn btn-secondary entity-action',
            text: control.label,
            'aria-label': `${control.label} ${entity.friendly_name}`,
            dataset: { domain, service: control.service, entityId: entity.entity_id },
          }));
        } else {
          top.append(el('span', { class: 'chip', text: 'View only', title: 'This entity type is read-only in the HUD' }));
        }
      }
      const stateLine = el('div', { class: 'entity-state-line' },
        el('span', { class: 'entity-state-dot', 'aria-hidden': 'true' }),
        el('strong', { class: 'entity-state', text: entity.state }),
      );
      card.append(
        top,
        el('h3', { class: 'entity-name', text: entity.friendly_name }),
        stateLine,
        el('code', { class: 'entity-id', text: entity.entity_id }),
      );
      const changed = relativeTime(entity.last_changed);
      if (changed) card.append(el('span', { class: 'entity-changed', text: 'Changed ' + changed }));
      grid.append(card);
    }
  }

  function renderHome() {
    const data = state.home.data;
    const flags = homeFlags(data);
    const enabled = flags.enabled;
    const connected = Boolean(data && data.connected) && enabled && !flags.refreshing;
    const allowControl = flags.allowControl;
    const entities = data && !flags.refreshing ? normalizeEntities(data) : [];
    const connState = byId('homeConnState');
    const connDetail = byId('homeConnDetail');
    const entityCount = byId('homeEntityCount');
    const entityDetail = byId('homeEntityDetail');
    const controlState = byId('homeControlState');
    const controlDetail = byId('homeControlDetail');
    if (connState) connState.textContent = !data ? 'Checking…' : flags.refreshing ? 'Refreshing…' : !enabled ? 'Not enabled' : connected ? 'Connected' : 'Unreachable';
    if (connDetail) connDetail.textContent = !data ? 'Asking Home Assistant' : flags.refreshing ? 'Applying the saved settings' : !enabled ? 'Off in Settings → Home Assistant' : connected ? 'Home Assistant is responding' : (state.home.error || 'Check the URL and token');
    if (entityCount) entityCount.textContent = connected ? String(entities.length) : '—';
    if (entityDetail) entityDetail.textContent = connected ? 'Visible to this hub' : !enabled ? 'Enable Home Assistant first' : flags.refreshing ? 'Refreshing entities' : 'No entities available';
    if (controlState) controlState.textContent = !enabled ? 'Off' : allowControl ? 'Allowed' : 'Read-only';
    if (controlDetail) controlDetail.textContent = !enabled ? 'Enable Home Assistant first' : allowControl ? 'Direct HUD controls are on' : 'Enable control in Settings';

    const unavailable = byId('homeUnavailable');
    const unavailableTitle = byId('homeUnavailableTitle');
    const unavailableText = byId('homeUnavailableText');
    const content = byId('homeContent');
    const readOnly = byId('homeReadOnlyNotice');
    if (unavailable) unavailable.hidden = connected;
    if (content) content.hidden = !connected;
    if (readOnly) readOnly.hidden = !connected || allowControl;
    if (!connected) {
      if (unavailableTitle) {
        unavailableTitle.textContent = flags.refreshing
          ? 'Refreshing Home Assistant…'
          : !enabled ? "Home Assistant isn't connected" : "Couldn't reach Home Assistant";
      }
      if (unavailableText) {
        unavailableText.textContent = flags.refreshing
          ? 'The hub is applying your Home Assistant settings. This panel will update in a few seconds.'
          : !enabled
            ? 'Enable Home Assistant in Settings to see your entities and, if you allow it, control devices from here.'
            : (data && data.error) || 'Check the Home Assistant URL and access token in Settings, then refresh.';
      }
      if (byId('homeEntities')) byId('homeEntities').replaceChildren();
      if (byId('homeFilterCount')) byId('homeFilterCount').textContent = '';
      const empty = byId('homeEmpty');
      const noMatch = byId('homeNoMatch');
      if (empty) empty.hidden = true;
      if (noMatch) noMatch.hidden = true;
      return;
    }
    renderHomeEntities();
  }

  async function refreshHome({ silent = false, manual = false } = {}) {
    if (state.home.inFlight) return;
    state.home.inFlight = true;
    const button = byId('refreshHomeBtn');
    if (manual) {
      setHomeAlert('');
      setBusy(button, true);
    }
    try {
      const data = await api('/api/home');
      state.home.data = data || { enabled: false, connected: false, error: 'The hub returned an empty response.', entities: [] };
      state.home.error = null;
      state.home.loaded = true;
      renderHome();
    } catch (error) {
      if (error && error.status !== 401) {
        state.home.error = (error && error.message) || 'Could not reach Home Assistant.';
        state.home.loaded = true;
        if (!state.home.data) {
          state.home.data = { enabled: Boolean(state.settings && state.settings.homeAssistant && state.settings.homeAssistant.enabled), connected: false, allowControl: false, error: state.home.error, entities: [] };
        } else {
          state.home.data = { ...state.home.data, connected: false, error: state.home.error };
        }
        renderHome();
        if (manual) toast(state.home.error, 'error');
        else if (!silent) toast(state.home.error, 'error');
      }
    } finally {
      state.home.inFlight = false;
      if (manual) setBusy(button, false);
    }
  }

  async function runHomeAction(button) {
    if (!button || state.home.actionInFlight) return;
    const domain = button.dataset.domain;
    const service = button.dataset.service;
    const entityId = button.dataset.entityId;
    if (!domain || !service || !entityId) return;
    state.home.actionInFlight = true;
    setHomeAlert('');
    setBusy(button, true);
    try {
      const result = await api('/api/home/service', { method: 'POST', body: { domain, service, entity_id: entityId } });
      toast((result && result.text) || 'Action sent to Home Assistant.', 'success');
      await refreshHome({ silent: true });
    } catch (error) {
      if (error && error.status !== 401) {
        const message = (error && error.message) || 'Home Assistant rejected that action.';
        setHomeAlert(message);
        toast(message, 'error');
      }
    } finally {
      state.home.actionInFlight = false;
      setBusy(button, false);
    }
  }

  /* ── Agents / runner ─────────────────────────────────────────────────── */

  function agentEnabled() {
    if (state.agents.status && typeof state.agents.status.enabled === 'boolean') return state.agents.status.enabled;
    return Boolean(state.settings && state.settings.agent && state.settings.agent.enabled);
  }

  function updateAgentEnabledUI() {
    const enabled = agentEnabled();
    const notice = byId('agentDisabledNotice');
    if (notice) notice.hidden = enabled;
    const button = byId('taskSubmitBtn');
    if (button) button.disabled = !enabled || state.agents.creating;
  }

  function updateRunnerStatusUI() {
    const status = state.agents.status;
    const enabled = status ? Boolean(status.enabled) : Boolean(state.settings && state.settings.agent && state.settings.agent.enabled);
    const seen = status && status.runnerSeenAt;
    const seenLabel = status ? relativeTime(seen) : '';
    setBadge(byId('agentsRunnerBadge'), !status ? 'Not checked' : !enabled ? 'Disabled' : seen ? 'Runner seen' : 'Waiting', !status ? '' : !enabled ? 'badge--muted' : seen ? 'badge--ok' : 'badge--warn');
    setBadge(byId('settingsRunnerBadge'), !status ? 'Not checked' : !enabled ? 'Disabled' : seen ? 'Runner seen' : 'Waiting', !status ? '' : !enabled ? 'badge--muted' : seen ? 'badge--ok' : 'badge--warn');
    const agentsSeen = byId('agentsRunnerSeen');
    if (agentsSeen) agentsSeen.textContent = !status ? 'Last runner poll: not checked' : !enabled ? 'Agent runners are disabled in Settings.' : seen ? 'Last runner poll: ' + (seenLabel || 'just now') : 'Last runner poll: not yet';
    const settingsSeen = byId('settingsRunnerSeen');
    if (settingsSeen) settingsSeen.textContent = !status ? 'Last runner poll: not checked' : !enabled ? 'Agent runners are disabled.' : seen ? 'Last runner poll: ' + (seenLabel || 'just now') : 'Last runner poll: not yet';
    updateAgentEnabledUI();
  }

  function buildTaskItem(task) {
    const status = String(task.status || 'unknown');
    const info = TASK_STATUS[status] || { label: status.replace(/_/g, ' '), cls: 'badge--muted' };
    const item = el('article', { class: 'task-item', dataset: { taskId: String(task.id || '') } });
    const head = el('div', { class: 'task-head' });
    head.append(el('span', { class: 'badge ' + info.cls, text: info.label }), el('span', { class: 'task-id', text: String(task.id || '') }));
    if (status === 'queued' || status === 'running') {
      head.append(el('button', {
        type: 'button',
        class: 'btn btn-ghost btn-sm task-actions',
        text: 'Cancel',
        'aria-label': 'Cancel task ' + String(task.id || ''),
        'data-cancel-task': String(task.id || ''),
      }));
    }
    item.append(head, el('p', { class: 'task-text', text: String(task.text || '') }));

    const metaBits = [];
    if (task.source) metaBits.push('From ' + task.source);
    if (task.runnerHost) metaBits.push('Runner ' + task.runnerHost);
    const created = relativeTime(task.createdAt);
    if (created) metaBits.push('Queued ' + created);
    if (task.startedAt) metaBits.push('Started ' + relativeTime(task.startedAt));
    if (task.completedAt) metaBits.push('Finished ' + relativeTime(task.completedAt));
    if (metaBits.length) item.append(el('div', { class: 'task-meta' }, metaBits.map((bit) => el('span', { text: bit }))));

    if (task.activity && (task.activity.title || task.activity.detail)) {
      const activity = el('div', { class: 'task-activity' });
      if (task.activity.title) activity.append(el('strong', { text: String(task.activity.title) }));
      if (task.activity.title && task.activity.detail) activity.append(document.createTextNode(' — '));
      if (task.activity.detail) activity.append(document.createTextNode(String(task.activity.detail)));
      item.append(activity);
    }
    if (task.result || task.error) {
      const details = el('details', { class: 'task-details' });
      details.append(el('summary', { text: task.error && !task.result ? 'Error' : 'Result' }));
      if (task.result) details.append(el('pre', { class: 'task-output', text: String(task.result) }));
      if (task.error) details.append(el('pre', { class: 'task-output task-output--error', text: String(task.error) }));
      item.append(details);
    }
    return item;
  }

  function renderAgents() {
    const list = byId('taskList');
    const tasks = state.agents.tasks;
    const errorBox = byId('taskErrorBox');
    if (errorBox) {
      errorBox.hidden = !state.agents.error;
      errorBox.textContent = state.agents.error || '';
    }
    if (list) {
      list.replaceChildren();
      for (const task of tasks) list.append(buildTaskItem(task));
    }
    const loaded = state.agents.loaded;
    const empty = byId('taskEmpty');
    if (empty) empty.hidden = !(loaded && tasks.length === 0 && !state.agents.error);
    const count = byId('taskCount');
    if (count) {
      if (!loaded) count.textContent = 'Loading…';
      else {
        const queued = tasks.filter((task) => task.status === 'queued').length;
        const running = tasks.filter((task) => task.status === 'running').length;
        const bits = [];
        if (running) bits.push(running + ' running');
        if (queued) bits.push(queued + ' queued');
        count.textContent = tasks.length + ' task' + (tasks.length === 1 ? '' : 's') + (bits.length ? ' · ' + bits.join(', ') : '');
      }
    }
    updateRunnerStatusUI();
  }

  async function refreshAgents({ silent = false, manual = false } = {}) {
    if (state.agents.inFlight) return;
    state.agents.inFlight = true;
    const button = byId('refreshAgentsBtn');
    if (manual) setBusy(button, true);
    try {
      const [tasksResult, statusResult] = await Promise.all([
        api('/api/tasks?limit=50'),
        api('/api/agent/status'),
      ]);
      state.agents.tasks = tasksResult && Array.isArray(tasksResult.tasks) ? tasksResult.tasks : [];
      state.agents.status = statusResult || {};
      state.agents.error = null;
      state.agents.loaded = true;
      renderAgents();
    } catch (error) {
      if (error && error.status !== 401) {
        state.agents.error = (error && error.message) || 'Could not load agent tasks.';
        state.agents.loaded = true;
        renderAgents();
        if (manual || !silent) toast(state.agents.error, 'error');
      }
    } finally {
      state.agents.inFlight = false;
      if (manual) setBusy(button, false);
    }
  }

  async function onTaskSubmit(event) {
    event.preventDefault();
    if (state.agents.creating) return;
    const input = byId('taskText');
    const errorNode = byId('taskError');
    if (errorNode) { errorNode.hidden = true; errorNode.textContent = ''; }
    if (!agentEnabled()) {
      if (errorNode) { errorNode.hidden = false; errorNode.textContent = 'Agent runners are disabled. Enable them in Settings → Agents first.'; }
      return;
    }
    const text = input ? input.value.trim() : '';
    if (!text) {
      if (errorNode) { errorNode.hidden = false; errorNode.textContent = 'Describe the task before queueing it.'; }
      focusSafe(input);
      return;
    }
    state.agents.creating = true;
    const button = byId('taskSubmitBtn');
    setBusy(button, true);
    try {
      await api('/api/tasks', { method: 'POST', body: { text } });
      if (input) input.value = '';
      toast('Task queued. A runner will pick it up when it polls the hub.', 'success');
      await refreshAgents({ silent: true });
    } catch (error) {
      if (error && error.status !== 401 && errorNode) {
        errorNode.hidden = false;
        errorNode.textContent = (error && error.message) || 'Could not queue the task.';
      }
    } finally {
      state.agents.creating = false;
      setBusy(button, false);
      updateAgentEnabledUI();
    }
  }

  async function cancelTask(button) {
    if (!button) return;
    const id = button.dataset.cancelTask;
    if (!id) return;
    setBusy(button, true);
    try {
      const result = await api('/api/task/' + encodeURIComponent(id) + '/cancel', { method: 'POST', body: {} });
      toast((result && result.message) || 'Task cancelled.', 'info');
    } catch (error) {
      if (error && error.status !== 401) {
        toast((error && error.message) || 'Could not cancel that task.', error.status === 409 ? 'info' : 'error');
      }
    } finally {
      await refreshAgents({ silent: true });
    }
  }

  /* ── Add-ons + pairing ───────────────────────────────────────────────── */

  function hubBase() {
    const base = state.settings && state.settings.pairing && state.settings.pairing.hubUrl;
    if (typeof base === 'string' && isHttpUrl(base)) return base.replace(/\/+$/, '');
    return location.origin.replace(/\/+$/, '');
  }

  function runnerUrl() {
    return hubBase() + '/api/agent/tasks';
  }

  function setInputValue(id, value) {
    const node = byId(id);
    if (node) node.value = value === null || value === undefined ? '' : String(value);
  }

  function updateDerivedIdentity() {
    const settings = state.settings || {};
    const name = assistantName();
    const input = byId('chatInput');
    if (input) input.placeholder = `Message ${name}…`;
    const emptyTitle = byId('chatEmptyTitle');
    if (emptyTitle) emptyTitle.textContent = `Hi, I'm ${name}.`;
    setInputValue('agentsRunnerUrl', runnerUrl());
    setInputValue('settingsRunnerUrl', runnerUrl());
    const runnerToken = (settings.agent && settings.agent.runnerToken) || '';
    setInputValue('agentsRunnerToken', runnerToken);
    setInputValue('settingsRunnerToken', runnerToken);
    setInputValue('settingsHubToken', settings.hubToken || '');
    refreshChatMetaChip();
  }

  function renderSystemInfo() {
    const system = (state.settings && state.settings.system) || {};
    const platform = system.platform === 'win32' ? 'Windows' : system.platform === 'darwin' ? 'macOS' : system.platform === 'linux' ? 'Linux' : (system.platform || 'Unknown');
    const mode = system.mode === 'server' ? 'Server install' : system.mode === 'pc' ? 'PC install' : (system.mode || 'Unknown');
    const hasAndroid = Boolean(system.hasAndroid ?? (system.addons && system.addons.android));
    const hasWatch = Boolean(system.hasWatch ?? (system.addons && system.addons.watch));
    const addons = [hasAndroid ? 'Android' : '', hasWatch ? 'Wear OS' : ''].filter(Boolean);
    setText('settingsSystemVersion', system.version ? 'v' + system.version : 'Unknown');
    setText('settingsSystemPlatform', platform);
    setText('settingsSystemMode', mode);
    setText('settingsSystemAddons', addons.length ? addons.join(', ') + ' packages present' : 'No companion packages present');
  }

  function setText(id, value) {
    const node = byId(id);
    if (node) node.textContent = value;
  }

  function addonPresence() {
    const system = (state.settings && state.settings.system) || {};
    return {
      android: Boolean(system.hasAndroid ?? (system.addons && system.addons.android)),
      watch: Boolean(system.hasWatch ?? (system.addons && system.addons.watch)),
    };
  }

  function updateAddonsSettingsAvailability() {
    const presence = addonPresence();
    setBadge(byId('settingsAddonsMobileState'), presence.android ? 'APK included' : 'APK not included', presence.android ? 'badge--ok' : 'badge--warn');
    setBadge(byId('settingsAddonsWatchState'), presence.watch ? 'APK included' : 'APK not included', presence.watch ? 'badge--ok' : 'badge--warn');
  }

  function renderDownloads() {
    const host = byId('downloadList');
    if (!host) return;
    const presence = addonPresence();
    host.replaceChildren();
    const entries = [
      {
        key: 'android', name: 'JARVIS for Android', description: 'Chat, notifications, approvals and voice on your phone.',
        href: '/addons/download/Jarvis-Android.apk', present: presence.android, icon: 'android',
      },
      {
        key: 'watch', name: 'JARVIS for Wear OS', description: 'Works together with the paired Android phone. The watch app is installed separately.',
        href: '/addons/download/Jarvis-Wear.apk', present: presence.watch, icon: 'watch',
      },
    ];
    for (const entry of entries) {
      const item = el('div', { class: 'download-item' + (entry.present ? '' : ' download-item--missing') });
      const icon = el('span', { class: 'download-icon', 'aria-hidden': 'true' });
      icon.innerHTML = DOWNLOAD_ICONS[entry.icon] || '';
      const info = el('div', { class: 'download-info' });
      const title = el('h3', {}, entry.name);
      title.append(el('span', { class: 'badge ' + (entry.present ? 'badge--ok' : 'badge--warn'), text: entry.present ? 'APK included' : 'Not included' }));
      info.append(title, el('p', { text: entry.description }));
      const actions = el('div', { class: 'download-actions' });
      if (entry.present) {
        actions.append(el('a', { class: 'btn btn-primary btn-sm', href: entry.href, download: '', text: 'Download APK' }));
      } else {
        actions.append(el('span', { class: 'hint', text: 'Package not present in this install' }));
      }
      item.append(icon, info, actions);
      host.append(item);
    }
    const badge = byId('addonsAvailabilityBadge');
    if (badge) {
      if (presence.android && presence.watch) setBadge(badge, 'Android + Wear OS', 'badge--ok');
      else if (presence.android) setBadge(badge, 'Android available', 'badge--ok');
      else if (presence.watch) setBadge(badge, 'Wear OS available', 'badge--ok');
      else setBadge(badge, 'No packages', 'badge--warn');
    }
    const note = byId('addonsLoopbackNote');
    if (note) {
      const loop = isLoopbackUrl(hubBase());
      note.hidden = !loop;
      note.textContent = loop ? 'This hub address only works on this computer. Enable network access in Settings → Network so phones can open it.' : '';
    }
  }

  function renderAddonsQr() {
    const frame = byId('addonsQrFrame');
    const host = byId('addonsQr');
    const hint = byId('addonsQrHint');
    const url = hubBase() + '/addons';
    setInputValue('addonsPageUrl', url);
    const ok = renderQr(host, url, 'QR code for the add-ons page');
    if (frame) frame.hidden = !ok;
    const loop = isLoopbackUrl(url);
    if (hint) {
      hint.textContent = !ok
        ? 'The QR code could not be generated. Copy the add-ons page address instead.'
        : loop
          ? 'This address only works on this computer. Enable network access in Settings → Network so phones can open it.'
          : "Scan to open this hub's add-ons page on a phone on the same network.";
    }
  }

  function renderPairing() {
    const available = !(state.settings && state.settings.pairing && state.settings.pairing.available === false);
    const result = byId('pairingResult');
    const pairBtn = byId('pairBtn');
    const hasCode = Boolean(state.pairing.code && state.pairing.pairUrl);
    if (pairBtn) {
      pairBtn.hidden = hasCode;
      pairBtn.disabled = !available || state.pairing.loading;
    }
    if (result) result.hidden = !hasCode;
    if (!hasCode) {
      setBadge(byId('pairingStatusBadge'), available ? 'Ready' : 'Unavailable', available ? '' : 'badge--warn');
      return;
    }
    setText('pairCode', state.pairing.code);
    setInputValue('pairUrl', state.pairing.pairUrl);
    const qrOk = renderQr(byId('pairQr'), state.pairing.pairUrl, 'QR code to pair a JARVIS device');
    const qrFrame = byId('pairQrFrame');
    if (qrFrame) qrFrame.hidden = !qrOk;
    const hub = state.pairing.hubUrl || hubBase();
    const loop = isLoopbackUrl(hub);
    const loopNote = byId('pairLoopbackNote');
    if (loopNote) {
      loopNote.hidden = !loop;
      loopNote.textContent = loop ? 'This hub address only works on this computer. Turn on network access in Settings → Network so your phone can reach the hub.' : '';
    }
    updatePairingCountdown();
  }

  function updatePairingCountdown() {
    if (!state.pairing.code) return;
    const remaining = state.pairing.expiresAt - Date.now();
    const badge = byId('pairExpiryBadge');
    const note = byId('pairingExpiryNote');
    const result = byId('pairingResult');
    const status = byId('pairingStatusBadge');
    if (remaining > 0) {
      const total = Math.ceil(remaining / 1000);
      const min = Math.floor(total / 60);
      const sec = String(total % 60).padStart(2, '0');
      if (badge) { badge.textContent = `Expires in ${min}:${sec}`; badge.className = 'badge badge--info'; }
      if (note) { note.hidden = true; note.textContent = ''; }
      if (result) result.classList.remove('is-expired');
      setBadge(status, 'Code active', 'badge--info');
    } else {
      if (badge) { badge.textContent = 'Code expired'; badge.className = 'badge badge--danger'; }
      if (note) { note.hidden = false; note.textContent = 'This code has expired. Generate a new code to pair another device.'; }
      if (result) result.classList.add('is-expired');
      setBadge(status, 'Expired', 'badge--warn');
    }
  }

  async function generatePairing() {
    if (state.pairing.loading) return;
    if (state.settings && state.settings.pairing && state.settings.pairing.available === false) return;
    state.pairing.loading = true;
    const alertNode = byId('pairingAlert');
    if (alertNode) { alertNode.hidden = true; alertNode.textContent = ''; }
    const button = byId('pairBtn');
    setBusy(button, true);
    try {
      const result = await api('/api/pairing/new', { method: 'POST', body: {} });
      const code = String((result && result.code) || '');
      const pairUrl = String((result && (result.pairUrl || result.qrPayload)) || '');
      if (!code || !pairUrl) throw new Error('The hub did not return a usable pairing code.');
      const expires = Date.parse((result && result.expiresAt) || '');
      state.pairing.code = code;
      state.pairing.pairUrl = pairUrl;
      state.pairing.hubUrl = String((result && result.hubUrl) || hubBase());
      state.pairing.expiresAt = Number.isFinite(expires) ? expires : Date.now() + 5 * 60 * 1000;
      renderPairing();
    } catch (error) {
      if (error && error.status !== 401 && alertNode) {
        alertNode.hidden = false;
        alertNode.textContent = (error && error.message) || 'Could not create a pairing code.';
      }
    } finally {
      state.pairing.loading = false;
      setBusy(button, false);
      renderPairing();
      if (alertNode && !alertNode.hidden) {
        // renderPairing would otherwise re-enable the button; availability is re-applied above.
      }
    }
  }

  function refreshAddonsUI() {
    if (!state.settings) return;
    renderDownloads();
    renderAddonsQr();
    setInputValue('pairingHubUrl', hubBase());
    const hint = byId('pairingHubHint');
    if (hint) hint.textContent = isLoopbackUrl(hubBase())
      ? 'This hub address only works on this computer. Enable network access in Settings → Network before pairing a phone.'
      : 'Phones must be able to reach this address on your network.';
    const available = !(state.settings.pairing && state.settings.pairing.available === false);
    const unavailable = byId('pairingUnavailable');
    if (unavailable) unavailable.hidden = available;
    renderPairing();
  }

  /* ── Update check / install banner ───────────────────────────────────── */

  function syncUpdateButton() {
    const button = byId('updateCheckBtn');
    if (!button) return;
    const busy = state.update.phase === 'checking' || state.update.phase === 'installing';
    button.classList.toggle('is-busy', busy);
    button.disabled = busy || state.update.phase === 'installed';
    button.setAttribute('aria-busy', busy ? 'true' : 'false');
  }

  function hideUpdateBanner() {
    const banner = byId('updateBanner');
    if (banner) banner.hidden = true;
  }

  function handleUpdateAction(action) {
    if (action === 'install') { confirmInstallUpdate(); return; }
    if (action === 'retry') { checkForUpdates({ manual: true }); return; }
    if (action === 'reload') { location.reload(); return; }
    if (action === 'settings') { openSettings('updates'); }
  }

  function renderUpdateBanner() {
    const banner = byId('updateBanner');
    if (!banner) return;
    const update = state.update;
    const data = update.data || {};
    let show = false;
    let kind = 'info';
    let title = '';
    let badge = '';
    let badgeClass = '';
    let text = '';
    let notes = '';
    let actions = [];
    let allowDismiss = true;

    if (update.phase === 'available' && data.latest) {
      if (update.dismissed && update.dismissed === String(data.latest)) {
        show = false;
      } else {
        show = true;
        kind = 'available';
        title = `Update available: v${data.latest}`;
        badge = `v${data.current || '?'} → v${data.latest}`;
        badgeClass = 'badge--info';
        text = `A newer JARVIS release is available${data.repo ? ' from ' + data.repo : ''}.`;
        const published = formatDate(data.publishedAt);
        if (published) text += ` Published ${published}.`;
        if (!data.installable) text += ' Automatic installation is not available for this install. Download the release and install it manually.';
        const release = safeExternalUrl(data.releaseUrl, { httpsOnly: true });
        if (data.installable) actions.push({ label: 'Install update', action: 'install', primary: true });
        if (release) actions.push({ label: 'View release on GitHub', href: release });
        notes = typeof data.notes === 'string' ? data.notes : '';
      }
    } else if (update.phase === 'installing') {
      show = true;
      kind = 'info';
      title = `Installing v${data.latest || 'update'}…`;
      text = 'The hub is downloading and verifying the installer. It may disconnect briefly when the installer starts.';
      allowDismiss = false;
    } else if (update.phase === 'installed') {
      show = true;
      kind = 'installed';
      title = 'Installer started';
      badge = update.installedVersion ? `v${update.installedVersion}` : '';
      badgeClass = 'badge--ok';
      text = 'The hub is launching the installer and may exit. Reload this page after installation finishes. Your browser session will come back when the hub returns.';
      actions.push({ label: 'Reload page', action: 'reload' });
      const release = safeExternalUrl(data.releaseUrl, { httpsOnly: true });
      if (release) actions.push({ label: 'Open release page', href: release });
      allowDismiss = false;
    } else if (update.phase === 'error' && update.manual) {
      show = true;
      kind = 'error';
      title = "Couldn't check for updates";
      text = update.error || 'The update check failed.';
      actions.push({ label: 'Try again', action: 'retry' });
    } else if ((update.phase === 'not-configured' || update.phase === 'disabled') && update.manual) {
      show = true;
      kind = 'info';
      title = update.phase === 'disabled' ? 'Update checks are off' : 'Updates are not configured';
      text = update.reason || (update.phase === 'disabled'
        ? 'Turn update checks on in Settings → Updates.'
        : 'Add a GitHub owner/repo in Settings → Updates to enable update checks.');
      actions.push({ label: 'Open update settings', action: 'settings' });
    }

    banner.hidden = !show;
    if (!show) return;
    banner.dataset.kind = kind;
    setText('updateTitle', title);
    const badgeNode = byId('updateBadge');
    if (badgeNode) {
      badgeNode.hidden = !badge;
      badgeNode.textContent = badge;
      badgeNode.className = 'badge' + (badgeClass ? ' ' + badgeClass : '');
    }
    setText('updateText', text);
    const notesWrap = byId('updateNotesWrap');
    if (notesWrap) {
      if (notes && notes.trim()) {
        notesWrap.hidden = false;
        renderMarkdown(byId('updateNotes'), notes, { streaming: false });
      } else {
        notesWrap.hidden = true;
        const notesNode = byId('updateNotes');
        if (notesNode) notesNode.replaceChildren();
      }
    }
    const actionsNode = byId('updateActions');
    if (actionsNode) {
      actionsNode.replaceChildren();
      for (const action of actions) {
        if (action.href) {
          actionsNode.append(el('a', { class: 'btn btn-ghost btn-sm', href: action.href, target: '_blank', rel: 'noopener noreferrer', text: action.label }));
        } else {
          const button = el('button', { type: 'button', class: 'btn ' + (action.primary ? 'btn-primary' : 'btn-ghost') + ' btn-sm', text: action.label });
          button.addEventListener('click', () => handleUpdateAction(action.action));
          actionsNode.append(button);
        }
      }
    }
    const dismiss = byId('updateDismiss');
    if (dismiss) dismiss.hidden = !allowDismiss;
  }

  async function checkForUpdates({ manual = false } = {}) {
    if (state.update.phase === 'checking' || state.update.phase === 'installing' || state.update.checking) return;
    if (manual) {
      state.update.dismissed = '';
      saveSession(DISMISS_KEY, '');
      hideUpdateBanner();
    }
    state.update.phase = 'checking';
    state.update.checking = true;
    state.update.manual = Boolean(manual);
    syncUpdateButton();
    try {
      const data = await api('/api/update/check' + (manual ? '?refresh=1' : ''));
      if (!data || data.ok !== true) {
        const enabled = !(data && data.enabled === false);
        state.update.phase = enabled ? 'not-configured' : 'disabled';
        state.update.reason = (data && data.reason) || (enabled ? 'The update channel is not configured.' : 'Update checks are disabled.');
        state.update.data = null;
        state.update.error = '';
        state.update.manual = Boolean(manual);
        renderUpdateBanner();
        if (manual) toast(state.update.reason, 'info');
      } else if (data.updateAvailable) {
        state.update.phase = 'available';
        state.update.data = data;
        state.update.reason = '';
        state.update.error = '';
        state.update.manual = Boolean(manual);
        renderUpdateBanner();
        if (manual) toast(`Update v${data.latest} is available.`, 'info');
      } else {
        state.update.phase = 'uptodate';
        state.update.data = data;
        state.update.reason = '';
        state.update.error = '';
        state.update.manual = Boolean(manual);
        hideUpdateBanner();
        if (manual) toast(`You're running the latest version${data.current ? ' (v' + data.current + ')' : ''}.`, 'success');
      }
    } catch (error) {
      if (error && error.status !== 401) {
        state.update.phase = 'error';
        state.update.error = (error && error.message) || 'Could not check for updates.';
        state.update.manual = Boolean(manual);
        renderUpdateBanner();
        if (manual) toast(state.update.error, 'error');
        else hideUpdateBanner();
      }
    } finally {
      state.update.checking = false;
      if (state.update.phase === 'checking') state.update.phase = 'idle';
      syncUpdateButton();
    }
  }

  async function confirmInstallUpdate() {
    const data = state.update.data || {};
    if (!data.installable) return;
    const latest = data.latest || 'the new version';
    const ok = await showConfirm({
      title: `Install JARVIS ${latest}?`,
      body: 'The hub will download the Windows installer from the GitHub release, verify it against SHA256SUMS.txt when available, launch the silent installer, and then exit.\n\nThis page will lose its connection while the hub updates. Finish any chats, tasks or Home Assistant approvals first.\n\nYour data folder is kept.',
      confirmLabel: 'Download & install',
      cancelLabel: 'Cancel',
      tone: 'danger',
    });
    if (!ok) return;
    state.update.phase = 'installing';
    state.update.manual = true;
    renderUpdateBanner();
    syncUpdateButton();
    try {
      const result = await api('/api/update/install', { method: 'POST', body: {} });
      state.update.phase = 'installed';
      state.update.installedVersion = (result && result.version) || latest;
      state.update.manual = true;
      renderUpdateBanner();
      syncUpdateButton();
      toast('The installer has been launched.', 'success');
    } catch (error) {
      if (error && error.status === 401) return;
      state.update.phase = 'error';
      state.update.error = ((error && error.message) || 'The update could not be started.') + ' You can download the release from GitHub and install it manually.';
      state.update.manual = true;
      renderUpdateBanner();
      syncUpdateButton();
      toast('The update could not be started.', 'error');
    }
  }

  function dismissUpdateBanner() {
    const update = state.update;
    if (update.phase === 'available' && update.data && update.data.latest) {
      update.dismissed = String(update.data.latest);
      saveSession(DISMISS_KEY, update.dismissed);
    } else if (update.phase === 'not-configured' || update.phase === 'disabled' || update.phase === 'error') {
      update.manual = false;
    }
    hideUpdateBanner();
  }

  /* ── Settings: secret helpers & form field sync ──────────────────────── */

  function getSettingsPreset(id) {
    return PRESETS.find((preset) => preset.id === id) || null;
  }

  function providerPresetDiffers() {
    const select = byId('settingsProviderPreset');
    const saved = state.settings && state.settings.provider ? state.settings.provider.preset : 'custom';
    return Boolean(select) && select.value !== (saved || 'custom');
  }

  function providerSecretUI() {
    const saved = (state.settings && state.settings.provider) || {};
    const select = byId('settingsProviderPreset');
    const input = byId('settingsProviderApiKey');
    const clear = byId('settingsProviderClearKey');
    const wrap = byId('settingsProviderClearWrap');
    const hint = byId('settingsProviderKeyHint');
    if (!select || !input || !clear || !wrap || !hint) return;
    const preset = getSettingsPreset(select.value);
    const presetDiffers = providerPresetDiffers();
    const hasKey = Boolean(saved.hasApiKey);
    const typed = input.value.trim() !== '';
    if (typed) clear.checked = false;
    wrap.hidden = !hasKey || presetDiffers;
    clear.disabled = typed || presetDiffers;
    if (!hasKey || presetDiffers) clear.checked = false;
    input.disabled = clear.checked && hasKey && !presetDiffers;
    input.placeholder = hasKey && !presetDiffers ? 'Saved key — leave blank to keep' : 'Paste your key';
    if (typed) hint.textContent = 'A new key will replace the saved one when you save.';
    else if (clear.checked) hint.textContent = 'The saved key will be removed when you save.';
    else if (hasKey && presetDiffers) hint.textContent = 'The saved key belongs to the previous provider and will be removed when you save. Enter a new key for this provider.';
    else if (hasKey) hint.textContent = 'A key is saved. Leave blank to keep it.';
    else hint.textContent = preset && preset.needsKey ? 'No key saved. This provider expects an API key.' : 'No key saved. Optional for this provider.';
  }

  function simpleSecretUI({ inputId, clearId, wrapId, hintId, hasKey, savedText, emptyText, placeholderSaved, placeholderNew }) {
    const input = byId(inputId);
    const clear = byId(clearId);
    const wrap = byId(wrapId);
    const hint = byId(hintId);
    if (!input || !clear || !wrap || !hint) return;
    const typed = input.value.trim() !== '';
    if (typed) clear.checked = false;
    wrap.hidden = !hasKey;
    clear.disabled = typed;
    if (!hasKey) clear.checked = false;
    input.disabled = clear.checked && hasKey;
    input.placeholder = hasKey ? placeholderSaved : placeholderNew;
    if (typed) hint.textContent = 'A new key will be saved when you save.';
    else if (clear.checked) hint.textContent = 'The saved key will be removed when you save.';
    else hint.textContent = hasKey ? savedText : emptyText;
  }

  function haSecretUI() {
    const saved = (state.settings && state.settings.homeAssistant) || {};
    simpleSecretUI({
      inputId: 'settingsHaToken',
      clearId: 'settingsHaClearToken',
      wrapId: 'settingsHaClearWrap',
      hintId: 'settingsHaTokenHint',
      hasKey: Boolean(saved.hasToken),
      savedText: 'A token is saved. Leave blank to keep it.',
      emptyText: 'No token saved.',
      placeholderSaved: 'Saved token — leave blank to keep',
      placeholderNew: 'Paste a long-lived access token',
    });
  }

  function voiceSecretUI(which) {
    const voice = (state.settings && state.settings.voice) || {};
    const isStt = which === 'stt';
    simpleSecretUI({
      inputId: isStt ? 'settingsVoiceSttKey' : 'settingsVoiceTtsKey',
      clearId: isStt ? 'settingsVoiceSttClearKey' : 'settingsVoiceTtsClearKey',
      wrapId: isStt ? 'settingsVoiceSttClearWrap' : 'settingsVoiceTtsClearWrap',
      hintId: isStt ? 'settingsVoiceSttKeyHint' : 'settingsVoiceTtsKeyHint',
      hasKey: Boolean(isStt ? voice.hasSttKey : voice.hasTtsKey),
      savedText: 'A key is saved. Leave blank to keep it.',
      emptyText: 'No key saved.',
      placeholderSaved: 'Saved key — leave blank to keep',
      placeholderNew: 'Paste key',
    });
  }

  function updateVoiceSettingsUI() {
    const toggle = byId('settingsVoiceEnabled');
    const fields = byId('settingsVoiceFields');
    if (!toggle || !fields) return;
    fields.hidden = !toggle.checked;
  }

  function updateHaSettingsUI() {
    const toggle = byId('settingsHaEnabled');
    const fields = byId('settingsHaFields');
    const allow = byId('settingsHaAllowControl');
    if (!toggle || !fields || !allow) return;
    fields.hidden = !toggle.checked;
    allow.disabled = !toggle.checked;
    if (!toggle.checked) allow.checked = false;
  }

  function updateUpdatesSettingsUI() {
    const toggle = byId('settingsUpdatesEnabled');
    const repoInput = byId('settingsUpdatesRepo');
    const warn = byId('settingsUpdatesWarn');
    if (!toggle || !repoInput || !warn) return;
    const enabled = toggle.checked;
    const repo = repoInput.value.trim();
    let message = '';
    if (enabled && !repo) message = 'No repository set yet. Update checks will report that the channel is not configured until you add owner/repo.';
    else if (repo && !REPO_RE.test(repo)) message = 'The repository should look like owner/repo (letters, numbers, dots, dashes and underscores).';
    warn.hidden = !message;
    warn.textContent = message;
  }

  function networkLanUrls() {
    const network = (state.settings && state.settings.network) || {};
    const list = [];
    for (const url of [
      ...(Array.isArray(network.lanUrls) ? network.lanUrls : []),
      ...(Array.isArray(network.activeLanUrls) ? network.activeLanUrls : []),
    ]) {
      if (typeof url === 'string' && url && !list.includes(url)) list.push(url);
    }
    if (!list.length) {
      try {
        if (!isLoopbackHost(location.hostname)) list.push(location.origin);
      } catch { /* ignore */ }
    }
    return list;
  }

  function updateNetworkSettingsUI() {
    const toggle = byId('settingsLanToggle');
    const publicUrlInput = byId('settingsNetworkPublicUrl');
    const portInput = byId('settingsNetworkPort');
    const suggestions = byId('settingsNetworkSuggestions');
    const useDetected = byId('settingsNetworkUseDetectedBtn');
    const info = byId('settingsNetworkInfo');
    const warn = byId('settingsNetworkWarning');
    if (!toggle || !publicUrlInput || !portInput || !suggestions || !info || !warn) return;
    const lanOn = toggle.checked;
    const publicUrl = publicUrlInput.value.trim();
    const port = portInput.value.trim() || String((state.settings && state.settings.network && state.settings.network.port) || '');
    const lanUrls = networkLanUrls();
    suggestions.replaceChildren();
    if (lanOn && lanUrls.length) {
      suggestions.hidden = false;
      suggestions.append(el('span', { text: 'Detected on this network:' }));
      for (const url of lanUrls) {
        suggestions.append(el('button', {
          type: 'button',
          class: 'btn btn-ghost btn-sm',
          text: url,
          'data-use-url': url,
          title: 'Use this address as the hub address',
        }));
      }
    } else {
      suggestions.hidden = true;
    }
    if (useDetected) useDetected.hidden = !(lanOn && lanUrls.length);
    info.textContent = lanOn
      ? `Listening on all network interfaces (0.0.0.0), port ${port || '—'}. Local address: http://127.0.0.1:${port || '—'}.` + (lanUrls.length ? ` Detected LAN address${lanUrls.length === 1 ? '' : 'es'}: ${lanUrls.join(', ')}.` : ' No LAN address has been detected yet.')
      : `Listening only on this computer (http://127.0.0.1:${port || '—'}). Devices on other machines cannot reach the hub.`;
    let message = '';
    if (!lanOn && publicUrl) message = 'A hub address is set while the hub is bound to localhost. Other devices can only reach it if something on this computer forwards to the hub (such as a reverse proxy).';
    warn.hidden = !message;
    warn.textContent = message;
  }

  function predictedHubUrl(host, port, publicUrl) {
    if (publicUrl) return publicUrl;
    try {
      const hostname = location.hostname;
      if (hostname && !isLoopbackHost(hostname)) return new URL(`${location.protocol}//${hostname}:${port}`).origin;
    } catch { /* ignore */ }
    if (host === '0.0.0.0' || host === '::') {
      const list = networkLanUrls();
      if (list.length) {
        try { const url = new URL(list[0]); url.port = String(port); return url.origin; } catch { /* ignore */ }
      }
    }
    try { return new URL(`${location.protocol}//127.0.0.1:${port}`).origin; } catch { return `http://127.0.0.1:${port}`; }
  }

  function showNetworkNotice(res, before, payload) {
    const notice = byId('networkNotice');
    if (!notice) return;
    notice.replaceChildren();
    const network = res.settings.network || {};
    const oldPort = Number(before.port) || 0;
    const newPort = Number(network.port) || oldPort;
    const portChanged = oldPort !== newPort;
    const hostChanged = (before.host || '') !== (network.host || '');
    if (!res.restartingNetwork) {
      notice.hidden = true;
      notice.replaceChildren();
      return;
    }
    const target = predictedHubUrl(network.host, newPort, network.publicUrl || '');
    notice.hidden = false;
    const span = el('span');
    span.textContent = portChanged
      ? `Network settings saved. The hub is rebinding to port ${newPort}; this page will disconnect now. Reconnect at ${target}.`
      : hostChanged
        ? `Network settings saved. The hub is now listening on ${target}; this page stays reachable at its current address.`
        : 'Network settings saved. The hub is rebinding its listener now.';
    notice.append(span);
    if (isHttpUrl(target) && target !== location.origin) {
      notice.append(el('a', { class: 'btn btn-ghost btn-sm', href: target, text: 'Open new address' }));
    }
  }

  /* ── Settings: collect + validate forms ──────────────────────────────── */

  function fieldError(errors, id, message) {
    const input = byId(id);
    errors.push({ input, message });
  }

  function collectProfile() {
    const errors = [];
    const assistantName = byId('settingsAssistantName').value.trim();
    const userName = byId('settingsUserName').value.trim();
    const timezone = byId('settingsTimezone').value.trim();
    const locale = byId('settingsLocale').value.trim();
    if (!assistantName) fieldError(errors, 'settingsAssistantName', 'Give your assistant a name.');
    if (!timezone) fieldError(errors, 'settingsTimezone', 'Enter a timezone.');
    else if (!isValidTimezone(timezone)) fieldError(errors, 'settingsTimezone', 'That timezone was not recognised. Use an IANA name such as Europe/London.');
    if (!locale) fieldError(errors, 'settingsLocale', 'Enter a locale, such as en-GB.');
    return { errors, payload: { profile: { assistantName, userName, timezone, locale } } };
  }

  function collectProvider() {
    const errors = [];
    const select = byId('settingsProviderPreset');
    const saved = (state.settings && state.settings.provider) || {};
    const preset = getSettingsPreset(select.value);
    const baseUrl = byId('settingsProviderBaseUrl').value.trim();
    const model = byId('settingsProviderModel').value.trim();
    const keyInput = byId('settingsProviderApiKey');
    const typed = keyInput.value.trim();
    const clear = byId('settingsProviderClearKey').checked;
    const presetDiffers = select.value !== (saved.preset || 'custom');
    if (!select.value) fieldError(errors, 'settingsProviderPreset', 'Choose an AI provider preset.');
    if (!baseUrl) fieldError(errors, 'settingsProviderBaseUrl', 'Enter the AI provider base URL.');
    else if (!isHttpUrl(baseUrl)) fieldError(errors, 'settingsProviderBaseUrl', 'The base URL must start with http:// or https://.');
    if (!model) fieldError(errors, 'settingsProviderModel', 'Enter the model name.');
    if (preset && preset.needsKey && !typed && (!saved.hasApiKey || presetDiffers) && !clear) {
      fieldError(errors, 'settingsProviderApiKey', `Enter an API key for ${preset.label || preset.id}.`);
    }
    const keyValue = typed ? typed : (clear || presetDiffers) ? null : undefined;
    const provider = { preset: select.value, baseUrl, model };
    if (keyValue !== undefined) provider.apiKey = keyValue;
    const testBody = { baseUrl, model };
    if (keyValue !== undefined) testBody.apiKey = keyValue;
    return { errors, payload: { provider }, testBody };
  }

  function collectVoice() {
    const errors = [];
    const enabled = byId('settingsVoiceEnabled').checked;
    const sttBaseUrl = byId('settingsVoiceSttBaseUrl').value.trim();
    const sttModel = byId('settingsVoiceSttModel').value.trim();
    const sttKey = byId('settingsVoiceSttKey').value.trim();
    const sttClear = byId('settingsVoiceSttClearKey').checked;
    const ttsBaseUrl = byId('settingsVoiceTtsBaseUrl').value.trim();
    const ttsModel = byId('settingsVoiceTtsModel').value.trim();
    const ttsVoice = byId('settingsVoiceTtsVoice').value.trim();
    const ttsKey = byId('settingsVoiceTtsKey').value.trim();
    const ttsClear = byId('settingsVoiceTtsClearKey').checked;
    if (enabled) {
      if (!sttBaseUrl) fieldError(errors, 'settingsVoiceSttBaseUrl', 'Enter the speech-to-text base URL, or turn voice off.');
      else if (!isHttpUrl(sttBaseUrl)) fieldError(errors, 'settingsVoiceSttBaseUrl', 'The speech-to-text base URL must start with http:// or https://.');
      if (!sttModel) fieldError(errors, 'settingsVoiceSttModel', 'Enter the speech-to-text model name.');
      if (!ttsBaseUrl) fieldError(errors, 'settingsVoiceTtsBaseUrl', 'Enter the text-to-speech base URL, or turn voice off.');
      else if (!isHttpUrl(ttsBaseUrl)) fieldError(errors, 'settingsVoiceTtsBaseUrl', 'The text-to-speech base URL must start with http:// or https://.');
      if (!ttsModel) fieldError(errors, 'settingsVoiceTtsModel', 'Enter the text-to-speech model name.');
    }
    const voice = { enabled, sttBaseUrl, sttModel, ttsBaseUrl, ttsModel, ttsVoice };
    if (sttKey) voice.sttApiKey = sttKey; else if (sttClear) voice.sttApiKey = null;
    if (ttsKey) voice.ttsApiKey = ttsKey; else if (ttsClear) voice.ttsApiKey = null;
    const testBody = { sttBaseUrl, sttModel, ttsBaseUrl, ttsModel, ttsVoice };
    if (sttKey) testBody.sttApiKey = sttKey; else if (sttClear) testBody.sttApiKey = null;
    if (ttsKey) testBody.ttsApiKey = ttsKey; else if (ttsClear) testBody.ttsApiKey = null;
    return { errors, payload: { voice }, testBody };
  }

  function collectHomeAssistant() {
    const errors = [];
    const enabled = byId('settingsHaEnabled').checked;
    const url = byId('settingsHaUrl').value.trim();
    const tokenInput = byId('settingsHaToken');
    const typed = tokenInput.value.trim();
    const clear = byId('settingsHaClearToken').checked;
    const saved = (state.settings && state.settings.homeAssistant) || {};
    const allowControl = enabled && byId('settingsHaAllowControl').checked;
    if (enabled) {
      if (!url) fieldError(errors, 'settingsHaUrl', 'Enter your Home Assistant URL, or turn Home Assistant off.');
      else if (!isHttpUrl(url)) fieldError(errors, 'settingsHaUrl', 'The Home Assistant URL must start with http:// or https://.');
      if (!typed && clear) fieldError(errors, 'settingsHaToken', 'Home Assistant needs a token. Enter a new token, or turn Home Assistant off to remove the saved one.');
      else if (!typed && !saved.hasToken) fieldError(errors, 'settingsHaToken', 'Enter a Home Assistant long-lived access token.');
    }
    const homeAssistant = { enabled, url, allowControl };
    if (typed) homeAssistant.token = typed; else if (clear) homeAssistant.token = null;
    const testBody = { url };
    if (typed) testBody.token = typed;
    return { errors, payload: { homeAssistant }, testBody };
  }

  function collectNetwork() {
    const errors = [];
    const lanOn = byId('settingsLanToggle').checked;
    const publicUrl = byId('settingsNetworkPublicUrl').value.trim();
    const portRaw = byId('settingsNetworkPort').value.trim();
    const port = Number(portRaw);
    const saved = (state.settings && state.settings.network) || {};
    if (publicUrl && !isHttpUrl(publicUrl)) fieldError(errors, 'settingsNetworkPublicUrl', 'The hub address must start with http:// or https://.');
    if (!portRaw || !Number.isInteger(port) || port < 1 || port > 65535) fieldError(errors, 'settingsNetworkPort', 'The port must be a whole number between 1 and 65535.');
    const payload = { network: { host: lanOn ? '0.0.0.0' : '127.0.0.1', port, publicUrl } };
    const oldPort = Number(saved.port) || 0;
    const oldHost = saved.host || '';
    const portChanged = port !== oldPort;
    const turnOffLanWhileRemote = !lanOn && !isLoopbackHost(location.hostname);
    let confirm = null;
    if (!errors.length) {
      if (portChanged) {
        const target = predictedHubUrl(payload.network.host, port, publicUrl);
        confirm = {
          title: 'Change the hub port?',
          body: `The hub will rebind from port ${oldPort} to ${port} and this page will disconnect.\n\nAfter saving, open ${target} to continue; you may need to sign in again there.`,
          confirmLabel: 'Change port and save',
          tone: 'danger',
        };
      } else if (turnOffLanWhileRemote) {
        confirm = {
          title: 'Turn off network access?',
          body: 'The hub will stop listening on your network. Because you are viewing this page from another device, it will disconnect after saving. Reconnect on the computer running the hub.\n\nYour access token stays the same.',
          confirmLabel: 'Turn off network access',
          tone: 'danger',
        };
      }
    }
    return { errors, payload, confirm, meta: { oldHost, oldPort, portChanged } };
  }

  function collectAddons() {
    const mobile = byId('settingsAddonsMobile').checked;
    const watch = byId('settingsAddonsWatch').checked;
    return { errors: [], payload: { addons: { mobile: watch ? true : mobile, watch } } };
  }

  function collectUpdates() {
    const errors = [];
    const enabled = byId('settingsUpdatesEnabled').checked;
    const repo = byId('settingsUpdatesRepo').value.trim();
    if (repo && !REPO_RE.test(repo)) fieldError(errors, 'settingsUpdatesRepo', 'The repository must look like owner/repo.');
    return { errors, payload: { updates: { enabled, repo } } };
  }

  /* ── Settings: save + after-save hooks ───────────────────────────────── */

  function clearFormFeedback(form) {
    for (const node of qsa('[aria-invalid="true"]', form)) node.removeAttribute('aria-invalid');
    const status = form.querySelector('[data-form-status]');
    if (status) {
      status.hidden = true;
      status.textContent = '';
      status.removeAttribute('data-kind');
    }
  }

  function showFormStatus(form, kind, message) {
    const status = form.querySelector('[data-form-status]');
    if (!status) return;
    if (!message) {
      status.hidden = true;
      status.textContent = '';
      status.removeAttribute('data-kind');
      return;
    }
    status.hidden = false;
    status.dataset.kind = kind;
    status.textContent = message;
    status.setAttribute('role', kind === 'error' ? 'alert' : 'status');
    status.setAttribute('aria-live', kind === 'error' ? 'assertive' : 'polite');
  }

  function failForm(form, errors) {
    for (const entry of errors) {
      if (entry.input) entry.input.setAttribute('aria-invalid', 'true');
    }
    showFormStatus(form, 'error', errors.map((entry) => entry.message).join(' '));
    if (errors[0] && errors[0].input) focusSafe(errors[0].input);
  }

  async function onSubmitSettings(event) {
    event.preventDefault();
    const form = event.currentTarget;
    const section = form.dataset.settingsForm;
    if (!section || form.dataset.saving === '1') return;
    clearFormFeedback(form);
    let manualUpdateCheck = false;
    if (section === 'updates') {
      manualUpdateCheck = state.pendingManualUpdateCheck;
      state.pendingManualUpdateCheck = false;
    }
    let collected;
    if (section === 'profile') collected = collectProfile();
    else if (section === 'provider') collected = collectProvider();
    else if (section === 'voice') collected = collectVoice();
    else if (section === 'home') collected = collectHomeAssistant();
    else if (section === 'agent') collected = { errors: [], payload: { agent: { enabled: byId('settingsAgentEnabled').checked } } };
    else if (section === 'addons') collected = collectAddons();
    else if (section === 'updates') collected = collectUpdates();
    else if (section === 'network') collected = collectNetwork();
    else return;
    if (collected.errors.length) {
      failForm(form, collected.errors);
      return;
    }
    if (section === 'network' && collected.confirm) {
      const ok = await showConfirm(collected.confirm);
      if (!ok) return;
    }
    const beforeNetwork = { ...((state.settings && state.settings.network) || {}) };
    form.dataset.saving = '1';
    const submit = form.querySelector('button[type="submit"]');
    setBusy(submit, true);
    try {
      const result = await api('/api/settings', { method: 'PUT', body: collected.payload });
      if (!result || !result.settings) throw new Error('The hub did not return the saved settings.');
      state.settings = result.settings;
      await afterSettingsSaved(section, { form, payload: collected.payload, result, beforeNetwork, manualUpdateCheck });
      refreshDerivedUI();
      const messages = {
        profile: 'Profile saved.',
        provider: 'AI provider saved. New messages will use it immediately.',
        voice: 'Voice settings saved.',
        home: 'Home Assistant settings saved. Changes take effect immediately.',
        agent: 'Agent settings saved.',
        addons: 'Add-on settings saved.',
        updates: 'Update settings saved.',
        network: 'Network settings saved.' + (result.restartingNetwork ? ' The hub is rebinding its listener.' : ''),
      };
      showFormStatus(form, 'ok', messages[section] || 'Saved.');
    } catch (error) {
      if (error && error.status !== 401) {
        showFormStatus(form, 'error', (error && error.message) || 'Could not save settings.');
      }
    } finally {
      form.dataset.saving = '';
      setBusy(submit, false);
    }
  }

  async function afterSettingsSaved(section, { form, result, beforeNetwork, manualUpdateCheck }) {
    const settings = state.settings;
    if (section === 'profile') {
      const profile = settings.profile || {};
      setInputValue('settingsAssistantName', profile.assistantName || '');
      setInputValue('settingsUserName', profile.userName || '');
      setInputValue('settingsTimezone', profile.timezone || '');
      setInputValue('settingsLocale', profile.locale || '');
    } else if (section === 'provider') {
      setInputValue('settingsProviderApiKey', '');
      const clear = byId('settingsProviderClearKey');
      if (clear) clear.checked = false;
      providerSecretUI();
      clearResult(byId('settingsProviderTestStatus'));
    } else if (section === 'voice') {
      setInputValue('settingsVoiceSttKey', '');
      setInputValue('settingsVoiceTtsKey', '');
      const sttClear = byId('settingsVoiceSttClearKey');
      const ttsClear = byId('settingsVoiceTtsClearKey');
      if (sttClear) sttClear.checked = false;
      if (ttsClear) ttsClear.checked = false;
      voiceSecretUI('stt');
      voiceSecretUI('tts');
      clearResult(byId('settingsVoiceTestStatus'));
    } else if (section === 'home') {
      setInputValue('settingsHaToken', '');
      const clear = byId('settingsHaClearToken');
      if (clear) clear.checked = false;
      haSecretUI();
      clearResult(byId('settingsHaTestStatus'));
      const haSettings = settings.homeAssistant || {};
      const override = { enabled: Boolean(haSettings.enabled), allowControl: Boolean(haSettings.allowControl), until: Date.now() + 6000 };
      state.home.override = override;
      await refreshHome({ silent: true });
      renderHome();
      setTimeout(() => {
        if (state.home.override === override) {
          state.home.override = null;
          refreshHome({ silent: true });
        }
      }, 5800);
    } else if (section === 'agent') {
      await refreshAgents({ silent: true });
      renderAgents();
    } else if (section === 'addons') {
      const addons = settings.addons || {};
      const mobile = byId('settingsAddonsMobile');
      const watch = byId('settingsAddonsWatch');
      if (mobile) mobile.checked = Boolean(addons.mobile);
      if (watch) watch.checked = Boolean(addons.watch);
      updateAddonsSettingsAvailability();
      refreshAddonsUI();
    } else if (section === 'updates') {
      const updates = settings.updates || {};
      const enabled = byId('settingsUpdatesEnabled');
      const repo = byId('settingsUpdatesRepo');
      if (enabled) enabled.checked = Boolean(updates.enabled);
      if (repo) repo.value = updates.repo || '';
      updateUpdatesSettingsUI();
      await checkForUpdates({ manual: manualUpdateCheck });
    } else if (section === 'network') {
      const network = settings.network || {};
      const toggle = byId('settingsLanToggle');
      const publicUrl = byId('settingsNetworkPublicUrl');
      const port = byId('settingsNetworkPort');
      if (toggle) toggle.checked = network.host === '0.0.0.0' || network.host === '::';
      if (publicUrl) publicUrl.value = network.publicUrl || '';
      if (port) port.value = String(network.port || '');
      updateNetworkSettingsUI();
      showNetworkNotice(result, beforeNetwork, null);
      refreshAddonsUI();
    }
  }

  async function runSettingsTest(kind) {
    if (kind === 'provider') {
      const form = byId('providerForm');
      clearFormFeedback(form);
      const collected = collectProvider();
      if (collected.errors.length) { failForm(form, collected.errors); return; }
      const button = byId('settingsProviderTestBtn');
      const statusNode = byId('settingsProviderTestStatus');
      setBusy(button, true);
      clearResult(statusNode);
      try {
        const result = await api('/api/settings/test-provider', { method: 'POST', body: collected.testBody });
        const model = (result && result.model) || collected.payload.provider.model;
        const latency = result && Number.isFinite(Number(result.latencyMs)) ? ` in ${Number(result.latencyMs)} ms` : '';
        setResult(statusNode, 'ok', `Connected — ${model} answered${latency}.`);
      } catch (error) {
        if (error && error.status !== 401) setResult(statusNode, 'error', (error && error.message) || 'The test failed.');
      } finally {
        setBusy(button, false);
      }
      return;
    }
    if (kind === 'home') {
      const form = byId('haForm');
      clearFormFeedback(form);
      const collected = collectHomeAssistant();
      if (collected.errors.length) { failForm(form, collected.errors); return; }
      const button = byId('settingsHaTestBtn');
      const statusNode = byId('settingsHaTestStatus');
      setBusy(button, true);
      clearResult(statusNode);
      try {
        const result = await api('/api/settings/test-home', { method: 'POST', body: collected.testBody });
        const message = (result && result.message) || 'Connected to Home Assistant.';
        const count = result && Number.isFinite(Number(result.entities)) ? ` · ${Number(result.entities)} entities found` : '';
        setResult(statusNode, 'ok', message + count + '.');
      } catch (error) {
        if (error && error.status !== 401) setResult(statusNode, 'error', (error && error.message) || 'The test failed.');
      } finally {
        setBusy(button, false);
      }
      return;
    }
    if (kind === 'voice') {
      const form = byId('voiceForm');
      clearFormFeedback(form);
      const collected = collectVoice();
      if (collected.errors.length) { failForm(form, collected.errors); return; }
      const button = byId('settingsVoiceTestBtn');
      const statusNode = byId('settingsVoiceTestStatus');
      setBusy(button, true);
      clearResult(statusNode);
      try {
        const result = await api('/api/settings/test-voice', { method: 'POST', body: collected.testBody });
        const stt = Boolean(result && result.stt);
        const tts = Boolean(result && result.tts);
        const notes = Array.isArray(result && result.notes) ? result.notes.map(String) : [];
        setResult(statusNode, stt && tts ? 'ok' : 'warn',
          `Speech-to-text: ${stt ? 'ready' : 'not available'} · Text-to-speech: ${tts ? 'ready' : 'not available'}.` + (notes.length ? ' ' + notes.join(' ') : ''));
      } catch (error) {
        if (error && error.status !== 401) setResult(statusNode, 'error', (error && error.message) || 'The test failed.');
      } finally {
        setBusy(button, false);
      }
    }
  }

  function hydrateSettingsForms() {
    if (!state.settings) return;
    const settings = state.settings;
    const profile = settings.profile || {};
    setInputValue('settingsAssistantName', profile.assistantName || '');
    setInputValue('settingsUserName', profile.userName || '');
    setInputValue('settingsTimezone', profile.timezone || '');
    setInputValue('settingsLocale', profile.locale || '');

    const provider = settings.provider || {};
    buildProviderOptions(provider.preset || 'custom');
    setInputValue('settingsProviderBaseUrl', provider.baseUrl || '');
    setInputValue('settingsProviderModel', provider.model || '');
    setInputValue('settingsProviderApiKey', '');
    const providerClear = byId('settingsProviderClearKey');
    if (providerClear) providerClear.checked = false;
    providerSecretUI();

    const voice = settings.voice || {};
    const voiceToggle = byId('settingsVoiceEnabled');
    if (voiceToggle) voiceToggle.checked = Boolean(voice.enabled);
    setInputValue('settingsVoiceSttBaseUrl', voice.sttBaseUrl || '');
    setInputValue('settingsVoiceSttModel', voice.sttModel || '');
    setInputValue('settingsVoiceSttKey', '');
    setInputValue('settingsVoiceTtsBaseUrl', voice.ttsBaseUrl || '');
    setInputValue('settingsVoiceTtsModel', voice.ttsModel || '');
    setInputValue('settingsVoiceTtsVoice', voice.ttsVoice || '');
    setInputValue('settingsVoiceTtsKey', '');
    const sttClear = byId('settingsVoiceSttClearKey');
    const ttsClear = byId('settingsVoiceTtsClearKey');
    if (sttClear) sttClear.checked = false;
    if (ttsClear) ttsClear.checked = false;
    updateVoiceSettingsUI();
    voiceSecretUI('stt');
    voiceSecretUI('tts');

    const ha = settings.homeAssistant || {};
    const haToggle = byId('settingsHaEnabled');
    const allow = byId('settingsHaAllowControl');
    if (haToggle) haToggle.checked = Boolean(ha.enabled);
    if (allow) allow.checked = Boolean(ha.allowControl && ha.enabled);
    setInputValue('settingsHaUrl', ha.url || '');
    setInputValue('settingsHaToken', '');
    const haClear = byId('settingsHaClearToken');
    if (haClear) haClear.checked = false;
    updateHaSettingsUI();
    haSecretUI();

    const agent = settings.agent || {};
    const agentToggle = byId('settingsAgentEnabled');
    if (agentToggle) agentToggle.checked = Boolean(agent.enabled);

    const addons = settings.addons || {};
    const mobile = byId('settingsAddonsMobile');
    const watch = byId('settingsAddonsWatch');
    if (mobile) mobile.checked = Boolean(addons.mobile);
    if (watch) watch.checked = Boolean(addons.watch);
    updateAddonsSettingsAvailability();

    const updates = settings.updates || {};
    const updatesToggle = byId('settingsUpdatesEnabled');
    if (updatesToggle) updatesToggle.checked = updates.enabled !== false;
    setInputValue('settingsUpdatesRepo', updates.repo || '');
    updateUpdatesSettingsUI();

    const network = settings.network || {};
    const lanToggle = byId('settingsLanToggle');
    if (lanToggle) lanToggle.checked = network.host === '0.0.0.0' || network.host === '::';
    setInputValue('settingsNetworkPublicUrl', network.publicUrl || '');
    setInputValue('settingsNetworkPort', network.port || '');
    updateNetworkSettingsUI();

    for (const id of ['settingsProviderTestStatus', 'settingsVoiceTestStatus', 'settingsHaTestStatus']) clearResult(byId(id));
  }

  function buildProviderOptions(currentId) {
    const select = byId('settingsProviderPreset');
    if (!select) return;
    select.replaceChildren();
    const options = PRESETS.slice();
    if (currentId && !options.some((preset) => preset.id === currentId)) {
      options.push({ id: currentId, label: currentId, baseUrl: '', model: '', needsKey: false });
    }
    for (const preset of options) {
      select.append(el('option', { value: preset.id, text: preset.label || preset.id }));
    }
    select.value = currentId || 'custom';
  }

  function onProviderPresetChange() {
    const select = byId('settingsProviderPreset');
    const preset = getSettingsPreset(select.value);
    if (!preset) return;
    setInputValue('settingsProviderBaseUrl', preset.baseUrl || '');
    setInputValue('settingsProviderModel', preset.model || '');
    setInputValue('settingsProviderApiKey', '');
    const clear = byId('settingsProviderClearKey');
    if (clear) clear.checked = false;
    clearResult(byId('settingsProviderTestStatus'));
    providerSecretUI();
  }

  function onSettingsFormEdit(event) {
    const target = event.target;
    const form = event.currentTarget;
    if (target && target.getAttribute && target.getAttribute('aria-invalid') === 'true') target.removeAttribute('aria-invalid');
    showFormStatus(form, '', '');
    if (form.dataset.settingsForm === 'network') {
      const notice = byId('networkNotice');
      if (notice) { notice.hidden = true; notice.replaceChildren(); }
    }
    // The native select/checkbox change handlers below own secret and visibility
    // state; here we only clear stale form feedback.
    const section = form.dataset.settingsForm;
    if (section === 'provider') clearResult(byId('settingsProviderTestStatus'));
    if (section === 'voice') clearResult(byId('settingsVoiceTestStatus'));
    if (section === 'home') clearResult(byId('settingsHaTestStatus'));
  }

  /* ── Security actions ────────────────────────────────────────────────── */

  function showSecurityStatus(kind, message) {
    const node = byId('securityStatus');
    if (!node) return;
    node.hidden = !message;
    node.dataset.kind = kind;
    node.textContent = message || '';
  }

  async function rotateHubToken() {
    const ok = await showConfirm({
      title: 'Rotate the hub access token?',
      body: 'A new access token will be generated immediately. Other browsers and paired phones will be signed out and must use the new token.\n\nThis browser is signed in again automatically with the new token. Copy the new token if you need to sign in elsewhere.',
      confirmLabel: 'Rotate token',
      cancelLabel: 'Cancel',
      tone: 'danger',
    });
    if (!ok) return;
    const button = byId('settingsRotateTokenBtn');
    setBusy(button, true);
    showSecurityStatus('', '');
    try {
      const result = await api('/api/settings/rotate-token', { method: 'POST', body: {} });
      if (result && result.token) {
        state.settings.hubToken = result.token;
        setInputValue('settingsHubToken', result.token);
        refreshDerivedUI();
      }
      showSecurityStatus('ok', 'Hub access token rotated. Other sessions and paired devices will need the new token.');
      toast('Hub access token rotated.', 'success');
    } catch (error) {
      if (error && error.status !== 401) {
        showSecurityStatus('error', (error && error.message) || 'Could not rotate the hub token.');
      }
    } finally {
      setBusy(button, false);
    }
  }

  async function rotateRunnerToken() {
    const ok = await showConfirm({
      title: 'Rotate the runner token?',
      body: 'A new runner token will be generated immediately. Any runner still using the old token will be rejected until it is reconfigured with the new one.\n\nThe hub access token keeps working. The new runner token will be shown in this page.',
      confirmLabel: 'Rotate runner token',
      cancelLabel: 'Cancel',
      tone: 'danger',
    });
    if (!ok) return;
    const button = byId('settingsRotateRunnerBtn');
    setBusy(button, true);
    try {
      const result = await api('/api/settings/rotate-runner-token', { method: 'POST', body: {} });
      if (result && result.runnerToken) {
        state.settings.agent = { ...(state.settings.agent || {}), runnerToken: result.runnerToken, hasRunnerToken: true };
        setInputValue('settingsRunnerToken', result.runnerToken);
        setInputValue('agentsRunnerToken', result.runnerToken);
      }
      showFormStatus(byId('agentForm'), 'ok', 'Runner token rotated. Update any runners that used the old token.');
      toast('Runner token rotated.', 'success');
      updateRunnerStatusUI();
    } catch (error) {
      if (error && error.status !== 401) showFormStatus(byId('agentForm'), 'error', (error && error.message) || 'Could not rotate the runner token.');
    } finally {
      setBusy(button, false);
    }
  }

  async function signOut() {
    const ok = await showConfirm({
      title: 'Sign out of this browser?',
      body: 'This clears the session cookie in this browser and returns you to the sign-in page. Your hub keeps running and your settings stay unchanged. Other browsers and paired devices are not affected.',
      confirmLabel: 'Sign out',
      cancelLabel: 'Cancel',
      tone: 'danger',
    });
    if (!ok) return;
    try {
      await api('/api/logout', { method: 'POST', body: {} });
    } catch (error) {
      if (error && error.status === 0) { toast('Could not reach the hub to sign out. Try again.', 'error'); return; }
    }
    try { location.assign('/login'); } catch { location.href = '/login'; }
  }

  /* ── Tabs, hash routing, settings sub-tabs ───────────────────────────── */

  function tabFromHash() {
    const raw = String(location.hash || '').replace(/^#/, '').toLowerCase();
    return TABS.some((tab) => tab.id === raw) ? raw : '';
  }

  function updateDocumentTitle() {
    const label = (TABS.find((tab) => tab.id === state.tab) || { label: 'J.A.R.V.I.S.' }).label;
    const count = state.approvals.items.length;
    document.title = (count ? `(${count}) ` : '') + label + ' · J.A.R.V.I.S. Community Edition';
  }

  function switchTab(tabId, { fromHash = false } = {}) {
    if (!TABS.some((tab) => tab.id === tabId)) tabId = 'chat';
    if (state.tab === tabId) return;
    state.tab = tabId;
    for (const tab of TABS) {
      const button = byId('tab-' + tab.id);
      const panel = byId('panel-' + tab.id);
      if (button) {
        const selected = tab.id === tabId;
        button.setAttribute('aria-selected', selected ? 'true' : 'false');
        button.tabIndex = selected ? 0 : -1;
      }
      if (panel) panel.hidden = tab.id !== tabId;
    }
    if (!fromHash) {
      const hash = '#' + tabId;
      if (location.hash !== hash) {
        try { history.pushState(null, '', hash); } catch { location.hash = tabId; }
      }
    }
    const main = byId('main');
    if (main) main.scrollTop = 0;
    updateDocumentTitle();
    updateJumpButton();
    if (tabId === 'chat') {
      updateChatEmpty();
      if (state.chat.pinned) scrollChatToBottom();
      updateJumpButton();
    } else if (tabId === 'home') {
      refreshHome({ silent: true });
    } else if (tabId === 'agents') {
      refreshAgents({ silent: true });
    } else if (tabId === 'addons') {
      refreshAddonsUI();
      updatePairingCountdown();
    } else if (tabId === 'settings') {
      showSettingsSection(state.settingsSection, { focus: false });
    }
  }

  function syncTabFromHash() {
    if (!state.booted) return;
    const tab = tabFromHash();
    if (tab && tab !== state.tab) switchTab(tab, { fromHash: true });
    else if (!tab && state.tab && state.tab !== 'chat') switchTab('chat', { fromHash: true });
  }

  function showSettingsSection(section, { focus = false } = {}) {
    const target = SETTINGS_SECTIONS.includes(section) ? section : 'profile';
    state.settingsSection = target;
    for (const button of qsa('[data-settings-tab]')) {
      const selected = button.dataset.settingsTab === target;
      button.setAttribute('aria-selected', selected ? 'true' : 'false');
      button.tabIndex = selected ? 0 : -1;
    }
    for (const panel of qsa('[data-settings-panel]')) {
      panel.hidden = panel.dataset.settingsPanel !== target;
    }
    if (focus) {
      const button = byId('settings-tab-' + target);
      focusSafe(button);
    }
    if (target === 'agent' && state.booted) refreshAgents({ silent: true });
  }

  function openSettings(section) {
    const target = SETTINGS_SECTIONS.includes(section) ? section : 'profile';
    switchTab('settings');
    showSettingsSection(target, { focus: true });
  }

  function onTabsClick(event) {
    const button = event.target.closest('button[data-tab]');
    if (!button) return;
    switchTab(button.dataset.tab);
  }

  function onTabsKeydown(event) {
    const current = event.target.closest('button[data-tab]');
    if (!current) return;
    const index = TABS.findIndex((tab) => tab.id === current.dataset.tab);
    if (index < 0) return;
    let next = -1;
    if (event.key === 'ArrowRight') next = (index + 1) % TABS.length;
    else if (event.key === 'ArrowLeft') next = (index - 1 + TABS.length) % TABS.length;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = TABS.length - 1;
    if (next < 0) return;
    event.preventDefault();
    switchTab(TABS[next].id);
    focusSafe(byId('tab-' + TABS[next].id));
  }

  function onSettingsNavClick(event) {
    const button = event.target.closest('[data-settings-tab]');
    if (!button) return;
    showSettingsSection(button.dataset.settingsTab, { focus: false });
  }

  function onSettingsNavKeydown(event) {
    const button = event.target.closest('[data-settings-tab]');
    if (!button) return;
    if (!['ArrowDown', 'ArrowUp', 'ArrowRight', 'ArrowLeft', 'Home', 'End'].includes(event.key)) return;
    const index = SETTINGS_SECTIONS.indexOf(state.settingsSection);
    let next = index;
    if (event.key === 'ArrowDown' || event.key === 'ArrowRight') next = (index + 1) % SETTINGS_SECTIONS.length;
    else if (event.key === 'ArrowUp' || event.key === 'ArrowLeft') next = (index - 1 + SETTINGS_SECTIONS.length) % SETTINGS_SECTIONS.length;
    else if (event.key === 'Home') next = 0;
    else if (event.key === 'End') next = SETTINGS_SECTIONS.length - 1;
    event.preventDefault();
    showSettingsSection(SETTINGS_SECTIONS[next], { focus: true });
  }

  /* ── Boot + hydration ────────────────────────────────────────────────── */

  function refreshDerivedUI() {
    if (!state.settings) return;
    updateDerivedIdentity();
    renderSystemInfo();
    updateAddonsSettingsAvailability();
    updateRunnerStatusUI();
    updateAgentEnabledUI();
    refreshAddonsUI();
    // Keep the active section's add-on availability stable if settings changed.
    if (state.settingsSection === 'addons') {
      const addons = state.settings.addons || {};
      const mobile = byId('settingsAddonsMobile');
      const watch = byId('settingsAddonsWatch');
      if (mobile) mobile.checked = Boolean(addons.mobile);
      if (watch) watch.checked = Boolean(addons.watch);
    }
    updateDocumentTitle();
  }

  function showBootError(message) {
    const boot = byId('boot');
    if (boot) boot.hidden = false;
    byId('app').hidden = true;
    setText('bootTitle', "Couldn't connect to your hub");
    setText('bootText', message || 'Make sure the hub is running and that this device can reach it.');
    const spinner = byId('bootSpinner');
    if (spinner) spinner.hidden = true;
    const retry = byId('bootRetry');
    if (retry) retry.hidden = false;
  }

  async function boot() {
    state.booted = false;
    state.authLost = false;
    authLost = false;
    state.tab = null;
    state.connection = 'checking';
    state.update.dismissed = readSession(DISMISS_KEY) || '';
    byId('app').hidden = true;
    const bootNode = byId('boot');
    if (bootNode) bootNode.hidden = false;
    setText('bootTitle', 'Connecting to your hub');
    setText('bootText', 'Loading your settings…');
    const spinner = byId('bootSpinner');
    if (spinner) spinner.hidden = false;
    const retry = byId('bootRetry');
    if (retry) retry.hidden = true;

    try {
      const healthRes = await fetch('/api/health', { credentials: 'same-origin', cache: 'no-store', headers: { Accept: 'application/json' } });
      let health = null;
      try { health = await healthRes.json(); } catch { health = null; }
      if (!healthRes.ok) throw new ApiError(healthRes.status, 'The hub is not responding correctly.');
      state.health = health;
      if (health && health.configured === false) {
        try { location.replace('/setup'); } catch { location.href = '/setup'; }
        return;
      }
      const data = await api('/api/settings');
      if (!data || !data.settings) throw new Error('The hub returned an unexpected settings response.');
      state.settings = data.settings;

      hydrateChat();
      hydrateSettingsForms();
      refreshDerivedUI();
      renderChat();
      state.settingsSection = 'profile';
      showSettingsSection('profile', { focus: false });

      state.booted = true;
      const bootEl = byId('boot');
      if (bootEl) bootEl.hidden = true;
      byId('app').hidden = false;
      setConnection('online');

      state.tab = null;
      const initial = tabFromHash() || 'chat';
      switchTab(initial, { fromHash: true });
      if (!tabFromHash()) {
        try { history.replaceState(null, '', '#chat'); } catch { /* ignore */ }
      }
      updateDocumentTitle();
      refreshApprovals({ silent: true });
      checkForUpdates({ manual: false });
      startTimers();
    } catch (error) {
      if (error && error.status === 401) return;
      showBootError((error && error.message) || 'Could not connect to the hub.');
    }
  }

  /* ── Timers / visibility ─────────────────────────────────────────────── */

  function startTimers() {
    for (const timer of state.timers) clearInterval(timer);
    state.timers = [];
    state.timers.push(window.setInterval(() => { if (!document.hidden) pollHealth(); }, 20000));
    state.timers.push(window.setInterval(() => { if (!document.hidden) refreshApprovals({ silent: true }); }, 5000));
    state.timers.push(window.setInterval(() => {
      if (document.hidden || state.tab !== 'home') return;
      refreshHome({ silent: true });
    }, 10000));
    state.timers.push(window.setInterval(() => {
      if (document.hidden || state.tab !== 'agents') return;
      refreshAgents({ silent: true });
    }, 6000));
    state.timers.push(window.setInterval(() => {
      if (!document.hidden && state.pairing.code) updatePairingCountdown();
    }, 1000));
  }

  function onVisibilityChange() {
    if (document.hidden || !state.booted) return;
    pollHealth();
    refreshApprovals({ silent: true });
    refreshActiveView();
    if (state.pairing.code) updatePairingCountdown();
  }

  /* ── Event wiring ────────────────────────────────────────────────────── */

  function bindChat() {
    const form = byId('chatForm');
    if (form) form.addEventListener('submit', (event) => { event.preventDefault(); submitChat(); });
    const input = byId('chatInput');
    if (input) {
      input.addEventListener('input', autoGrowChatInput);
      input.addEventListener('keydown', (event) => {
        if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
          if (state.chat.streaming) return;
          event.preventDefault();
          submitChat();
        }
      });
    }
    const stop = byId('chatStopBtn');
    if (stop) stop.addEventListener('click', () => {
      if (state.chat.controller) {
        try { state.chat.controller.abort(); } catch { /* ignore */ }
      }
      focusSafe(byId('chatInput'));
    });
    const newChat = byId('newChatBtn');
    if (newChat) newChat.addEventListener('click', onNewChat);
    const messages = byId('messages');
    if (messages) messages.addEventListener('scroll', () => {
      state.chat.pinned = isChatNearBottom();
      updateJumpButton();
    }, { passive: true });
    const jump = byId('jumpLatest');
    if (jump) jump.addEventListener('click', () => scrollChatToBottom());
    const suggestions = byId('chatSuggestions');
    if (suggestions) suggestions.addEventListener('click', (event) => {
      const button = event.target.closest('.suggestion');
      if (!button) return;
      const field = byId('chatInput');
      if (!field) return;
      field.value = button.textContent.trim();
      autoGrowChatInput();
      focusSafe(field);
    });
    const copyChat = byId('copyChatBtn');
    if (copyChat) copyChat.addEventListener('click', copyCurrentChat);
  }

  function bindApprovals() {
    const list = byId('approvalList');
    if (list) list.addEventListener('click', (event) => {
      const button = event.target.closest('[data-approval-decision]');
      if (button) respondToApproval(button);
    });
    const refresh = byId('refreshApprovalsBtn');
    if (refresh) refresh.addEventListener('click', async () => {
      setBusy(refresh, true);
      await refreshApprovals({ silent: false });
      setBusy(refresh, false);
    });
  }

  function bindHome() {
    const refresh = byId('refreshHomeBtn');
    if (refresh) refresh.addEventListener('click', () => refreshHome({ silent: false, manual: true }));
    const search = byId('homeSearch');
    if (search) search.addEventListener('input', () => {
      state.home.filter = search.value || '';
      renderHomeEntities();
    });
    const entities = byId('homeEntities');
    if (entities) entities.addEventListener('click', (event) => {
      const button = event.target.closest('button[data-service]');
      if (button) runHomeAction(button);
    });
  }

  function bindAgents() {
    const form = byId('taskForm');
    if (form) form.addEventListener('submit', onTaskSubmit);
    const taskText = byId('taskText');
    if (taskText) taskText.addEventListener('input', () => {
      const errorNode = byId('taskError');
      if (errorNode && !errorNode.hidden) { errorNode.hidden = true; errorNode.textContent = ''; }
    });
    const refresh = byId('refreshAgentsBtn');
    if (refresh) refresh.addEventListener('click', () => refreshAgents({ silent: false, manual: true }));
    const list = byId('taskList');
    if (list) list.addEventListener('click', (event) => {
      const button = event.target.closest('[data-cancel-task]');
      if (button) cancelTask(button);
    });
  }

  function bindAddons() {
    const pairBtn = byId('pairBtn');
    if (pairBtn) pairBtn.addEventListener('click', generatePairing);
    const newPair = byId('newPairBtn');
    if (newPair) newPair.addEventListener('click', generatePairing);
    const pageUrl = byId('addonsPageUrl');
    if (pageUrl) pageUrl.addEventListener('focus', () => { try { pageUrl.select(); } catch { /* ignore */ } });
  }

  function bindSettings() {
    for (const form of qsa('form[data-settings-form]')) {
      form.addEventListener('submit', onSubmitSettings);
      form.addEventListener('input', onSettingsFormEdit);
      form.addEventListener('change', onSettingsFormEdit);
    }
    const providerPreset = byId('settingsProviderPreset');
    if (providerPreset) providerPreset.addEventListener('change', onProviderPresetChange);
    const providerKey = byId('settingsProviderApiKey');
    if (providerKey) providerKey.addEventListener('input', providerSecretUI);
    const providerClear = byId('settingsProviderClearKey');
    if (providerClear) providerClear.addEventListener('change', providerSecretUI);

    const voiceToggle = byId('settingsVoiceEnabled');
    if (voiceToggle) voiceToggle.addEventListener('change', () => {
      updateVoiceSettingsUI();
      clearResult(byId('settingsVoiceTestStatus'));
    });
    for (const id of ['settingsVoiceSttKey', 'settingsVoiceTtsKey']) {
      const input = byId(id);
      if (input) input.addEventListener('input', () => voiceSecretUI(id === 'settingsVoiceSttKey' ? 'stt' : 'tts'));
    }
    for (const id of ['settingsVoiceSttClearKey', 'settingsVoiceTtsClearKey']) {
      const input = byId(id);
      if (input) input.addEventListener('change', () => voiceSecretUI(id === 'settingsVoiceSttClearKey' ? 'stt' : 'tts'));
    }
    const voiceTest = byId('settingsVoiceTestBtn');
    if (voiceTest) voiceTest.addEventListener('click', () => runSettingsTest('voice'));

    const haToggle = byId('settingsHaEnabled');
    if (haToggle) haToggle.addEventListener('change', () => {
      updateHaSettingsUI();
      clearResult(byId('settingsHaTestStatus'));
    });
    const haToken = byId('settingsHaToken');
    if (haToken) haToken.addEventListener('input', haSecretUI);
    const haClear = byId('settingsHaClearToken');
    if (haClear) haClear.addEventListener('change', haSecretUI);
    const haTest = byId('settingsHaTestBtn');
    if (haTest) haTest.addEventListener('click', () => runSettingsTest('home'));
    const providerTest = byId('settingsProviderTestBtn');
    if (providerTest) providerTest.addEventListener('click', () => runSettingsTest('provider'));

    const addonWatch = byId('settingsAddonsWatch');
    const addonMobile = byId('settingsAddonsMobile');
    if (addonWatch) addonWatch.addEventListener('change', () => {
      if (addonWatch.checked && addonMobile) addonMobile.checked = true;
    });
    if (addonMobile) addonMobile.addEventListener('change', () => {
      if (!addonMobile.checked && addonWatch) addonWatch.checked = false;
    });

    const updatesToggle = byId('settingsUpdatesEnabled');
    const updatesRepo = byId('settingsUpdatesRepo');
    if (updatesToggle) updatesToggle.addEventListener('change', updateUpdatesSettingsUI);
    if (updatesRepo) updatesRepo.addEventListener('input', updateUpdatesSettingsUI);
    const checkUpdates = byId('settingsCheckUpdatesBtn');
    if (checkUpdates) checkUpdates.addEventListener('click', () => {
      state.pendingManualUpdateCheck = true;
      const form = byId('updatesForm');
      if (form && typeof form.requestSubmit === 'function') form.requestSubmit();
      else if (form) form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
    });

    const lanToggle = byId('settingsLanToggle');
    const publicUrl = byId('settingsNetworkPublicUrl');
    const portInput = byId('settingsNetworkPort');
    if (lanToggle) lanToggle.addEventListener('change', updateNetworkSettingsUI);
    if (publicUrl) publicUrl.addEventListener('input', updateNetworkSettingsUI);
    if (portInput) portInput.addEventListener('input', updateNetworkSettingsUI);
    const suggestions = byId('settingsNetworkSuggestions');
    if (suggestions) suggestions.addEventListener('click', (event) => {
      const button = event.target.closest('[data-use-url]');
      if (!button) return;
      if (publicUrl) publicUrl.value = button.dataset.useUrl || '';
      updateNetworkSettingsUI();
      toast('Hub address filled in from a detected network address.', 'info');
    });
    const useDetected = byId('settingsNetworkUseDetectedBtn');
    if (useDetected) useDetected.addEventListener('click', () => {
      const urls = networkLanUrls();
      if (urls.length && publicUrl) {
        publicUrl.value = urls[0];
        updateNetworkSettingsUI();
      }
    });

    const rotateToken = byId('settingsRotateTokenBtn');
    if (rotateToken) rotateToken.addEventListener('click', rotateHubToken);
    const rotateRunner = byId('settingsRotateRunnerBtn');
    if (rotateRunner) rotateRunner.addEventListener('click', rotateRunnerToken);
    const signOutBtn = byId('signOutBtn');
    if (signOutBtn) signOutBtn.addEventListener('click', signOut);
  }

  function bindGlobal() {
    bindDialog();
    const tabs = qs('.tabs');
    if (tabs) {
      tabs.addEventListener('click', onTabsClick);
      tabs.addEventListener('keydown', onTabsKeydown);
    }
    const settingsNav = qs('.settings-nav');
    if (settingsNav) {
      settingsNav.addEventListener('click', onSettingsNavClick);
      settingsNav.addEventListener('keydown', onSettingsNavKeydown);
    }
    const retry = byId('bootRetry');
    if (retry) retry.addEventListener('click', boot);
    const updateCheck = byId('updateCheckBtn');
    if (updateCheck) updateCheck.addEventListener('click', () => checkForUpdates({ manual: true }));
    const updateDismiss = byId('updateDismiss');
    if (updateDismiss) updateDismiss.addEventListener('click', dismissUpdateBanner);

    document.addEventListener('click', async (event) => {
      const target = event.target;
      if (!target || !target.closest) return;

      const settingsButton = target.closest('[data-open-settings]');
      if (settingsButton) {
        event.preventDefault();
        openSettings(settingsButton.dataset.openSettings);
        return;
      }

      const copyButton = target.closest('[data-copy-target]');
      if (copyButton) {
        const source = byId(copyButton.dataset.copyTarget);
        const text = source ? (typeof source.value === 'string' ? source.value : source.textContent) : '';
        const ok = await copyText(text);
        if (ok) {
          const original = copyButton.textContent;
          copyButton.textContent = 'Copied';
          setTimeout(() => { if (copyButton.isConnected) copyButton.textContent = original; }, 1400);
          toast('Copied to clipboard.', 'success');
        } else {
          toast('Could not copy automatically. Select the text and copy it manually.', 'error');
        }
        return;
      }

      const revealButton = target.closest('[data-reveal-target]');
      if (revealButton) {
        const input = byId(revealButton.dataset.revealTarget);
        if (!input) return;
        const showing = input.type === 'text';
        input.type = showing ? 'password' : 'text';
        revealButton.textContent = showing ? 'Show' : 'Hide';
        revealButton.setAttribute('aria-pressed', showing ? 'false' : 'true');
      }
    });

    window.addEventListener('hashchange', syncTabFromHash);
    window.addEventListener('popstate', syncTabFromHash);
    window.addEventListener('online', () => { if (state.booted) pollHealth(); });
    window.addEventListener('offline', () => { if (state.booted) setConnection('offline'); });
    document.addEventListener('visibilitychange', onVisibilityChange);
  }

  function init() {
    bindGlobal();
    bindChat();
    bindApprovals();
    bindHome();
    bindAgents();
    bindAddons();
    bindSettings();
    boot();
  }

  document.addEventListener('DOMContentLoaded', init);
})();
