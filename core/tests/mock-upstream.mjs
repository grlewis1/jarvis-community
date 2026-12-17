import http from 'node:http';

/**
 * Tiny local stand-in for an OpenAI-compatible model provider, Home Assistant and
 * the GitHub Releases API. Used only by the test suite; never shipped.
 */
export async function startMockUpstream() {
  const serviceCalls = [];
  const chatRequests = [];

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const raw = Buffer.concat(chunks).toString('utf8');
    const send = (status, value, type = 'application/json') => {
      const body = type.includes('json') ? JSON.stringify(value) : value;
      res.writeHead(status, { 'Content-Type': type });
      res.end(body);
    };

    if (req.method === 'GET' && url.pathname === '/v1/models') {
      return send(200, { object: 'list', data: [{ id: 'mock-model' }] });
    }
    if (req.method === 'POST' && url.pathname === '/v1/chat/completions') {
      let body = {};
      try { body = JSON.parse(raw); } catch { /* */ }
      chatRequests.push(body);
      const messages = Array.isArray(body.messages) ? body.messages : [];
      const lastUser = [...messages].reverse().find((m) => m.role === 'user');
      const lastUserText = String(lastUser?.content || '');
      const toolNames = (body.tools || []).map((t) => t.function?.name).filter(Boolean);
      const hasToolResult = messages.some((m) => m.role === 'tool');
      const make = (content, toolCalls = null) => send(200, {
        id: 'chatcmpl-mock',
        object: 'chat.completion',
        created: Math.floor(Date.now() / 1000),
        model: 'mock-model',
        choices: [{
          index: 0,
          message: toolCalls
            ? { role: 'assistant', content: null, tool_calls: toolCalls }
            : { role: 'assistant', content },
          finish_reason: toolCalls ? 'tool_calls' : 'stop',
        }],
        usage: { prompt_tokens: 10, completion_tokens: 5, total_tokens: 15 },
      });
      const call = (name, args) => ({ id: 'call_mock_1', type: 'function', function: { name, arguments: JSON.stringify(args) } });

      if (!hasToolResult && /office light/i.test(lastUserText) && toolNames.includes('home_call_service')) {
        return make(null, [call('home_call_service', { domain: 'light', service: 'turn_on', entity_id: 'light.office' })]);
      }
      if (!hasToolResult && /remember/i.test(lastUserText) && toolNames.includes('remember_fact')) {
        return make(null, [call('remember_fact', { text: 'My favourite colour is blue.' })]);
      }
      if (!hasToolResult && /delegate/i.test(lastUserText) && toolNames.includes('delegate_to_agent')) {
        return make(null, [call('delegate_to_agent', { text: 'Check the test runner.' })]);
      }
      if (hasToolResult) return make('Done. The approval request or task has been recorded.');
      return make(`Mock reply: ${lastUserText}`);
    }
    if (req.method === 'POST' && url.pathname === '/v1/audio/speech') {
      res.writeHead(200, { 'Content-Type': 'audio/wav' });
      return res.end(Buffer.from('RIFFmockWAVEfmt '));
    }
    if (req.method === 'POST' && url.pathname === '/v1/audio/transcriptions') {
      return send(200, { text: 'test transcript' });
    }
    if (req.method === 'GET' && url.pathname === '/api/') {
      return send(200, { message: 'API running.' });
    }
    if (req.method === 'GET' && url.pathname === '/api/states') {
      return send(200, [
        { entity_id: 'light.office', state: 'off', attributes: { friendly_name: 'Office Light' }, last_changed: new Date().toISOString() },
        { entity_id: 'switch.kettle', state: 'off', attributes: { friendly_name: 'Kettle' }, last_changed: new Date().toISOString() },
      ]);
    }
    if (req.method === 'POST' && url.pathname.startsWith('/api/services/')) {
      const body = raw ? JSON.parse(raw) : {};
      serviceCalls.push({ path: url.pathname, body });
      return send(200, []);
    }
    if (req.method === 'GET' && url.pathname === '/repos/testowner/testrepo/releases/latest') {
      return send(200, {
        tag_name: 'v9.9.9',
        name: 'v9.9.9',
        html_url: 'https://github.com/testowner/testrepo/releases/tag/v9.9.9',
        body: 'Test release notes',
        published_at: new Date().toISOString(),
        assets: [
          { name: 'Jarvis-Setup-9.9.9.exe', size: 10, browser_download_url: 'https://example.invalid/Jarvis-Setup-9.9.9.exe' },
          { name: 'SHA256SUMS.txt', size: 10, browser_download_url: 'https://example.invalid/SHA256SUMS.txt' },
          { name: 'jarvis-server-9.9.9.zip', size: 10, browser_download_url: 'https://example.invalid/jarvis-server-9.9.9.zip' },
        ],
      });
    }
    if (req.method === 'GET' && url.pathname === '/api/update') {
      return send(200, { version: '0.1.0' });
    }
    send(404, { error: { message: 'mock upstream: not found' } });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  return {
    server,
    base: `http://127.0.0.1:${port}`,
    serviceCalls,
    chatRequests,
    close: () => new Promise((resolve) => server.close(resolve)),
  };
}
