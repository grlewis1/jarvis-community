/* J.A.R.V.I.S. Community Edition — first-run setup wizard
   Runs entirely in the browser against the local hub. No external requests.
   Setup auth: X-Setup-Code header from ?code (loopback hubs also accept requests
   without it while unconfigured). */
(function () {
  'use strict';

  const STEPS = [
    { id: 'profile', label: 'Profile' },
    { id: 'provider', label: 'AI provider' },
    { id: 'voice', label: 'Voice', optional: true, skipLabel: 'Skip voice' },
    { id: 'home', label: 'Home Assistant', optional: true, skipLabel: 'Skip Home Assistant' },
    { id: 'agent', label: 'Agents', optional: true, skipLabel: 'Skip agents' },
    { id: 'addons', label: 'Add-ons' },
    { id: 'updates', label: 'Updates' },
    { id: 'review', label: 'Review' },
  ];
  const LAST = STEPS.length - 1;
  const CODE_KEY = 'jarvis.setupCode';
  const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
  const FALLBACK_PRESETS = [
    { id: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-chat', needsKey: true },
    { id: 'openai', label: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini', needsKey: true },
    { id: 'openrouter', label: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', model: '', needsKey: true },
    { id: 'groq', label: 'Groq', baseUrl: 'https://api.groq.com/openai/v1', model: '', needsKey: true },
    { id: 'ollama', label: 'Ollama (local)', baseUrl: 'http://127.0.0.1:11434/v1', model: '', needsKey: false },
    { id: 'lmstudio', label: 'LM Studio (local)', baseUrl: 'http://127.0.0.1:1234/v1', model: '', needsKey: false },
    { id: 'custom', label: 'Custom OpenAI-compatible endpoint', baseUrl: '', model: '', needsKey: false },
  ];

  const setup = {
    code: '',
    state: null,
    presets: [],
    data: null,
    step: 0,
    visited: new Set([0]),
    tests: { provider: null, voice: null, home: null },
    lanTouched: false,
    remoteKeep: false,
    submitting: false,
    complete: null,
    stepFields: [],
  };

  const byId = (id) => document.getElementById(id);
  const qs = (selector, root = document) => root.querySelector(selector);
  const qsa = (selector, root = document) => Array.from(root.querySelectorAll(selector));
  const reduceMotion = () => {
    try { return window.matchMedia('(prefers-reduced-motion: reduce)').matches; } catch { return false; }
  };

  class SetupError extends Error {
    constructor(status, message) {
      super(message);
      this.name = 'SetupError';
      this.status = status;
    }
  }

  /* ── Small utilities ─────────────────────────────────────────────────── */

  function append(node, children) {
    for (const child of children.flat(Infinity)) {
      if (child === null || child === undefined || child === false) continue;
      node.append(child instanceof Node ? child : document.createTextNode(String(child)));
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

  function toast(message, kind = 'info') {
    const host = byId('toasts');
    if (!host) return;
    const node = el('div', {
      class: 'toast' + (kind === 'error' ? ' toast--error' : kind === 'success' ? ' toast--success' : ''),
      role: 'status',
      text: String(message || ''),
    });
    host.append(node);
    while (host.children.length > 3) host.firstElementChild.remove();
    setTimeout(() => { try { node.remove(); } catch { /* ignore */ } }, kind === 'error' ? 6000 : 4200);
  }

  function setBusy(button, busy) {
    if (!button) return;
    button.classList.toggle('is-busy', Boolean(busy));
    button.disabled = Boolean(busy);
    if (busy) button.setAttribute('aria-busy', 'true');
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

  function readCode() {
    try {
      const fromUrl = (new URLSearchParams(location.search).get('code') || '').trim();
      if (fromUrl) return fromUrl;
    } catch { /* ignore */ }
    try { return (sessionStorage.getItem(CODE_KEY) || '').trim(); } catch { return ''; }
  }

  function persistCode(code) {
    try {
      if (code) sessionStorage.setItem(CODE_KEY, code);
      else sessionStorage.removeItem(CODE_KEY);
    } catch { /* storage may be unavailable */ }
  }

  function setUrlCode(code) {
    try {
      const url = new URL(location.href);
      if (code) url.searchParams.set('code', code);
      else url.searchParams.delete('code');
      history.replaceState(null, '', url.pathname + url.search + url.hash);
    } catch { /* ignore */ }
  }

  function providerSignature() {
    const checked = qs('input[name="providerPreset"]:checked', byId('presetList'));
    return [
      checked ? checked.value : '',
      byId('providerBaseUrl').value.trim(),
      byId('providerModel').value.trim(),
      byId('providerApiKey').value.trim(),
    ].join('\u0001');
  }

  function voiceSignature() {
    return ['voiceSttBaseUrl', 'voiceSttModel', 'voiceSttApiKey', 'voiceTtsBaseUrl', 'voiceTtsModel', 'voiceTtsVoice', 'voiceTtsApiKey']
      .map((id) => byId(id).value.trim())
      .join('\u0001');
  }

  function homeSignature() {
    return ['haUrl', 'haToken'].map((id) => byId(id).value.trim()).join('\u0001');
  }

  function getPreset(id) {
    return setup.presets.find((preset) => preset.id === id) || null;
  }

  /* ── QR rendering (qrcode-generator, MIT, vendored) ──────────────────── */

  function makeQrSvg(payload, altText) {
    const factory = window.qrcode;
    if (typeof factory !== 'function') throw new Error('QR library is not available');
    if (factory.stringToBytesFuncs && factory.stringToBytesFuncs['UTF-8']) {
      factory.stringToBytes = factory.stringToBytesFuncs['UTF-8'];
    }
    const qr = factory(0, 'M');
    qr.addData(payload, 'Byte');
    qr.make();
    return qr.createSvgTag({
      cellSize: 4,
      margin: 16,
      scalable: true,
      alt: { text: altText },
    });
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

  /* ── Networking ──────────────────────────────────────────────────────── */

  async function setupRequest(path, { method = 'GET', body } = {}) {
    const headers = { Accept: 'application/json' };
    if (setup.code) headers['X-Setup-Code'] = setup.code;
    const options = { method, headers, credentials: 'same-origin', cache: 'no-store' };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      options.body = JSON.stringify(body);
    }
    let res;
    try {
      res = await fetch(path, options);
    } catch {
      throw new SetupError(0, 'We could not reach the hub. Check that it is still running, then try again.');
    }
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    if (!res.ok) {
      throw new SetupError(res.status, (data && data.error) || `The hub returned an error (${res.status}).`);
    }
    return data;
  }

  async function fetchStatus() {
    let res;
    try {
      res = await fetch('/api/setup/status', {
        credentials: 'same-origin',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
      });
    } catch {
      throw new Error('We could not reach the hub. Make sure it is running, then try again.');
    }
    let data = null;
    try { data = await res.json(); } catch { data = null; }
    if (!res.ok) throw new Error((data && data.error) || `The hub returned an error (${res.status}).`);
    return data || {};
  }

  /* ── Views ───────────────────────────────────────────────────────────── */

  const VIEW_IDS = {
    loading: 'setupLoading',
    loadError: 'loadError',
    blocked: 'setupBlocked',
    gate: 'setupGate',
    wizard: 'setupWizard',
    done: 'setupDone',
  };

  function showOnly(name) {
    for (const [key, id] of Object.entries(VIEW_IDS)) {
      const node = byId(id);
      if (node) node.hidden = key !== name;
    }
  }

  function showLoadError(message) {
    showOnly('loadError');
    const text = byId('loadErrorText');
    if (text) text.textContent = message || 'We could not reach the hub. Make sure it is running, then try again.';
  }

  function showBlocked(message) {
    showOnly('blocked');
    const node = byId('blockedMessage');
    if (node && message) node.textContent = message;
    document.title = 'Already configured · J.A.R.V.I.S. Community Edition';
  }

  function showGate(message) {
    showOnly('gate');
    const input = byId('gateCodeInput');
    if (input) input.value = setup.code || '';
    const err = byId('gateError');
    if (err) {
      err.hidden = !message;
      err.textContent = message || '';
    }
    document.title = 'Setup code required · J.A.R.V.I.S. Community Edition';
    setTimeout(() => {
      try {
        if (!input) return;
        input.focus();
        if (input.value) input.select();
      } catch { /* ignore */ }
    }, 0);
  }

  /* ── Init / boot ─────────────────────────────────────────────────────── */

  function init() {
    setup.stepFields = STEPS.map((_, index) => document.querySelector(`.step[data-step="${index}"]`));
    bind();
    setup.code = readCode();
    setup.visited = new Set([0]);
    boot();
  }

  async function boot() {
    setup.code = readCode();
    showOnly('loading');
    try {
      const status = await fetchStatus();
      if (status && status.configured) {
        showBlocked();
        return;
      }
      await loadState();
    } catch (error) {
      showLoadError(error && error.message);
    }
  }

  async function loadState() {
    showOnly('loading');
    try {
      const state = await setupRequest('/api/setup/state');
      initData(state || {});
      hydrate();
      showOnly('wizard');
    } catch (error) {
      if (error && error.status === 403) {
        if (/already complete/i.test(error.message || '')) {
          showBlocked();
          return;
        }
        showGate(setup.code ? 'That setup code wasn’t accepted. Check the code from the installer or hub console and try again.' : '');
        return;
      }
      showLoadError(error && error.message);
    }
  }

  /* ── Data / hydration ────────────────────────────────────────────────── */

  function initData(state) {
    setup.state = state;
    setup.presets = Array.isArray(state.presets) && state.presets.length ? state.presets : FALLBACK_PRESETS.slice();
    const defaults = state.defaults || {};
    const profileDefaults = defaults.profile || {};
    const providerDefaults = defaults.provider || {};
    const addonDefaults = defaults.addons || {};
    const networkState = state.network || {};
    const networkDefaults = defaults.network || {};

    let presetId = providerDefaults.preset;
    if (!getPreset(presetId)) presetId = 'custom';
    if (!getPreset(presetId)) presetId = setup.presets[0]?.id || 'custom';

    const timezone = state.detectedTimezone || state.setup?.detectedTimezone || profileDefaults.timezone || 'UTC';
    const locale = state.detectedLocale || state.setup?.detectedLocale || profileDefaults.locale || 'en-GB';

    const addons = {
      mobile: addonDefaults.mobile !== false,
      watch: Boolean(addonDefaults.watch),
    };

    const hostWasLan = networkState.host === '0.0.0.0' || networkState.host === '::';
    let remoteOrigin = false;
    try {
      const host = location.hostname;
      remoteOrigin = Boolean(host) && !/^(localhost|127\.0\.0\.1|\[::1\]|::1)$/i.test(host);
    } catch { remoteOrigin = false; }
    setup.remoteKeep = hostWasLan || remoteOrigin;
    setup.lanTouched = false;
    const lanSelected = addons.mobile || addons.watch;
    const host = lanSelected || setup.remoteKeep ? '0.0.0.0' : '127.0.0.1';

    setup.data = {
      profile: {
        assistantName: profileDefaults.assistantName || 'Jarvis',
        userName: profileDefaults.userName || '',
        timezone,
        locale,
      },
      provider: {
        preset: presetId,
        baseUrl: String(providerDefaults.baseUrl || ''),
        model: String(providerDefaults.model || ''),
        apiKey: '',
      },
      voice: {
        enabled: Boolean(defaults.voice && defaults.voice.enabled),
        sttBaseUrl: '',
        sttApiKey: '',
        sttModel: '',
        ttsBaseUrl: '',
        ttsApiKey: '',
        ttsModel: '',
        ttsVoice: '',
      },
      homeAssistant: {
        enabled: Boolean(defaults.homeAssistant && defaults.homeAssistant.enabled),
        url: '',
        token: '',
        allowControl: Boolean(defaults.homeAssistant && defaults.homeAssistant.allowControl),
      },
      agent: { enabled: Boolean(defaults.agent && defaults.agent.enabled) },
      addons,
      updates: {
        enabled: !(defaults.updates && defaults.updates.enabled === false),
        repo: String((defaults.updates && defaults.updates.repo) || ''),
      },
      network: {
        host,
        port: Number(networkState.port || networkDefaults.port || 8099),
        publicUrl: String(networkDefaults.publicUrl || ''),
      },
    };
    setup.tests = { provider: null, voice: null, home: null };
    setup.step = 0;
    setup.visited = new Set([0]);
    setup.complete = null;
  }

  function hydrate() {
    const data = setup.data;
    const state = setup.state || {};

    // Profile
    byId('profileAssistantName').value = data.profile.assistantName || '';
    byId('profileUserName').value = data.profile.userName || '';
    byId('profileTimezone').value = data.profile.timezone || '';
    byId('profileLocale').value = data.profile.locale || '';
    for (const id of ['profileAssistantName', 'profileTimezone', 'profileLocale']) {
      byId(id).required = true;
      byId(id).setAttribute('aria-required', 'true');
    }

    // Provider
    buildPresetList();
    byId('providerBaseUrl').value = data.provider.baseUrl || '';
    byId('providerModel').value = data.provider.model || '';
    byId('providerApiKey').value = '';
    updateProviderUI();

    // Voice
    byId('voiceEnabled').checked = data.voice.enabled;
    byId('voiceSttBaseUrl').value = data.voice.sttBaseUrl;
    byId('voiceSttModel').value = data.voice.sttModel;
    byId('voiceSttApiKey').value = '';
    byId('voiceTtsBaseUrl').value = data.voice.ttsBaseUrl;
    byId('voiceTtsModel').value = data.voice.ttsModel;
    byId('voiceTtsVoice').value = data.voice.ttsVoice || '';
    byId('voiceTtsApiKey').value = '';
    clearResult(byId('voiceTestStatus'));
    updateVoiceUI();

    // Home Assistant
    byId('haEnabled').checked = data.homeAssistant.enabled;
    byId('haUrl').value = data.homeAssistant.url || '';
    byId('haToken').value = '';
    byId('haAllowControl').checked = data.homeAssistant.allowControl;
    clearResult(byId('haTestStatus'));
    updateHomeUI();

    // Agent runners
    byId('agentEnabled').checked = data.agent.enabled;

    // Add-ons + network
    byId('addonMobile').checked = data.addons.mobile;
    byId('addonWatch').checked = data.addons.watch;
    updateAddonPresence();
    byId('setupLanToggle').checked = data.network.host === '0.0.0.0';
    byId('setupPublicUrl').value = data.network.publicUrl || '';
    updateAddonsUI();
    updateNetworkUI();

    // Updates
    byId('updatesEnabled').checked = data.updates.enabled;
    byId('updatesRepo').value = data.updates.repo || '';
    updateUpdatesUI();

    // Presets + tests
    clearResult(byId('providerTestStatus'));

    // Review + step chrome
    renderStepper();
    setStep(0, { focus: false });

    const version = state.install && state.install.version;
    if (version) {
      byId('wizardEyebrow').textContent = `First-run setup · v${version}`;
    }
  }

  /* ── Provider controls ───────────────────────────────────────────────── */

  function buildPresetList() {
    const host = byId('presetList');
    host.replaceChildren();
    const current = setup.data.provider.preset;
    setup.presets.forEach((preset, index) => {
      const input = el('input', {
        type: 'radio',
        name: 'providerPreset',
        value: preset.id,
        id: `preset-option-${index}`,
      });
      input.checked = preset.id === current;
      const needsKey = Boolean(preset.needsKey);
      const badges = el('div', { class: 'preset-meta' });
      badges.append(el('span', { class: 'badge' + (needsKey ? ' badge--warn' : ' badge--ok'), text: needsKey ? 'API key needed' : 'No key needed' }));
      if (preset.baseUrl && /^https?:\/\/(127\.0\.0\.1|localhost)(:|\/|$)/i.test(preset.baseUrl)) {
        badges.append(el('span', { class: 'badge badge--optional', text: 'Local' }));
      }
      const body = el('span', { class: 'preset-body' },
        el('span', { class: 'preset-name' }, preset.label || preset.id),
        el('span', { class: 'preset-url', text: preset.baseUrl || 'Custom OpenAI-compatible endpoint' }),
        badges,
      );
      const label = el('label', { class: 'preset', for: input.id }, input, body);
      host.append(label);
    });
  }

  function selectedPreset() {
    const checked = qs('input[name="providerPreset"]:checked', byId('presetList'));
    return getPreset(checked ? checked.value : setup.data.provider.preset);
  }

  function updateProviderUI() {
    const preset = selectedPreset();
    const label = preset ? (preset.label || preset.id) : 'this provider';
    const needsKey = Boolean(preset && preset.needsKey);
    const keyTag = byId('providerKeyTag');
    const keyInput = byId('providerApiKey');
    const keyHint = byId('providerKeyHint');
    if (keyTag) keyTag.textContent = needsKey ? 'required' : 'optional';
    if (keyInput) {
      if (needsKey) {
        keyInput.required = true;
        keyInput.setAttribute('aria-required', 'true');
      } else {
        keyInput.required = false;
        keyInput.setAttribute('aria-required', 'false');
      }
    }
    if (keyHint) {
      keyHint.textContent = needsKey
        ? `${label} expects an API key. It is stored on the hub and never shown to this page again. Use a custom endpoint if your server does not need a key.`
        : 'Optional for this provider. Stored on the hub; local endpoints usually do not need a key.';
    }
    const baseInput = byId('providerBaseUrl');
    const modelInput = byId('providerModel');
    if (baseInput) { baseInput.required = true; baseInput.setAttribute('aria-required', 'true'); }
    if (modelInput) { modelInput.required = true; modelInput.setAttribute('aria-required', 'true'); }
  }

  function onPresetChange(event) {
    const target = event.target;
    if (!target || target.name !== 'providerPreset' || !target.value) return;
    const preset = getPreset(target.value);
    if (!preset) return;
    setup.data.provider.preset = preset.id;
    byId('providerBaseUrl').value = preset.baseUrl || '';
    byId('providerModel').value = preset.model || '';
    // Never carry an API key across provider presets.
    byId('providerApiKey').value = '';
    byId('providerApiKey').removeAttribute('aria-invalid');
    setup.tests.provider = null;
    clearResult(byId('providerTestStatus'));
    updateProviderUI();
  }

  function onProviderEdited() {
    setup.tests.provider = null;
    clearResult(byId('providerTestStatus'));
  }

  /* ── Voice controls ──────────────────────────────────────────────────── */

  function updateVoiceUI() {
    const enabled = byId('voiceEnabled').checked;
    byId('voiceFields').hidden = !enabled;
    for (const id of ['voiceSttBaseUrl', 'voiceSttModel', 'voiceTtsBaseUrl', 'voiceTtsModel']) {
      const input = byId(id);
      if (enabled) {
        input.required = true;
        input.setAttribute('aria-required', 'true');
      } else {
        input.required = false;
        input.setAttribute('aria-required', 'false');
      }
    }
  }

  function onVoiceEdited() {
    setup.tests.voice = null;
    clearResult(byId('voiceTestStatus'));
  }

  /* ── Home Assistant controls ─────────────────────────────────────────── */

  function updateHomeUI() {
    const enabled = byId('haEnabled').checked;
    byId('haFields').hidden = !enabled;
    const allow = byId('haAllowControl');
    allow.disabled = !enabled;
    if (!enabled) allow.checked = false;
    for (const id of ['haUrl', 'haToken']) {
      const input = byId(id);
      if (enabled) {
        input.required = true;
        input.setAttribute('aria-required', 'true');
      } else {
        input.required = false;
        input.setAttribute('aria-required', 'false');
      }
    }
  }

  function onHomeEdited() {
    setup.tests.home = null;
    clearResult(byId('haTestStatus'));
  }

  /* ── Add-on / network controls ───────────────────────────────────────── */

  function updateAddonPresence() {
    const install = (setup.state && setup.state.install) || {};
    const hasAndroid = Boolean(install.hasAndroid ?? install.addons?.android ?? install.addonsPresent);
    const hasWatch = Boolean(install.hasWatch ?? install.addons?.watch ?? install.addonsPresent);
    setup.presence = { android: hasAndroid, watch: hasWatch };
    for (const [id, present] of [['addonMobileState', hasAndroid], ['addonWatchState', hasWatch]]) {
      const badge = byId(id);
      if (!badge) continue;
      badge.textContent = present ? 'APK included' : 'APK not included';
      badge.className = 'badge ' + (present ? 'badge--ok' : 'badge--warn');
    }
  }

  function updateAddonsUI() {
    const presence = setup.presence || { android: false, watch: false };
    const missing = [];
    if (byId('addonMobile').checked && !presence.android) missing.push('Android');
    if (byId('addonWatch').checked && !presence.watch) missing.push('Wear OS');
    const hint = byId('addonPresenceHint');
    if (hint) {
      hint.textContent = missing.length
        ? `No APK package was detected for: ${missing.join(', ')}. Your selection is saved, but downloads will stay unavailable until the package is present in this install.`
        : 'APK download links appear in the app only when the package is present in this install.';
    }
  }

  function detectedLanUrls() {
    const source = (setup.state && setup.state.network) || {};
    const list = [];
    for (const url of [...(Array.isArray(source.lanUrls) ? source.lanUrls : []), ...(Array.isArray(source.activeLanUrls) ? source.activeLanUrls : [])]) {
      if (typeof url === 'string' && url && !list.includes(url)) list.push(url);
    }
    return list;
  }

  function updateNetworkUI() {
    if (!setup.state) return;
    const data = setup.data;
    const source = setup.state.network || {};
    const port = Number(source.port || data.network.port || 8099);
    const localUrl = source.localUrl || `http://127.0.0.1:${port}`;
    const lanOn = byId('setupLanToggle').checked;
    const lanUrls = detectedLanUrls();

    byId('setupPortBadge').textContent = `Port ${port}`;

    const suggestions = byId('setupLanSuggestions');
    suggestions.replaceChildren();
    if (lanOn && lanUrls.length) {
      suggestions.hidden = false;
      suggestions.append(el('span', { text: 'Detected on this network:' }));
      for (const url of lanUrls) {
        suggestions.append(el('button', {
          type: 'button',
          class: 'btn btn-ghost btn-sm',
          'data-use-url': url,
          title: 'Use this address as the hub address',
          text: url,
        }));
      }
    } else {
      suggestions.hidden = true;
    }
    byId('setupUseDetectedBtn').hidden = !(lanOn && lanUrls.length);

    const info = byId('setupNetworkInfo');
    if (lanOn) {
      info.textContent = `Allow network access is on: the hub will listen on all network interfaces (0.0.0.0), port ${port}. Local address: ${localUrl}.` +
        (lanUrls.length ? ` Detected LAN address${lanUrls.length === 1 ? '' : 'es'}: ${lanUrls.join(', ')}.` : ' No LAN address has been detected yet.');
    } else {
      info.textContent = `Allow network access is off: the hub will listen only on this computer (${localUrl}). Other devices will not be able to reach it.`;
    }

    const selected = byId('addonMobile').checked || byId('addonWatch').checked;
    const publicUrl = byId('setupPublicUrl').value.trim();
    const warning = byId('setupNetworkWarning');
    if (selected && !lanOn && !publicUrl) {
      warning.hidden = false;
      warning.textContent = 'Add-ons are selected but network access is off. Phones and watches on other devices will not be able to reach this hub unless you turn on network access or set a hub address. You can still continue and change this later in Settings → Network.';
    } else {
      warning.hidden = true;
      warning.textContent = '';
    }
  }

  function onAddonChange(event) {
    const mobile = byId('addonMobile');
    const watch = byId('addonWatch');
    if (event.target === watch && watch.checked) mobile.checked = true;
    if (event.target === mobile && !mobile.checked && watch.checked) watch.checked = false;
    if (!setup.lanTouched) {
      const selected = mobile.checked || watch.checked;
      byId('setupLanToggle').checked = selected || setup.remoteKeep;
    }
    updateAddonsUI();
    updateNetworkUI();
  }

  function onLanChange() {
    setup.lanTouched = true;
    updateNetworkUI();
  }

  function useLanUrl(url) {
    if (!url) return;
    byId('setupPublicUrl').value = url;
    byId('setupPublicUrl').removeAttribute('aria-invalid');
    updateNetworkUI();
    toast('Hub address filled in from a detected network address.', 'info');
  }

  /* ── Updates controls ────────────────────────────────────────────────── */

  function updateUpdatesUI() {
    const enabled = byId('updatesEnabled').checked;
    const repoInput = byId('updatesRepo');
    const repo = repoInput.value.trim();
    const warn = byId('updatesWarn');
    let warning = '';
    if (enabled && !repo) {
      warning = 'No repository set yet. You can finish setup, but “Check for updates” will explain that the update channel is not configured until you add one in Settings → Updates.';
    } else if (repo && !REPO_RE.test(repo)) {
      warning = 'The repository should look like owner/repo. Use only letters, numbers, dots, dashes and underscores.';
    }
    if (warning) {
      warn.hidden = false;
      warn.textContent = warning;
    } else {
      warn.hidden = true;
      warn.textContent = '';
    }
  }

  /* ── Sync DOM → data ─────────────────────────────────────────────────── */

  function syncFromForms() {
    const data = setup.data;
    if (!data) return;
    data.profile.assistantName = byId('profileAssistantName').value.trim();
    data.profile.userName = byId('profileUserName').value.trim();
    data.profile.timezone = byId('profileTimezone').value.trim();
    data.profile.locale = byId('profileLocale').value.trim();

    const checkedPreset = qs('input[name="providerPreset"]:checked', byId('presetList'));
    if (checkedPreset) data.provider.preset = checkedPreset.value;
    data.provider.baseUrl = byId('providerBaseUrl').value.trim();
    data.provider.model = byId('providerModel').value.trim();
    data.provider.apiKey = byId('providerApiKey').value.trim();

    data.voice.enabled = byId('voiceEnabled').checked;
    data.voice.sttBaseUrl = byId('voiceSttBaseUrl').value.trim();
    data.voice.sttModel = byId('voiceSttModel').value.trim();
    data.voice.sttApiKey = byId('voiceSttApiKey').value.trim();
    data.voice.ttsBaseUrl = byId('voiceTtsBaseUrl').value.trim();
    data.voice.ttsModel = byId('voiceTtsModel').value.trim();
    data.voice.ttsVoice = byId('voiceTtsVoice').value.trim();
    data.voice.ttsApiKey = byId('voiceTtsApiKey').value.trim();

    data.homeAssistant.enabled = byId('haEnabled').checked;
    data.homeAssistant.url = byId('haUrl').value.trim();
    data.homeAssistant.token = byId('haToken').value.trim();
    data.homeAssistant.allowControl = data.homeAssistant.enabled && byId('haAllowControl').checked;

    data.agent.enabled = byId('agentEnabled').checked;
    data.addons.mobile = byId('addonMobile').checked;
    data.addons.watch = byId('addonWatch').checked;

    data.updates.enabled = byId('updatesEnabled').checked;
    data.updates.repo = byId('updatesRepo').value.trim();

    data.network.host = byId('setupLanToggle').checked ? '0.0.0.0' : '127.0.0.1';
    data.network.port = Number(setup.state?.network?.port || data.network.port || 8099);
    data.network.publicUrl = byId('setupPublicUrl').value.trim();
  }

  /* ── Validation ──────────────────────────────────────────────────────── */

  function providerErrors() {
    const data = setup.data;
    const preset = getPreset(data.provider.preset);
    const errors = [];
    if (!preset) errors.push({ input: null, message: 'Choose an AI provider preset.' });
    if (!data.provider.baseUrl) {
      errors.push({ input: byId('providerBaseUrl'), message: 'Enter the AI provider base URL.' });
    } else if (!isHttpUrl(data.provider.baseUrl)) {
      errors.push({ input: byId('providerBaseUrl'), message: 'The AI provider base URL must start with http:// or https://.' });
    }
    if (!data.provider.model) {
      errors.push({ input: byId('providerModel'), message: 'Enter the model name.' });
    }
    if (preset && preset.needsKey && !data.provider.apiKey) {
      errors.push({ input: byId('providerApiKey'), message: `Enter an API key for ${preset.label || preset.id}, or choose a custom or local provider.` });
    }
    return errors;
  }

  function voiceErrors() {
    const voice = setup.data.voice;
    if (!voice.enabled) return [];
    const errors = [];
    if (!voice.sttBaseUrl) errors.push({ input: byId('voiceSttBaseUrl'), message: 'Enter the speech-to-text base URL, or turn voice off.' });
    else if (!isHttpUrl(voice.sttBaseUrl)) errors.push({ input: byId('voiceSttBaseUrl'), message: 'The speech-to-text base URL must start with http:// or https://.' });
    if (!voice.sttModel) errors.push({ input: byId('voiceSttModel'), message: 'Enter the speech-to-text model name.' });
    if (!voice.ttsBaseUrl) errors.push({ input: byId('voiceTtsBaseUrl'), message: 'Enter the text-to-speech base URL, or turn voice off.' });
    else if (!isHttpUrl(voice.ttsBaseUrl)) errors.push({ input: byId('voiceTtsBaseUrl'), message: 'The text-to-speech base URL must start with http:// or https://.' });
    if (!voice.ttsModel) errors.push({ input: byId('voiceTtsModel'), message: 'Enter the text-to-speech model name.' });
    return errors;
  }

  function homeErrors() {
    const ha = setup.data.homeAssistant;
    if (!ha.enabled) return [];
    const errors = [];
    if (!ha.url) errors.push({ input: byId('haUrl'), message: 'Enter your Home Assistant URL, or turn Home Assistant off.' });
    else if (!isHttpUrl(ha.url)) errors.push({ input: byId('haUrl'), message: 'The Home Assistant URL must start with http:// or https://.' });
    if (!ha.token) errors.push({ input: byId('haToken'), message: 'Enter a Home Assistant long-lived access token.' });
    return errors;
  }

  function collectStepErrors(index) {
    syncFromForms();
    const data = setup.data;
    if (index === 0) {
      const errors = [];
      if (!data.profile.assistantName) errors.push({ input: byId('profileAssistantName'), message: 'Give your assistant a name.' });
      if (!data.profile.timezone) errors.push({ input: byId('profileTimezone'), message: 'Enter a timezone.' });
      else if (!isValidTimezone(data.profile.timezone)) errors.push({ input: byId('profileTimezone'), message: 'That timezone was not recognised. Use an IANA name such as Europe/London.' });
      if (!data.profile.locale) errors.push({ input: byId('profileLocale'), message: 'Enter a locale, such as en-GB.' });
      return errors;
    }
    if (index === 1) return providerErrors();
    if (index === 2) return voiceErrors();
    if (index === 3) return homeErrors();
    if (index === 4) return [];
    if (index === 5) {
      if (data.network.publicUrl && !isHttpUrl(data.network.publicUrl)) {
        return [{ input: byId('setupPublicUrl'), message: 'The hub address must start with http:// or https://.' }];
      }
      return [];
    }
    if (index === 6) {
      if (data.updates.repo && !REPO_RE.test(data.updates.repo)) {
        return [{ input: byId('updatesRepo'), message: 'The update repository must look like owner/repo.' }];
      }
      return [];
    }
    return [];
  }

  function clearStepFeedback(fieldset) {
    if (!fieldset) return;
    for (const node of qsa('[aria-invalid="true"]', fieldset)) node.removeAttribute('aria-invalid');
    const alertNode = qs('[data-step-alert]', fieldset);
    if (alertNode) {
      alertNode.hidden = true;
      alertNode.textContent = '';
    }
  }

  function validationFail(fieldset, errors) {
    if (!fieldset || !errors.length) return;
    for (const { input } of errors) {
      if (input) input.setAttribute('aria-invalid', 'true');
    }
    const alertNode = qs('[data-step-alert]', fieldset);
    if (alertNode) {
      alertNode.hidden = false;
      alertNode.textContent = errors.map((entry) => entry.message).join(' ');
    }
    if (!fieldset.hidden && errors[0].input) {
      try { errors[0].input.focus({ preventScroll: false }); } catch { /* ignore */ }
    }
  }

  function validateStep(index, { silent = false } = {}) {
    syncFromForms();
    const fieldset = setup.stepFields[index];
    if (!fieldset) return true;
    clearStepFeedback(fieldset);
    const errors = collectStepErrors(index);
    if (!errors.length) return true;
    if (!silent) validationFail(fieldset, errors);
    return false;
  }

  /* ── Tests ───────────────────────────────────────────────────────────── */

  async function testProvider() {
    const button = byId('providerTestBtn');
    const fieldset = setup.stepFields[1];
    const statusNode = byId('providerTestStatus');
    const errors = collectStepErrors(1);
    if (errors.length) {
      validationFail(fieldset, errors);
      return;
    }
    clearStepFeedback(fieldset);
    clearResult(statusNode);
    const signature = providerSignature();
    setBusy(button, true);
    try {
      const data = setup.data.provider;
      const res = await setupRequest('/api/setup/test-provider', {
        method: 'POST',
        body: { baseUrl: data.baseUrl, apiKey: data.apiKey, model: data.model },
      });
      if (signature !== providerSignature()) return;
      const model = (res && res.model) || data.model;
      const latency = res && Number.isFinite(Number(res.latencyMs)) ? ` in ${Number(res.latencyMs)} ms` : '';
      setup.tests.provider = { ok: true, latencyMs: res && res.latencyMs, model };
      setResult(statusNode, 'ok', `Connected — ${model} answered${latency}.`);
    } catch (error) {
      if (signature !== providerSignature()) return;
      setup.tests.provider = { ok: false, error: error.message || 'The test failed.' };
      setResult(statusNode, 'error', error.message || 'The test failed.');
    } finally {
      setBusy(button, false);
    }
  }

  async function testVoice() {
    const button = byId('voiceTestBtn');
    const fieldset = setup.stepFields[2];
    const statusNode = byId('voiceTestStatus');
    const errors = collectStepErrors(2);
    if (errors.length) {
      validationFail(fieldset, errors);
      return;
    }
    clearStepFeedback(fieldset);
    clearResult(statusNode);
    const data = setup.data.voice;
    const signature = voiceSignature();
    setBusy(button, true);
    try {
      const res = await setupRequest('/api/setup/test-voice', {
        method: 'POST',
        body: {
          sttBaseUrl: data.sttBaseUrl,
          sttApiKey: data.sttApiKey,
          sttModel: data.sttModel,
          ttsBaseUrl: data.ttsBaseUrl,
          ttsApiKey: data.ttsApiKey,
          ttsModel: data.ttsModel,
          ttsVoice: data.ttsVoice,
        },
      });
      if (signature !== voiceSignature()) return;
      const stt = Boolean(res && res.stt);
      const tts = Boolean(res && res.tts);
      const notes = Array.isArray(res && res.notes) ? res.notes.filter(Boolean).map(String) : [];
      const kind = stt && tts ? 'ok' : 'warn';
      setup.tests.voice = { ok: Boolean(stt && tts), stt, tts, notes };
      setResult(
        statusNode,
        kind,
        `Speech-to-text: ${stt ? 'ready' : 'not available'} · Text-to-speech: ${tts ? 'ready' : 'not available'}.` +
          (notes.length ? ` ${notes.join(' ')}` : ''),
      );
    } catch (error) {
      setup.tests.voice = { ok: false, error: error.message || 'The voice test failed.' };
      setResult(statusNode, 'error', error.message || 'The voice test failed.');
    } finally {
      setBusy(button, false);
    }
  }

  async function testHome() {
    const button = byId('haTestBtn');
    const fieldset = setup.stepFields[3];
    const statusNode = byId('haTestStatus');
    const errors = collectStepErrors(3);
    if (errors.length) {
      validationFail(fieldset, errors);
      return;
    }
    clearStepFeedback(fieldset);
    clearResult(statusNode);
    const data = setup.data.homeAssistant;
    const signature = homeSignature();
    setBusy(button, true);
    try {
      const res = await setupRequest('/api/setup/test-home', {
        method: 'POST',
        body: { url: data.url, token: data.token },
      });
      if (signature !== homeSignature()) return;
      const message = (res && res.message) || 'Connected to Home Assistant.';
      const count = res && Number.isFinite(Number(res.entities)) ? ` · ${Number(res.entities)} entities found` : '';
      setup.tests.home = { ok: true, message, entities: res && res.entities };
      setResult(statusNode, 'ok', `${message}${count}.`);
    } catch (error) {
      setup.tests.home = { ok: false, error: error.message || 'The test failed.' };
      setResult(statusNode, 'error', error.message || 'The test failed.');
    } finally {
      setBusy(button, false);
    }
  }

  /* ── Stepper / step navigation ───────────────────────────────────────── */

  function renderStepper() {
    const list = byId('stepperList');
    list.replaceChildren();
    STEPS.forEach((step, index) => {
      const button = el('button', { type: 'button', 'data-step': String(index) },
        el('span', { class: 'step-index', text: String(index + 1), 'aria-hidden': 'true' }),
        el('span', { class: 'step-label', text: step.label }),
      );
      button.setAttribute('aria-label', `Step ${index + 1}: ${step.label}`);
      list.append(el('li', {}, button));
    });
    updateStepper();
  }

  function updateStepper() {
    for (const button of qsa('button[data-step]', byId('stepperList'))) {
      const index = Number(button.dataset.step);
      const visited = setup.visited.has(index);
      button.disabled = !visited;
      if (index === setup.step) button.setAttribute('aria-current', 'step');
      else button.removeAttribute('aria-current');
      button.classList.toggle('is-done', visited && index !== setup.step);
    }
  }

  function refreshConditionalUI() {
    if (!setup.data) return;
    updateProviderUI();
    updateVoiceUI();
    updateHomeUI();
    updateAddonsUI();
    updateNetworkUI();
    updateUpdatesUI();
  }

  function setStep(index, { focus = true } = {}) {
    const target = Math.max(0, Math.min(LAST, Number(index) || 0));
    setup.step = target;
    setup.visited.add(target);
    STEPS.forEach((_, stepIndex) => {
      const fieldset = setup.stepFields[stepIndex];
      if (fieldset) fieldset.hidden = stepIndex !== target;
    });
    updateStepper();
    const counter = byId('stepCounter');
    if (counter) counter.textContent = `Step ${target + 1} of ${STEPS.length}`;
    const progress = byId('progressBar');
    if (progress) {
      progress.setAttribute('aria-valuenow', String(target + 1));
      progress.setAttribute('aria-valuemax', String(STEPS.length));
    }
    const fill = byId('progressFill');
    if (fill) fill.style.width = `${((target + 1) / STEPS.length) * 100}%`;

    const step = STEPS[target];
    const nextLabel = target === LAST ? 'Finish setup' : 'Continue';
    byId('nextLabel').textContent = nextLabel;
    byId('nextBtn').setAttribute('aria-label', target === LAST ? 'Finish setup' : `Continue to ${STEPS[target + 1].label}`);
    byId('backBtn').disabled = target === 0;
    const skip = byId('skipBtn');
    if (step.optional) {
      skip.hidden = false;
      skip.textContent = step.skipLabel || 'Skip for now';
    } else {
      skip.hidden = true;
    }

    refreshConditionalUI();
    if (target === LAST) renderReview();

    document.title = `${step.label} · Setup · J.A.R.V.I.S. Community Edition`;
    if (focus) {
      const heading = qs('h2', setup.stepFields[target]);
      requestAnimationFrame(() => {
        try { if (heading) heading.focus({ preventScroll: true }); } catch { /* ignore */ }
        try {
          byId('setupWizard').scrollIntoView({ behavior: reduceMotion() ? 'auto' : 'smooth', block: 'start' });
        } catch { /* ignore */ }
      });
    }
  }

  function onStepperClick(event) {
    const button = event.target.closest('button[data-step]');
    if (!button || button.disabled || setup.submitting) return;
    const target = Number(button.dataset.step);
    if (!Number.isInteger(target) || target === setup.step) return;
    if (target > setup.step && !validateStep(setup.step)) return;
    setup.visited.add(target);
    setStep(target);
  }

  function onBack() {
    if (setup.submitting || setup.step === 0) return;
    setStep(setup.step - 1);
  }

  function onSkip() {
    if (setup.submitting) return;
    const step = STEPS[setup.step];
    if (!step.optional) return;
    syncFromForms();
    if (step.id === 'voice') {
      setup.data.voice.enabled = false;
      byId('voiceEnabled').checked = false;
      setup.tests.voice = null;
      clearResult(byId('voiceTestStatus'));
      clearStepFeedback(setup.stepFields[2]);
      updateVoiceUI();
    } else if (step.id === 'home') {
      setup.data.homeAssistant.enabled = false;
      byId('haEnabled').checked = false;
      byId('haAllowControl').checked = false;
      setup.tests.home = null;
      clearResult(byId('haTestStatus'));
      clearStepFeedback(setup.stepFields[3]);
      updateHomeUI();
    } else if (step.id === 'agent') {
      setup.data.agent.enabled = false;
      byId('agentEnabled').checked = false;
    }
    const next = setup.step + 1;
    setup.visited.add(next);
    toast(`${step.label} skipped — you can enable it later in Settings.`, 'info');
    setStep(next);
  }

  async function onWizardSubmit(event) {
    event.preventDefault();
    if (setup.submitting) return;
    if (setup.step === LAST) {
      await finishSetup();
      return;
    }
    if (!validateStep(setup.step)) return;
    const next = setup.step + 1;
    setup.visited.add(next);
    setStep(next);
  }

  /* ── Review ──────────────────────────────────────────────────────────── */

  function reviewItem(title, facts, editStep) {
    const item = el('div', { class: 'review-item' });
    const head = el('div', { class: 'review-item-head' }, el('h3', { text: title }));
    if (editStep !== null && editStep !== undefined) {
      head.append(el('button', {
        type: 'button',
        class: 'btn btn-ghost btn-sm',
        'data-edit-step': String(editStep),
        text: 'Edit',
      }));
    }
    item.append(head);
    if (facts && facts.length) {
      const dl = el('dl', { class: 'review-facts' });
      for (const [label, value] of facts) {
        const row = el('div');
        row.append(el('dt', { text: label }));
        const dd = el('dd');
        append(dd, [value && value.nodeType ? value : String(value ?? '—')]);
        row.append(dd);
        dl.append(row);
      }
      item.append(dl);
    }
    return item;
  }

  function reviewTest(test, kind) {
    if (!test) return 'Not tested';
    if (kind === 'provider') {
      if (test.ok) return `Passed${test.model ? ` — ${test.model}` : ''}${Number.isFinite(Number(test.latencyMs)) ? ` in ${Number(test.latencyMs)} ms` : ''}`;
      return `Failed — ${test.error || 'unknown error'}`;
    }
    if (kind === 'voice') {
      if (test.error) return `Failed — ${test.error}`;
      return `Speech-to-text: ${test.stt ? 'ready' : 'not available'} · Text-to-speech: ${test.tts ? 'ready' : 'not available'}`;
    }
    if (kind === 'home') {
      if (test.ok) return `${test.message || 'Connected'}${Number.isFinite(Number(test.entities)) ? ` · ${Number(test.entities)} entities` : ''}`;
      return `Failed — ${test.error || 'unknown error'}`;
    }
    return test.ok ? 'Passed' : 'Failed';
  }

  function platformLabel(platform) {
    if (platform === 'win32') return 'Windows';
    if (platform === 'darwin') return 'macOS';
    if (platform === 'linux') return 'Linux';
    return platform || 'Unknown';
  }

  function renderReview() {
    syncFromForms();
    const data = setup.data;
    const install = setup.state?.install || {};
    const network = setup.state?.network || {};
    const list = byId('reviewList');
    list.replaceChildren();
    const items = [];
    const code = (text) => el('code', { text: String(text) });

    items.push(reviewItem('Profile', [
      ['Assistant name', data.profile.assistantName || '—'],
      ['Your name', data.profile.userName || 'Not set'],
      ['Timezone', data.profile.timezone || '—'],
      ['Locale', data.profile.locale || '—'],
    ], 0));

    const preset = getPreset(data.provider.preset);
    items.push(reviewItem('AI provider', [
      ['Preset', preset ? (preset.label || preset.id) : data.provider.preset],
      ['Base URL', code(data.provider.baseUrl || '—')],
      ['Model', data.provider.model || '—'],
      ['API key', data.provider.apiKey ? 'Provided (hidden)' : 'Not set'],
      ['Connection test', reviewTest(setup.tests.provider, 'provider')],
    ], 1));

    if (data.voice.enabled) {
      items.push(reviewItem('Voice', [
        ['Speech-to-text', `${data.voice.sttBaseUrl || '—'}${data.voice.sttModel ? ` · ${data.voice.sttModel}` : ''}`],
        ['Text-to-speech', `${data.voice.ttsBaseUrl || '—'}${data.voice.ttsModel ? ` · ${data.voice.ttsModel}` : ''}${data.voice.ttsVoice ? ` · ${data.voice.ttsVoice}` : ''}`],
        ['API keys', `STT ${data.voice.sttApiKey ? 'provided' : 'not set'} · TTS ${data.voice.ttsApiKey ? 'provided' : 'not set'}`],
        ['Voice test', reviewTest(setup.tests.voice, 'voice')],
      ], 2));
    } else {
      items.push(reviewItem('Voice', [['Status', 'Off (optional)']], 2));
    }

    if (data.homeAssistant.enabled) {
      items.push(reviewItem('Home Assistant', [
        ['URL', code(data.homeAssistant.url || '—')],
        ['Access token', data.homeAssistant.token ? 'Provided (hidden)' : 'Not set'],
        ['Control', data.homeAssistant.allowControl ? 'Direct control allowed' : 'Read-only'],
        ['Connection test', reviewTest(setup.tests.home, 'home')],
      ], 3));
    } else {
      items.push(reviewItem('Home Assistant', [['Status', 'Not connected (optional)']], 3));
    }

    items.push(reviewItem('Agent runners', [
      ['Status', data.agent.enabled ? 'Enabled — runner URL and token shown after setup' : 'Disabled (optional)'],
    ], 4));

    const presence = setup.presence || { android: false, watch: false };
    const addonFacts = [];
    if (data.addons.mobile) addonFacts.push(['Android app', presence.android ? 'Selected · APK included' : 'Selected · APK not included']);
    if (data.addons.watch) addonFacts.push(['Wear OS app', presence.watch ? 'Selected · APK included' : 'Selected · APK not included']);
    if (!addonFacts.length) addonFacts.push(['Add-ons', 'None selected']);
    items.push(reviewItem('Add-ons', addonFacts, 5));

    const lanOn = data.network.host === '0.0.0.0';
    const lanUrls = detectedLanUrls();
    const networkFacts = [
      ['Network access', lanOn ? 'Allowed — listens on all interfaces (0.0.0.0)' : 'Local only — listens on 127.0.0.1'],
      ['Hub address', data.network.publicUrl ? code(data.network.publicUrl) : 'Auto-detect'],
      ['Port', String(data.network.port || network.port || '—')],
    ];
    if (lanOn && lanUrls.length) networkFacts.push(['Detected LAN', lanUrls.join(', ')]);
    items.push(reviewItem('Network', networkFacts, 5));

    items.push(reviewItem('Updates', [
      ['Status', data.updates.enabled
        ? (data.updates.repo ? `Enabled — ${data.updates.repo}` : 'Enabled — no repository set (checks unavailable)')
        : 'Disabled'],
    ], 6));

    const mode = install.mode === 'server' ? 'Server install' : install.mode === 'pc' ? 'PC install' : (install.mode || '—');
    items.push(reviewItem('This hub', [
      ['Version', install.version ? `v${install.version}` : '—'],
      ['Platform', platformLabel(install.platform)],
      ['Mode', mode],
    ], null));

    for (const item of items) list.append(item);

    const finishError = byId('finishError');
    finishError.hidden = true;
    finishError.textContent = '';
  }

  /* ── Finish ──────────────────────────────────────────────────────────── */

  function buildPayload() {
    const data = setup.data;
    return {
      profile: { ...data.profile },
      provider: { ...data.provider },
      voice: { ...data.voice },
      homeAssistant: { ...data.homeAssistant },
      agent: { ...data.agent },
      addons: { ...data.addons },
      updates: { ...data.updates },
      network: { ...data.network },
    };
  }

  async function finishSetup() {
    if (setup.submitting) return;
    for (let index = 0; index < STEPS.length; index += 1) {
      if (!validateStep(index, { silent: true })) {
        setStep(index, { focus: false });
        validateStep(index);
        return;
      }
    }
    setup.submitting = true;
    const button = byId('nextBtn');
    setBusy(button, true);
    const finishError = byId('finishError');
    finishError.hidden = true;
    finishError.textContent = '';
    try {
      const res = await setupRequest('/api/setup/complete', { method: 'POST', body: buildPayload() });
      setup.complete = res || {};
      persistCode('');
      setUrlCode('');
      renderDone();
      showOnly('done');
      document.title = 'Setup complete · J.A.R.V.I.S. Community Edition';
      window.scrollTo({ top: 0, behavior: reduceMotion() ? 'auto' : 'smooth' });
      const heading = byId('doneTitle');
      heading.setAttribute('tabindex', '-1');
      try { heading.focus({ preventScroll: true }); } catch { /* ignore */ }
    } catch (error) {
      if (error && error.status === 403 && /already complete/i.test(error.message || '')) {
        showBlocked('Setup is already complete. Open the app and sign in with your access token.');
        return;
      }
      finishError.hidden = false;
      finishError.textContent = (error && error.message) || 'Setup could not be completed. Please try again.';
      if (error && error.status === 403) {
        finishError.textContent += ' Reload the setup link from the installer or hub console if this keeps happening.';
      }
      try { finishError.focus({ preventScroll: false }); } catch { /* ignore */ }
    } finally {
      setup.submitting = false;
      setBusy(button, false);
    }
  }

  function renderDone() {
    const res = setup.complete || {};
    const hubUrl = String(res.hubUrl || location.origin || '');
    const version = res.version || setup.state?.install?.version || '';
    const state = setup.state || {};
    byId('doneVersion').textContent = version ? `v${version}` : 'Ready';
    byId('doneHubUrl').value = hubUrl;
    byId('openAppBtn').href = hubUrl || '/';
    byId('doneToken').value = res.token || '';
    byId('doneRunnerToken').value = res.runnerToken || '';
    for (const id of ['doneToken', 'doneRunnerToken']) {
      const input = byId(id);
      input.type = 'password';
      const reveal = qs(`[data-reveal-target="${id}"]`);
      if (reveal) {
        reveal.textContent = 'Show';
        reveal.setAttribute('aria-pressed', 'false');
      }
    }

    const runnerBlock = byId('doneRunnerToken').closest('.credential-block');
    const runnerHint = byId('doneRunnerHint');
    if (res.runnerToken) {
      if (runnerBlock) runnerBlock.hidden = false;
      if (runnerHint) {
        runnerHint.textContent = setup.data.agent.enabled
          ? 'Agent runners use this token with the hub’s /api/agent/tasks endpoint. You can also find it in Settings → Agents.'
          : 'Agent runners are disabled, so this token is not active yet. Enable agents in Settings → Agents to use it.';
      }
    } else if (runnerBlock) {
      runnerBlock.hidden = true;
    }

    const addonHost = byId('doneAddons');
    addonHost.replaceChildren();
    const addons = res.addons || {};
    if (addons.androidUrl) addonHost.append(el('a', { class: 'btn btn-secondary btn-sm', href: addons.androidUrl, text: 'Download Android APK' }));
    if (addons.watchUrl) addonHost.append(el('a', { class: 'btn btn-secondary btn-sm', href: addons.watchUrl, text: 'Download Wear OS APK' }));
    if (addons.page) addonHost.append(el('a', { class: 'btn btn-ghost btn-sm', href: addons.page, text: 'Open add-ons page' }));
    if (!addonHost.children.length) {
      addonHost.append(el('p', { class: 'hint', text: 'No companion app packages were detected in this install. You can add them later; the Add-ons tab will explain what is available.' }));
    }

    const frame = byId('doneQrFrame');
    const hint = byId('doneQrHint');
    let loopback = true;
    try {
      const hostname = new URL(hubUrl).hostname;
      loopback = hostname === 'localhost' || hostname === '127.0.0.1' || hostname === '::1' || hostname === '[::1]';
    } catch { loopback = true; }
    if (loopback) {
      if (frame) frame.hidden = true;
      if (hint) hint.textContent = 'This hub address only works on this computer, so there is nothing for a phone to scan. Turn on network access in Settings → Network to reach it from other devices.';
    } else {
      const ok = renderQr(byId('doneQr'), hubUrl, `QR code for ${hubUrl}`);
      if (frame) frame.hidden = !ok;
      if (hint) hint.textContent = ok ? 'Scan to open this hub on a device on the same network. Sign in there with your access token.' : 'The QR code could not be generated. Copy the hub address instead.';
    }

    const sessionNote = qs('#setupDone .credential-block .hint');
    if (sessionNote && hubUrl) {
      const sameOrigin = (() => { try { return new URL(hubUrl).origin === location.origin; } catch { return false; } })();
      if (!sameOrigin) sessionNote.textContent = 'This hub address differs from the one you used for setup. Your browser session is for the old address; sign in at the new address with your access token.';
    }
  }

  /* ── Gate / events ───────────────────────────────────────────────────── */

  async function onGateSubmit(event) {
    event.preventDefault();
    const input = byId('gateCodeInput');
    const err = byId('gateError');
    const button = byId('gateSubmitBtn');
    const code = input.value.trim();
    if (!code) {
      err.hidden = false;
      err.textContent = 'Enter the setup code from the installer or hub console.';
      input.focus();
      return;
    }
    setup.code = code;
    persistCode(code);
    setUrlCode(code);
    err.hidden = true;
    err.textContent = '';
    setBusy(button, true);
    try {
      await loadState();
    } finally {
      setBusy(button, false);
    }
  }

  /* ── Event wiring ────────────────────────────────────────────────────── */

  function onAnyEdit(event) {
    const target = event.target;
    if (!target || !target.closest) return;
    if (target.getAttribute && target.getAttribute('aria-invalid') === 'true') target.removeAttribute('aria-invalid');
    const stepEl = target.closest('.step');
    if (stepEl) {
      const alertNode = qs('[data-step-alert]', stepEl);
      if (alertNode) {
        alertNode.hidden = true;
        alertNode.textContent = '';
      }
    }
  }

  function bind() {
    byId('retryLoadBtn').addEventListener('click', boot);
    byId('gateForm').addEventListener('submit', onGateSubmit);
    byId('wizardForm').addEventListener('submit', onWizardSubmit);
    byId('wizardForm').addEventListener('input', onAnyEdit);
    byId('wizardForm').addEventListener('change', onAnyEdit);
    byId('backBtn').addEventListener('click', onBack);
    byId('skipBtn').addEventListener('click', onSkip);
    byId('stepperList').addEventListener('click', onStepperClick);
    byId('presetList').addEventListener('change', onPresetChange);

    // Provider test invalidation
    for (const id of ['providerBaseUrl', 'providerModel', 'providerApiKey']) {
      byId(id).addEventListener('input', onProviderEdited);
    }
    byId('providerTestBtn').addEventListener('click', testProvider);

    // Voice
    byId('voiceEnabled').addEventListener('change', () => {
      onVoiceEdited();
      updateVoiceUI();
    });
    for (const id of ['voiceSttBaseUrl', 'voiceSttModel', 'voiceSttApiKey', 'voiceTtsBaseUrl', 'voiceTtsModel', 'voiceTtsVoice', 'voiceTtsApiKey']) {
      byId(id).addEventListener('input', onVoiceEdited);
    }
    byId('voiceTestBtn').addEventListener('click', testVoice);

    // Home Assistant
    byId('haEnabled').addEventListener('change', () => {
      onHomeEdited();
      updateHomeUI();
    });
    byId('haAllowControl').addEventListener('change', onHomeEdited);
    for (const id of ['haUrl', 'haToken']) {
      byId(id).addEventListener('input', onHomeEdited);
    }
    byId('haTestBtn').addEventListener('click', testHome);

    // Add-ons and network
    byId('addonMobile').addEventListener('change', onAddonChange);
    byId('addonWatch').addEventListener('change', onAddonChange);
    byId('setupLanToggle').addEventListener('change', onLanChange);
    byId('setupPublicUrl').addEventListener('input', () => {
      byId('setupPublicUrl').removeAttribute('aria-invalid');
      updateNetworkUI();
    });
    byId('setupLanSuggestions').addEventListener('click', (event) => {
      const button = event.target.closest('[data-use-url]');
      if (button) useLanUrl(button.dataset.useUrl);
    });
    byId('setupUseDetectedBtn').addEventListener('click', () => {
      const urls = detectedLanUrls();
      if (urls.length) useLanUrl(urls[0]);
    });

    // Updates
    byId('updatesEnabled').addEventListener('change', updateUpdatesUI);
    byId('updatesRepo').addEventListener('input', updateUpdatesUI);

    // Review edit
    byId('reviewList').addEventListener('click', (event) => {
      const button = event.target.closest('[data-edit-step]');
      if (!button || setup.submitting) return;
      const target = Number(button.dataset.editStep);
      if (Number.isInteger(target)) setStep(target);
    });

    // Copy + reveal buttons (finished screen and inline secrets)
    document.addEventListener('click', async (event) => {
      const target = event.target;
      if (!target || !target.closest) return;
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
  }

  document.addEventListener('DOMContentLoaded', init);
})();
