import { safeErrorText, trimSlash } from './util.mjs';

// Deliberately narrow: the assistant may only call ordinary, reversible home services.
// Locks, alarms, cameras, scripts, notifications and raw shell commands are not exposed.
export const ALLOWED_SERVICES = {
  light: ['turn_on', 'turn_off', 'toggle'],
  switch: ['turn_on', 'turn_off', 'toggle'],
  input_boolean: ['turn_on', 'turn_off', 'toggle'],
  fan: ['turn_on', 'turn_off', 'toggle', 'set_percentage'],
  cover: ['open_cover', 'close_cover', 'stop_cover', 'set_cover_position'],
  climate: ['turn_on', 'turn_off', 'set_temperature', 'set_hvac_mode'],
  media_player: ['turn_on', 'turn_off', 'media_play_pause', 'media_next_track', 'media_previous_track', 'volume_set', 'volume_mute'],
  scene: ['turn_on'],
  humidifier: ['turn_on', 'turn_off'],
  vacuum: ['start', 'pause', 'return_to_base'],
};

export const ALLOWED_DATA_KEYS = new Set([
  'brightness', 'brightness_pct', 'color_temp_kelvin', 'color_temp', 'rgb_color', 'hs_color',
  'effect', 'transition', 'temperature', 'target_temp_high', 'target_temp_low', 'hvac_mode',
  'percentage', 'volume_level', 'is_volume_muted', 'media_content_id', 'media_content_type',
  'source', 'position', 'fan_mode', 'preset_mode', 'humidity', 'mode',
]);

export function homeConfigured(cfg) {
  return Boolean(cfg?.homeAssistant?.enabled && cfg.homeAssistant.url && cfg.homeAssistant.token);
}

export function homeEnabled(cfg) {
  return Boolean(cfg?.homeAssistant?.enabled);
}

export function homeAllowControl(cfg) {
  return Boolean(homeConfigured(cfg) && cfg.homeAssistant.allowControl);
}

function haHeaders(token) {
  return {
    Authorization: `Bearer ${token}`,
    'Content-Type': 'application/json',
    Accept: 'application/json',
  };
}

