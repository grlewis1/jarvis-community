import { VERSION, safeErrorText, trimSlash } from './util.mjs';

export function normalizeBase(baseUrl) {
  let base = trimSlash(baseUrl || '');
  if (!base) return '';
  base = base.replace(/\/chat\/completions$/i, '');
  if (!/\/v1$/i.test(base)) base = `${base}/v1`;
  return base;
}

function headersFor(apiKey, extra = {}) {
  const headers = {
    'Content-Type': 'application/json',
    'Accept': 'application/json',
    'User-Agent': `Jarvis-Community/${VERSION}`,
    ...extra,
  };
  if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
  return headers;
}

function collectSecrets(profile) {
  return [profile?.apiKey, profile?.token, profile?.sttApiKey, profile?.ttsApiKey].filter(Boolean);
}

export function extractProviderError(bodyText, status) {
  let message = '';
  try {
    const json = JSON.parse(bodyText);
    message = json?.error?.message || json?.error || json?.message || '';
  } catch {
    message = bodyText;
  }
  message = String(message || '').replace(/\s+/g, ' ').trim();
  if (!message) message = `The provider returned HTTP ${status}.`;
  return message.slice(0, 400);
}

function normalizeContent(content) {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content.map((part) => {
      if (typeof part === 'string') return part;
      if (part && typeof part === 'object') return part.text || part.content || '';
      return '';
    }).join('');
  }
  if (content == null) return '';
  return String(content);
}

function normalizeUsage(usage) {
  if (!usage || typeof usage !== 'object') return null;
  return {
    prompt_tokens: Number(usage.prompt_tokens || usage.input_tokens || 0) || 0,
    completion_tokens: Number(usage.completion_tokens || usage.output_tokens || 0) || 0,
    total_tokens: Number(usage.total_tokens || 0) || 0,
  };
}

