# AI providers

JARVIS Community Edition is a client for **your** model endpoints. It does not include
model weights, does not ship API keys, and does not route through the project owner or
any hosted JARVIS service. You pay your provider directly and subject to their terms.

## Chat / assistant model

The hub talks to an **OpenAI-compatible** `/chat/completions` API. You give it:

- **Base URL** — the API root. The hub normalises it: it strips a trailing
  `/chat/completions` and appends `/v1` if the URL does not already end in `/v1`. For
  example `/v1`, `https://api.deepseek.com`, and `https://api.deepseek.com/v1` all work.
- **Model** — the provider's model identifier.
- **API key** — optional for local servers. It is stored in the data folder and is never
  returned by the settings API or written to logs.

The Setup/Settings wizard has a **Test connection** button that sends a very small
completion. A successful test confirms the endpoint and model answer; it does not test
tool use or long-context behaviour.

### Built-in presets

| Preset | Base URL | Example model | Notes |
|---|---|---|---|
| DeepSeek | `https://api.deepseek.com/v1` | `deepseek-chat` | Needs your key |
| OpenAI | `https://api.openai.com/v1` | your model | Needs your key |
| OpenRouter | `https://openrouter.ai/api/v1` | your model | Needs your key |
| Groq | `https://api.groq.com/openai/v1` | your model | Needs your key |
| Ollama | `http://127.0.0.1:11434/v1` | a pulled model | Local, usually no key |
| LM Studio | `http://127.0.0.1:1234/v1` | a loaded model | Local, usually no key |
| Custom | your server's `/v1` root | your model | Any OpenAI-compatible endpoint |

Presets only fill the fields; they do not include credentials. If you run Ollama on
another computer, use its LAN address instead of `127.0.0.1` and make sure the listener
is reachable.

### Tool-capable models

JARVIS gives the model a small set of tools:

- Home Assistant search/read and approval-gated control (only when you enable it);
- remember/forget durable facts;
- queue an agent task (only when agent runners are enabled).

The model must support OpenAI-style tool/function calling to use these. If it does not,
JARVIS retries the request without tool definitions, so ordinary chat still works, but
the assistant will not be able to call Home Assistant or remember facts via tools. You
can still add/manage memory facts in the HUD. No dedicated "local model" is shipped;
choose a model that fits your server and supports tools if you want home control.

### What is sent to your provider

For each chat turn, your configured provider receives:

- the assistant profile/system instructions for this hub;
- saved memory facts;
- recent conversation history (bounded and trimmed);
- tool results, including Home Assistant entity names/states you queried;
- the current user message.

It does **not** receive API keys, hub tokens or the contents of `config.json`. Avoid
putting secrets into chat or saved facts. Use a local model if you need conversational
data to stay on your own hardware. See [Security and privacy](SECURITY-PRIVACY.md).

### Costs and limits

- Each turn calls your provider once, plus additional calls when the model uses tools.
  Long conversations use more tokens.
- The test button and agent tasks can also consume tokens on the respective providers.
- Provider-side rate limits, content filters and model availability apply. The hub
  reports a short redacted error rather than retrying endlessly.
- The hub's response metadata includes model, tool use, token counts and timing. It
  does not enforce a spending cap in this test build; set one at your provider.

## Voice (optional)

Voice is separate and off by default. Both endpoints are also OpenAI-compatible, using
their own base URL/key/model.

### Speech-to-text

- Endpoint: `{base}/audio/transcriptions`
- Request: multipart form with `file` (audio from the browser/phone; WAV/WebM) and
  `model`.
- Response: JSON with `text`.
- The phone posts raw audio to the hub's `/api/stt`; the hub forwards it and returns
  `{text, provider, model, ms}`. If voice is off or not configured, the hub returns 503
  and the phone falls back to Android's own recogniser where available.

### Text-to-speech

- Endpoint: `{base}/audio/speech`
- Request JSON: `{model, input, voice, response_format:"wav"}`.
- Response: WAV audio bytes.
- The phone/watch expects WAV so it can play sentence chunks reliably. Use a provider
  that supports WAV output (OpenAI speech does; many local servers do). If your provider
  only returns MP3, server-side voice for the phone/watch may not work even though the
  browser may still fall back to local speech synthesis.
- The hub strips Markdown formatting before speaking and limits each request to a
  sensible length.

Voice providers receive the text to speak. They are a separate data flow from your chat
model. Leave voice disabled if you do not want that.

## Local models

Typical local setup:

1. Install Ollama (or LM Studio / llama.cpp / vLLM) on a machine that can be reached by
   the hub.
2. Pull/load a model that supports tool calls if you want Home Assistant tools.
3. In JARVIS Setup/Settings choose **Ollama (local)** (or Custom) and enter the base URL
   and model id. For Ollama on the same machine: `http://127.0.0.1:11434/v1`.
4. Press **Test connection**.

The hub does not install model servers or pull weights. Running models on another machine
may be slower or unavailable; JARVIS will report the failure and keep chat state.

## Agent models

Agent tasks are **not** sent to your chat provider by the hub. They are executed by an
agent runner you configure separately. The bundled DSH runner uses the DSH installation
and model profiles on the runner machine. If you want agent work to use a particular
provider, configure that in DSH (or your own runner). See [Agents](AGENT-RUNNERS.md).

## Provider compatibility and limits

- Only OpenAI-compatible endpoints are supported directly. Anthropic's native Messages
  API and other proprietary wire formats are not implemented; use an OpenAI-compatible
  gateway if needed.
- Streaming to clients is SSE; the hub currently produces the answer via non-streaming
  provider calls and then streams it to the phone/HUD. This makes tool approval reliable
  and works with providers that only support non-streaming calls; it does not show
  token-by-token provider latency.
- No image/vision, embedding search, TTS voice cloning or fine-tuning is included.
- An API key is only as safe as your data folder and any backups. See
  [Security and privacy](SECURITY-PRIVACY.md).