export async function testHome(url, token) {
  if (!/^https?:\/\//i.test(String(url || ''))) throw new Error('Enter an http(s) URL for Home Assistant.');
  if (!token) throw new Error('Enter a Home Assistant long-lived access token.');
  const base = trimSlash(url);
  const headers = haHeaders(token);
  async function get(path) {
    const res = await fetch(base + path, { headers, signal: AbortSignal.timeout(12000) });
    const text = await res.text();
    if (!res.ok) {
      let detail = text.slice(0, 200);
      try {
        const json = JSON.parse(text);
        detail = json.message || json.error || detail;
      } catch {
        // ignore
      }
      throw new Error(`Home Assistant returned HTTP ${res.status}${detail ? `: ${String(detail).replace(/\s+/g, ' ').trim()}` : ''}`);
    }
    return text ? JSON.parse(text) : {};
  }
  const root = await get('/api/');
  let states = [];
  try {
    states = await get('/api/states');
  } catch {
    states = [];
  }
  return {
    ok: true,
    message: root?.message || 'Connected to Home Assistant.',
    entities: Array.isArray(states) ? states.length : 0,
  };
}

export function createHome({ getConfig }) {
  let cache = null;
  let cacheAt = 0;

  async function states(force = false) {
    const cfg = getConfig();
    if (!homeConfigured(cfg)) {
      return { ok: true, enabled: Boolean(cfg?.homeAssistant?.enabled), connected: false, allowControl: false, error: cfg?.homeAssistant?.enabled ? 'Home Assistant is missing its URL or token.' : 'Home Assistant is not enabled.', entities: [] };
    }
    if (!force && cache && Date.now() - cacheAt < 5000) return cache;
    try {
      const url = trimSlash(cfg.homeAssistant.url) + '/api/states';
      const res = await fetch(url, { headers: haHeaders(cfg.homeAssistant.token), signal: AbortSignal.timeout(12000) });
      const text = await res.text();
      if (!res.ok) {
        let detail = text.slice(0, 200);
        try {
          const json = JSON.parse(text);
          detail = json.message || json.error || detail;
        } catch {
          // ignore
        }
        throw new Error(`Home Assistant returned HTTP ${res.status}${detail ? `: ${String(detail).replace(/\s+/g, ' ').trim()}` : ''}`);
      }
      const list = JSON.parse(text);
      const entities = (Array.isArray(list) ? list : []).map((s) => ({
        entity_id: s.entity_id,
        state: typeof s.state === 'string' ? s.state : String(s.state ?? ''),
        attributes: s.attributes && typeof s.attributes === 'object' ? s.attributes : {},
        last_changed: s.last_changed || null,
        last_updated: s.last_updated || null,
      })).sort((a, b) => a.entity_id.localeCompare(b.entity_id));
      cache = { ok: true, enabled: true, connected: true, allowControl: Boolean(cfg.homeAssistant.allowControl), error: null, entities };
      cacheAt = Date.now();
      return cache;
    } catch (e) {
      const error = safeErrorText(e, [cfg.homeAssistant.token]);
      const result = { ok: true, enabled: true, connected: false, allowControl: Boolean(cfg.homeAssistant.allowControl), error, entities: [] };
      cache = result;
      cacheAt = Date.now();
      return result;
    }
  }

  function validateServiceInput({ domain, service, entity_id, data }) {
    const d = String(domain || '').trim().toLowerCase();
    const s = String(service || '').trim().toLowerCase();
    if (!ALLOWED_SERVICES[d] || !ALLOWED_SERVICES[d].includes(s)) {
      throw new Error('That Home Assistant action is not available. Only ordinary lights, switches, fans, covers, climate, media, scenes and similar controls are allowed.');
    }
    const ids = (Array.isArray(entity_id) ? entity_id : [entity_id])
      .filter((x) => x !== undefined && x !== null && x !== '')
      .map((x) => String(x).trim());
    if (!ids.length) throw new Error('An entity is required.');
    if (ids.length > 20) throw new Error('Too many entities in one action.');
    for (const id of ids) {
      if (!/^[a-z_]+\.[a-z0-9_]+$/i.test(id)) throw new Error(`Invalid entity id: ${id.slice(0, 60)}`);
      if (!id.toLowerCase().startsWith(`${d}.`)) throw new Error('The entity does not belong to that domain.');
    }
    const cleanData = {};
    if (data && typeof data === 'object' && !Array.isArray(data)) {
      for (const [key, value] of Object.entries(data)) {
        if (!ALLOWED_DATA_KEYS.has(key)) throw new Error(`That service field is not allowed: ${key}`);
        if (value === null || ['string', 'number', 'boolean'].includes(typeof value) || (Array.isArray(value) && value.every((v) => ['string', 'number', 'boolean'].includes(typeof v)))) {
          cleanData[key] = value;
        } else {
          throw new Error(`That service field has an unsupported value: ${key}`);
        }
      }
    }
    return { domain: d, service: s, entity_id: ids.length === 1 ? ids[0] : ids, data: cleanData };
  }

  async function callService(input) {
    const cfg = getConfig();
    if (!homeConfigured(cfg)) throw new Error('Home Assistant is not enabled.');
    if (!cfg.homeAssistant.allowControl) throw new Error('Home Assistant control is turned off. Enable it in Settings first.');
    const clean = validateServiceInput(input);
    const base = trimSlash(cfg.homeAssistant.url);
    const res = await fetch(`${base}/api/services/${clean.domain}/${clean.service}`, {
      method: 'POST',
      headers: haHeaders(cfg.homeAssistant.token),
      body: JSON.stringify({ entity_id: clean.entity_id, ...clean.data }),
      signal: AbortSignal.timeout(15000),
    });
    const text = await res.text();
    if (!res.ok) {
      let detail = text.slice(0, 220);
      try {
        const json = JSON.parse(text);
        detail = json.message || json.error || detail;
      } catch {
        // ignore
      }
      throw new Error(`Home Assistant returned HTTP ${res.status}${detail ? `: ${String(detail).replace(/\s+/g, ' ').trim()}` : ''}`);
    }
    cache = null;
    return { ok: true, text: `${clean.domain}.${clean.service} sent for ${Array.isArray(clean.entity_id) ? clean.entity_id.join(', ') : clean.entity_id}.` };
  }

  function describeAction(input) {
    try {
      const clean = validateServiceInput(input);
      return `${clean.domain}.${clean.service} on ${Array.isArray(clean.entity_id) ? clean.entity_id.join(', ') : clean.entity_id}`;
    } catch {
      return 'Home Assistant action';
    }
  }

  function invalidate() {
    cache = null;
    cacheAt = 0;
  }

  return { states, callService, validateServiceInput, describeAction, invalidate };
}