async function postChat(profile, body, timeoutMs = 180000) {
  const base = normalizeBase(profile.baseUrl);
  if (!base || !profile.model) throw new Error('The AI provider is not configured. Open Settings to add a base URL and model.');
  const res = await fetch(`${base}/chat/completions`, {
    method: 'POST',
    headers: headersFor(profile.apiKey),
    body: JSON.stringify({ model: profile.model, ...body }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  const text = await res.text();
  return { res, text };
}

/**
 * Run one non-streaming chat completion. Handles OpenAI-compatible providers and
 * gracefully retries without tools if the endpoint rejects tool definitions.
 */
export async function chatCompletion(profile, messages, opts = {}) {
  const {
    tools = [], temperature = 0.4, maxTokens = 1200, timeoutMs = 180000,
  } = opts;
  const body = {
    messages,
    temperature,
    stream: false,
    max_tokens: maxTokens,
  };
  if (tools.length) {
    body.tools = tools;
    body.tool_choice = 'auto';
  }
  const started = Date.now();
  let { res, text } = await postChat(profile, body, timeoutMs);
  let raw = null;
  if (!res.ok && tools.length && (res.status === 400 || res.status === 422) && /tool|function/i.test(text)) {
    const fallbackBody = { ...body };
    delete fallbackBody.tools;
    delete fallbackBody.tool_choice;
    ({ res, text } = await postChat(profile, fallbackBody, timeoutMs));
  }
  if (!res.ok) {
    throw new Error(safeErrorText(extractProviderError(text, res.status), collectSecrets(profile)));
  }
  try {
    raw = JSON.parse(text);
  } catch {
    throw new Error('The AI provider returned a response that was not JSON.');
  }
  const choice = raw?.choices?.[0];
  if (!choice) {
    const err = raw?.error?.message || 'The AI provider returned no choices.';
    throw new Error(safeErrorText(err, collectSecrets(profile)));
  }
  const message = choice.message || {};
  const content = normalizeContent(message.content || message.reasoning_content || '');
  const toolCalls = Array.isArray(message.tool_calls) ? message.tool_calls.map((tc) => ({
    id: tc.id || `call_${Math.random().toString(36).slice(2, 10)}`,
    type: tc.type || 'function',
    function: {
      name: tc.function?.name || '',
      arguments: typeof tc.function?.arguments === 'string'
        ? tc.function.arguments
        : JSON.stringify(tc.function?.arguments || {}),
    },
  })) : [];
  return {
    content,
    toolCalls,
    finishReason: choice.finish_reason || null,
    usage: normalizeUsage(raw.usage),
    model: raw.model || profile.model,
    provider: 'openai-compatible',
    latencyMs: Date.now() - started,
    rawId: raw.id || null,
  };
}

export async function testProvider(provider, opts = {}) {
  const started = Date.now();
  const result = await chatCompletion(provider, [
    { role: 'system', content: 'You are a connection test. Reply with exactly OK.' },
    { role: 'user', content: 'Reply with OK.' },
  ], { maxTokens: 16, temperature: 0, timeoutMs: opts.timeoutMs || 45000 });
  return {
    ok: true,
    latencyMs: Date.now() - started,
    model: result.model,
    reply: result.content.slice(0, 80),
  };
}

export async function transcribe(voice, audio, mime = 'audio/wav', timeoutMs = 120000) {
  if (!voice?.enabled) throw Object.assign(new Error('Voice is not enabled. Enable it in Settings.'), { status: 503 });
  const stt = voice.stt || {};
  if (!stt.baseUrl || !stt.model) throw Object.assign(new Error('Speech-to-text is not configured.'), { status: 503 });
  const base = normalizeBase(stt.baseUrl);
  const form = new FormData();
  const bytes = new Uint8Array(audio);
  form.append('file', new Blob([bytes], { type: mime || 'audio/wav' }), mime.includes('webm') ? 'audio.webm' : 'audio.wav');
  form.append('model', stt.model);
  const started = Date.now();
  const headers = { Accept: 'application/json', 'User-Agent': `Jarvis-Community/${VERSION}` };
  if (stt.apiKey) headers.Authorization = `Bearer ${stt.apiKey}`;
  const res = await fetch(`${base}/audio/transcriptions`, {
    method: 'POST',
    headers,
    body: form,
    signal: AbortSignal.timeout(timeoutMs),
  });
  const text = await res.text();
  if (!res.ok) throw new Error(safeErrorText(extractProviderError(text, res.status), collectSecrets(stt)));
  let data;
  try {
    data = JSON.parse(text);
  } catch {
    throw new Error('The speech-to-text provider returned invalid JSON.');
  }
  const transcript = String(data.text || data.transcript || '').trim();
  if (!transcript) throw new Error('The speech-to-text provider returned an empty transcript.');
  return { text: transcript, provider: 'openai-compatible', model: stt.model, ms: Date.now() - started };
}

function speakable(text) {
  return String(text || '')
    .replace(/```[\s\S]*?```/g, ' code block. ')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/!\[[^\]]*\]\([^)]*\)/g, '')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/^\s{0,3}#{1,6}\s+/gm, '')
    .replace(/[*_~>]/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

export async function synthesize(voice, text, timeoutMs = 60000) {
  if (!voice?.enabled) throw Object.assign(new Error('Voice is not enabled. Enable it in Settings.'), { status: 503 });
  const tts = voice.tts || {};
  if (!tts.baseUrl || !tts.model) throw Object.assign(new Error('Text-to-speech is not configured.'), { status: 503 });
  const input = speakable(text).slice(0, 4000);
  if (!input) throw Object.assign(new Error('Nothing to speak.'), { status: 400 });
  const base = normalizeBase(tts.baseUrl);
  const format = ['wav', 'mp3', 'opus', 'aac', 'flac', 'pcm'].includes(tts.format) ? tts.format : 'wav';
  const body = {
    model: tts.model,
    input,
    voice: tts.voice || 'alloy',
    response_format: format,
  };
  const res = await fetch(`${base}/audio/speech`, {
    method: 'POST',
    headers: headersFor(tts.apiKey, { Accept: 'audio/*, application/octet-stream' }),
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!res.ok) {
    const text = await res.text();
    throw new Error(safeErrorText(extractProviderError(text, res.status), collectSecrets(tts)));
  }
  const buffer = Buffer.from(await res.arrayBuffer());
  if (!buffer.length) throw new Error('The text-to-speech provider returned no audio.');
  return {
    audio: buffer,
    contentType: res.headers.get('content-type') || (format === 'wav' ? 'audio/wav' : format === 'mp3' ? 'audio/mpeg' : 'application/octet-stream'),
    format,
  };
}

export async function testVoice(voiceInput) {
  const result = { ok: true, stt: false, tts: false, notes: [] };
  const stt = voiceInput?.stt || {};
  const tts = voiceInput?.tts || {};
  if (stt.baseUrl && stt.model) {
    try {
      const base = normalizeBase(stt.baseUrl);
      const headers = { Accept: 'application/json' };
      if (stt.apiKey) headers.Authorization = `Bearer ${stt.apiKey}`;
      const res = await fetch(`${base}/models`, {
        headers,
        signal: AbortSignal.timeout(15000),
      });
      result.stt = res.ok;
      if (!res.ok) result.notes.push(`STT endpoint returned HTTP ${res.status}`);
    } catch (e) {
      result.notes.push(`STT: ${safeErrorText(e, [stt.apiKey])}`);
    }
  }
  if (tts.baseUrl && tts.model) {
    try {
      const voice = { enabled: true, tts: { ...tts, format: tts.format || 'wav' } };
      const audio = await synthesize(voice, 'Connection test.', 30000);
      result.tts = Boolean(audio.audio.length);
    } catch (e) {
      result.notes.push(`TTS: ${safeErrorText(e, [tts.apiKey])}`);
    }
  }
  result.ok = (result.stt || !stt.baseUrl) && (result.tts || !tts.baseUrl);
  if (result.notes.length && !result.stt && !result.tts) result.ok = false;
  return result;
}
