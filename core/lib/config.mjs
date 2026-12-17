import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import {
  VERSION, ensureDir, isWindows, lanAddresses, randomToken, readJson, shortCode,
  trimSlash, writeFilePrivate, writeJsonPrivate,
} from './util.mjs';

export const CONFIG_SCHEMA = 1;

export const PRESETS = [
  { id: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-chat', needsKey: true },
  { id: 'openai', label: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini', needsKey: true },
  { id: 'openrouter', label: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1', model: '', needsKey: true },
  { id: 'groq', label: 'Groq', baseUrl: 'https://api.groq.com/openai/v1', model: '', needsKey: true },
  { id: 'ollama', label: 'Ollama (local)', baseUrl: 'http://127.0.0.1:11434/v1', model: '', needsKey: false },
  { id: 'lmstudio', label: 'LM Studio (local)', baseUrl: 'http://127.0.0.1:1234/v1', model: '', needsKey: false },
  { id: 'custom', label: 'Custom OpenAI-compatible endpoint', baseUrl: '', model: '', needsKey: false },
];

export const DEFAULT_PROFILE = () => {
  let timezone = 'UTC';
  try {
    timezone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    timezone = 'UTC';
  }
  return {
    assistantName: 'Jarvis',
    userName: '',
    timezone,
    locale: 'en-GB',
  };
};

export function blankConfig(runtime) {
  return {
    schemaVersion: CONFIG_SCHEMA,
    app: 'jarvis-community',
    version: VERSION,
    configured: false,
    setupCompletedAt: null,
    createdAt: new Date().toISOString(),
    profile: DEFAULT_PROFILE(),
    provider: { preset: 'custom', baseUrl: '', apiKey: '', model: '' },
    voice: {
      enabled: false,
      stt: { baseUrl: '', apiKey: '', model: '' },
      tts: { baseUrl: '', apiKey: '', model: '', voice: '', format: 'wav' },
    },
    homeAssistant: { enabled: false, url: '', token: '', allowControl: false },
    agent: { enabled: false },
    addons: { mobile: false, watch: false },
    updates: { enabled: true, repo: runtime.defaults?.updateRepo || process.env.JARVIS_UPDATE_REPO || '' },
    network: { host: runtime.host, port: runtime.port, publicUrl: '' },
    token: '',
    runnerToken: '',
  };
}

export function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--data') args.data = argv[++i];
    else if (arg === '--port') args.port = argv[++i];
    else if (arg === '--host') args.host = argv[++i];
    else if (arg === '--install-dir') args.installDir = argv[++i];
    else if (arg === '--no-open') args.noOpen = true;
    else if (arg === '--help' || arg === '-h') args.help = true;
  }
  return args;
}

export function resolveRuntime(argv = [], env = process.env) {
  const args = parseArgs(argv);
  const coreDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  const installDir = path.resolve(args.installDir || env.JARVIS_INSTALL_DIR || path.dirname(coreDir));
  const dataDir = path.resolve(args.data || env.JARVIS_DATA_DIR || path.join(installDir, 'data'));
  const host = String(args.host || env.JARVIS_HOST || '127.0.0.1');
  const port = Number(args.port || env.JARVIS_PORT || 8099);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid port');
  ensureDir(coreDir);
  ensureDir(dataDir);
  try {
    fs.chmodSync(dataDir, 0o700);
  } catch {
    // best effort
  }
  const buildDefaults = readJson(path.join(coreDir, 'defaults.json'), {});
  return {
    args,
    coreDir,
    installDir,
    dataDir,
    publicDir: path.join(coreDir, 'public'),
    addonsDirs: [path.join(installDir, 'addons'), path.join(dataDir, 'addons')],
    host,
    port,
    version: VERSION,
    platform: process.platform,
    modeFile: path.join(installDir, 'install-mode.txt'),
    defaults: buildDefaults && typeof buildDefaults === 'object' ? buildDefaults : {},
  };
}

export function configPath(runtime) {
  return path.join(runtime.dataDir, 'config.json');
}

export function setupCodePath(runtime) {
  return path.join(runtime.dataDir, 'setup-code.txt');
}

export function readOrCreateSetupCode(runtime) {
  const file = setupCodePath(runtime);
  try {
    const existing = fs.readFileSync(file, 'utf8').trim();
    if (existing.length >= 8) return existing;
  } catch {
    // create below
  }
  const code = shortCode(12);
  writeFilePrivate(file, code + '\n');
  return code;
}

export function loadState(runtime) {
  const file = configPath(runtime);
  let saved = null;
  try {
    saved = JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    saved = null;
  }
  const base = blankConfig(runtime);
  let config;
  if (saved && typeof saved === 'object') {
    config = {
      ...base,
      ...saved,
      profile: { ...base.profile, ...(saved.profile || {}) },
      provider: { ...base.provider, ...(saved.provider || {}) },
      voice: {
        ...base.voice,
        ...(saved.voice || {}),
        stt: { ...base.voice.stt, ...(saved.voice?.stt || {}) },
        tts: { ...base.voice.tts, ...(saved.voice?.tts || {}) },
      },
      homeAssistant: { ...base.homeAssistant, ...(saved.homeAssistant || {}) },
      agent: { ...base.agent, ...(saved.agent || {}) },
      addons: { ...base.addons, ...(saved.addons || {}) },
      updates: { ...base.updates, ...(saved.updates || {}) },
      network: { ...base.network, ...(saved.network || {}) },
    };
    // Environment overrides are useful for server deployments. They are never persisted.
    if (process.env.JARVIS_PUBLIC_URL) config.network.publicUrl = trimSlash(process.env.JARVIS_PUBLIC_URL);
    if (!config.updates.repo) config.updates.repo = runtime.defaults?.updateRepo || process.env.JARVIS_UPDATE_REPO || '';
  } else {
    config = base;
  }
  const configured = Boolean(saved && saved.configured === true && config.token);
  const setupCode = configured ? null : readOrCreateSetupCode(runtime);
  if (configured) {
    try {
      fs.rmSync(setupCodePath(runtime), { force: true });
    } catch {
      // ignore
    }
  }
  return { config, configured, setupCode, saved: saved || null };
}

export function saveState(runtime, state) {
  state.config.version = VERSION;
  writeJsonPrivate(configPath(runtime), state.config);
  if (state.configured) {
    try {
      fs.rmSync(setupCodePath(runtime), { force: true });
    } catch {
      // ignore
    }
  }
}

export function generateTokens() {
  return { token: randomToken(32), runnerToken: randomToken(32) };
}

export function installMode(runtime) {
  try {
    // NSIS may write a BOM / UTF-16LE marker; normalise defensively.
    const raw = fs.readFileSync(runtime.modeFile, 'utf8');
    const value = raw.replace(/^\uFEFF/, '').replace(/\0/g, '').trim().toLowerCase();
    if (value === 'server' || value === 'pc') return value;
  } catch {
    // not installed
  }
  if (process.env.JARVIS_MODE === 'server') return 'server';
  return 'pc';
}

export function addonsDir(runtime) {
  for (const dir of runtime.addonsDirs) {
    if (fs.existsSync(dir)) return dir;
  }
  return runtime.addonsDirs[0];
}

export function addonFiles(runtime) {
  const dir = addonsDir(runtime);
  const android = path.join(dir, 'Jarvis-Android.apk');
  const wear = path.join(dir, 'Jarvis-Wear.apk');
  return {
    dir,
    android: fs.existsSync(android) ? android : null,
    wear: fs.existsSync(wear) ? wear : null,
  };
}

export function readAndroidUpdate(runtime) {
  const dir = addonsDir(runtime);
  const meta = readJson(path.join(dir, 'android.json'), null);
  const apk = path.join(dir, 'Jarvis-Android.apk');
  if (!meta || !fs.existsSync(apk)) return null;
  const stat = fs.statSync(apk);
  return {
    ...meta,
    size: stat.size,
    apkUrl: '/update/JARVIS-latest.apk',
    publishedAt: meta.publishedAt || stat.mtime.toISOString(),
  };
}

export function detectedTimezone() {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
}

export function detectedLocale() {
  try {
    return Intl.DateTimeFormat().resolvedOptions().locale || 'en-GB';
  } catch {
    return 'en-GB';
  }
}

export function lanUrls(runtime, host, port) {
  const list = [];
  if (host === '0.0.0.0' || host === '::') {
    for (const item of lanAddresses()) {
      list.push(`http://${item.address}:${port}`);
    }
  }
  return [...new Set(list)];
}

export function visibleNetwork(runtime, config) {
  return {
    host: config.network.host,
    port: config.network.port,
    publicUrl: config.network.publicUrl,
    lanUrls: lanUrls(runtime, config.network.host, config.network.port),
    localUrl: `http://127.0.0.1:${config.network.port}`,
  };
}

export function resolvePublicUrl(runtime, config, req = null) {
  const configured = trimSlash(config.network.publicUrl || '');
  if (configured) return configured;
  if (req?.headers?.host) {
    const host = String(req.headers.host);
    const isLocal = /^(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i.test(host);
    if (!isLocal) return `http://${host}`;
  }
  if (config.network.host === '0.0.0.0' || config.network.host === '::') {
    const first = lanAddresses()[0];
    if (first) return `http://${first.address}:${config.network.port}`;
  }
  return `http://127.0.0.1:${config.network.port}`;
}

export function setupState(runtime, state) {
  const config = state.config;
  return {
    defaults: {
      profile: { ...DEFAULT_PROFILE(), ...config.profile },
      provider: {
        preset: 'custom',
        baseUrl: '',
        model: '',
      },
      voice: { enabled: false },
      homeAssistant: { enabled: false, allowControl: false },
      agent: { enabled: false },
      addons: (() => { const present = addonFiles(runtime); return { mobile: Boolean(present.android), watch: Boolean(present.wear) }; })(),
      updates: { enabled: true, repo: config.updates?.repo || process.env.JARVIS_UPDATE_REPO || runtime.defaults?.updateRepo || '' },
      network: { host: runtime.host, port: runtime.port, publicUrl: '' },
    },
    presets: PRESETS,
    detectedTimezone: detectedTimezone(),
    detectedLocale: detectedLocale(),
    network: {
      host: runtime.host,
      port: runtime.port,
      // Detected LAN candidates are useful even while the hub is still bound to localhost,
      // because the wizard can offer "allow other devices" before it asks for an address.
      lanUrls: lanUrls(runtime, '0.0.0.0', runtime.port),
      activeLanUrls: lanUrls(runtime, runtime.host, runtime.port),
      localUrl: `http://127.0.0.1:${runtime.port}`,
    },
    install: {
      platform: process.platform,
      version: VERSION,
      mode: installMode(runtime),
      addonsPresent: Boolean(addonFiles(runtime).android) || Boolean(addonFiles(runtime).wear),
      hasAndroid: Boolean(addonFiles(runtime).android),
      hasWatch: Boolean(addonFiles(runtime).wear),
    },
  };
}

export function validateProvider(provider) {
  if (!provider || typeof provider !== 'object') throw new Error('Provider configuration is required');
  const baseUrl = trimSlash(provider.baseUrl || '');
  const model = String(provider.model || '').trim();
  if (!baseUrl) throw new Error('An AI base URL is required');
  if (!/^https?:\/\//i.test(baseUrl)) throw new Error('The AI base URL must start with http:// or https://');
  if (!model) throw new Error('An AI model name is required');
  if (baseUrl.length > 500 || model.length > 200) throw new Error('Provider URL or model is too long');
  return {
    preset: String(provider.preset || 'custom').slice(0, 40),
    baseUrl,
    model,
    apiKey: String(provider.apiKey || '').trim(),
  };
}

export function validateSetupPayload(runtime, body) {
  const p = body?.profile || {};
  const profile = {
    assistantName: String(p.assistantName || 'Jarvis').trim().slice(0, 60) || 'Jarvis',
    userName: String(p.userName || '').trim().slice(0, 60),
    timezone: String(p.timezone || detectedTimezone()).slice(0, 80),
    locale: String(p.locale || detectedLocale()).slice(0, 20),
  };
  try {
    new Intl.DateTimeFormat('en-GB', { timeZone: profile.timezone }).format(new Date());
  } catch {
    throw new Error('Unknown timezone');
  }
  const provider = validateProvider(body?.provider);
  const voice = body?.voice || {};
  const stt = voice.stt && typeof voice.stt === 'object' ? voice.stt : voice;
  const tts = voice.tts && typeof voice.tts === 'object' ? voice.tts : voice;
  const voiceConfig = {
    enabled: Boolean(voice.enabled),
    stt: {
      baseUrl: trimSlash(stt.baseUrl ?? voice.sttBaseUrl ?? ''),
      apiKey: String(stt.apiKey ?? voice.sttApiKey ?? '').trim(),
      model: String(stt.model ?? voice.sttModel ?? '').trim().slice(0, 200),
    },
    tts: {
      baseUrl: trimSlash(tts.baseUrl ?? voice.ttsBaseUrl ?? ''),
      apiKey: String(tts.apiKey ?? voice.ttsApiKey ?? '').trim(),
      model: String(tts.model ?? voice.ttsModel ?? '').trim().slice(0, 200),
      voice: String(tts.voice ?? voice.ttsVoice ?? '').trim().slice(0, 80),
      format: String(tts.format ?? voice.ttsFormat ?? 'wav').trim().slice(0, 20),
    },
  };
  if (voiceConfig.enabled && (!voiceConfig.stt.model || !voiceConfig.tts.model)) {
    throw new Error('Voice is enabled but the STT or TTS model is missing');
  }
  const ha = body?.homeAssistant || {};
  const homeAssistant = {
    enabled: Boolean(ha.enabled),
    url: trimSlash(ha.url || ''),
    token: String(ha.token || '').trim(),
    allowControl: Boolean(ha.allowControl),
  };
  if (homeAssistant.enabled) {
    if (!/^https?:\/\//i.test(homeAssistant.url)) throw new Error('Home Assistant needs an http(s) URL');
    if (!homeAssistant.token) throw new Error('Home Assistant needs a long-lived access token');
  }
  const network = body?.network || {};
  let host = String(network.host || runtime.host || '127.0.0.1').trim();
  if (!['127.0.0.1', '0.0.0.0', '::1', '::'].includes(host)) host = runtime.host;
  const port = Number(network.port || runtime.port || 8099);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid network port');
  const publicUrl = trimSlash(network.publicUrl || '');
  if (publicUrl && !/^https?:\/\//i.test(publicUrl)) throw new Error('Hub address must start with http:// or https://');
  const updates = body?.updates || {};
  const repo = String(updates.repo || '').trim();
  if (repo && !/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repo)) throw new Error('Update repository must look like owner/repo');
  const addons = body?.addons || {};
  return {
    profile,
    provider,
    voice: voiceConfig,
    homeAssistant,
    agent: { enabled: Boolean(body?.agent?.enabled) },
    addons: { mobile: Boolean(addons.mobile), watch: Boolean(addons.watch) },
    updates: { enabled: updates.enabled !== false, repo },
    network: { host, port, publicUrl },
  };
}

export function publicSettings(runtime, state) {
  const c = state.config;
  const addons = addonFiles(runtime);
  return {
    profile: c.profile,
    provider: {
      preset: c.provider.preset || 'custom',
      baseUrl: c.provider.baseUrl,
      model: c.provider.model,
      hasApiKey: Boolean(c.provider.apiKey),
    },
    voice: {
      enabled: Boolean(c.voice.enabled),
      sttBaseUrl: c.voice.stt.baseUrl,
      sttModel: c.voice.stt.model,
      hasSttKey: Boolean(c.voice.stt.apiKey),
      ttsBaseUrl: c.voice.tts.baseUrl,
      ttsModel: c.voice.tts.model,
      ttsVoice: c.voice.tts.voice,
      ttsFormat: c.voice.tts.format,
      hasTtsKey: Boolean(c.voice.tts.apiKey),
    },
    homeAssistant: {
      enabled: Boolean(c.homeAssistant.enabled),
      url: c.homeAssistant.url,
      hasToken: Boolean(c.homeAssistant.token),
      allowControl: Boolean(c.homeAssistant.allowControl),
    },
    agent: {
      enabled: Boolean(c.agent.enabled),
      hasRunnerToken: Boolean(c.runnerToken),
      runnerToken: c.runnerToken,
    },
    addons: { ...c.addons },
    updates: { ...c.updates },
    network: {
      ...c.network,
      lanUrls: lanUrls(runtime, '0.0.0.0', c.network?.port || runtime.port),
      localUrl: `http://127.0.0.1:${c.network?.port || runtime.port}`,
    },
    hubToken: c.token,
    system: {
      version: VERSION,
      platform: process.platform,
      mode: installMode(runtime),
      installDir: runtime.installDir,
      dataDir: runtime.dataDir,
      hasAndroid: Boolean(addons.android),
      hasWatch: Boolean(addons.wear),
      addons: { android: Boolean(addons.android), watch: Boolean(addons.wear) },
    },
  };
}

export function settingsInputToConfig(current, body, runtime) {
  const next = structuredClone(current);
  const p = body?.profile;
  if (p && typeof p === 'object') {
    next.profile = {
      assistantName: String(p.assistantName ?? next.profile.assistantName).trim().slice(0, 60) || 'Jarvis',
      userName: String(p.userName ?? next.profile.userName).trim().slice(0, 60),
      timezone: String(p.timezone ?? next.profile.timezone).slice(0, 80),
      locale: String(p.locale ?? next.profile.locale).slice(0, 20),
    };
    try {
      new Intl.DateTimeFormat('en-GB', { timeZone: next.profile.timezone }).format(new Date());
    } catch {
      throw new Error('Unknown timezone');
    }
  }
  if (body?.provider && typeof body.provider === 'object') {
    const provider = {
      preset: String(body.provider.preset ?? next.provider.preset ?? 'custom').slice(0, 40),
      baseUrl: trimSlash(body.provider.baseUrl ?? next.provider.baseUrl),
      model: String(body.provider.model ?? next.provider.model).trim().slice(0, 200),
      apiKey: body.provider.apiKey === null
        ? ''
        : (body.provider.apiKey !== undefined && String(body.provider.apiKey).trim() !== ''
          ? String(body.provider.apiKey).trim()
          : next.provider.apiKey),
    };
    if (!provider.baseUrl || !/^https?:\/\//i.test(provider.baseUrl)) throw new Error('The AI base URL must start with http:// or https://');
    if (!provider.model) throw new Error('An AI model name is required');
    next.provider = provider;
  }
  if (body?.voice && typeof body.voice === 'object') {
    const v = body.voice;
    next.voice = {
      enabled: v.enabled === undefined ? next.voice.enabled : Boolean(v.enabled),
      stt: {
        baseUrl: trimSlash(v.sttBaseUrl ?? next.voice.stt.baseUrl),
        model: String(v.sttModel ?? next.voice.stt.model).trim().slice(0, 200),
        apiKey: v.sttApiKey === null ? '' : (v.sttApiKey ? String(v.sttApiKey).trim() : next.voice.stt.apiKey),
      },
      tts: {
        baseUrl: trimSlash(v.ttsBaseUrl ?? next.voice.tts.baseUrl),
        model: String(v.ttsModel ?? next.voice.tts.model).trim().slice(0, 200),
        voice: String(v.ttsVoice ?? next.voice.tts.voice).trim().slice(0, 80),
        format: String(v.ttsFormat ?? next.voice.tts.format ?? 'wav').trim().slice(0, 20),
        apiKey: v.ttsApiKey === null ? '' : (v.ttsApiKey ? String(v.ttsApiKey).trim() : next.voice.tts.apiKey),
      },
    };
    if (next.voice.enabled && (!next.voice.stt.model || !next.voice.tts.model)) {
      throw new Error('Voice is enabled but the STT or TTS model is missing');
    }
  }
  if (body?.homeAssistant && typeof body.homeAssistant === 'object') {
    const h = body.homeAssistant;
    next.homeAssistant = {
      enabled: h.enabled === undefined ? next.homeAssistant.enabled : Boolean(h.enabled),
      url: trimSlash(h.url ?? next.homeAssistant.url),
      token: h.token === null ? '' : (h.token ? String(h.token).trim() : next.homeAssistant.token),
      allowControl: h.allowControl === undefined ? next.homeAssistant.allowControl : Boolean(h.allowControl),
    };
    if (next.homeAssistant.enabled) {
      if (!/^https?:\/\//i.test(next.homeAssistant.url)) throw new Error('Home Assistant needs an http(s) URL');
      if (!next.homeAssistant.token) throw new Error('Home Assistant needs a long-lived access token');
    }
  }
  if (body?.agent && typeof body.agent === 'object') {
    next.agent = { enabled: Boolean(body.agent.enabled) };
  }
  if (body?.addons && typeof body.addons === 'object') {
    next.addons = {
      mobile: body.addons.mobile === undefined ? next.addons.mobile : Boolean(body.addons.mobile),
      watch: body.addons.watch === undefined ? next.addons.watch : Boolean(body.addons.watch),
    };
    if (next.addons.watch) next.addons.mobile = true;
  }
  if (body?.updates && typeof body.updates === 'object') {
    const repo = String(body.updates.repo ?? next.updates.repo).trim();
    if (repo && !/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repo)) throw new Error('Update repository must look like owner/repo');
    next.updates = {
      enabled: body.updates.enabled === undefined ? next.updates.enabled : Boolean(body.updates.enabled),
      repo,
    };
  }
  if (body?.network && typeof body.network === 'object') {
    const host = String(body.network.host ?? next.network.host);
    if (!['127.0.0.1', '0.0.0.0', '::1', '::'].includes(host)) throw new Error('Invalid bind address');
    const port = Number(body.network.port ?? next.network.port);
    if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid port');
    const publicUrl = trimSlash(body.network.publicUrl ?? next.network.publicUrl);
    if (publicUrl && !/^https?:\/\//i.test(publicUrl)) throw new Error('Hub address must start with http:// or https://');
    next.network = { host, port, publicUrl };
  }
  return next;
}

export function platformLabel() {
  if (isWindows()) return 'Windows';
  if (process.platform === 'darwin') return 'macOS';
  return 'Linux';
}

export function dataDirLabel(runtime) {
  return runtime.dataDir;
}

export function hostnameLabel() {
  try {
    return os.hostname();
  } catch {
    return 'unknown';
  }
}
