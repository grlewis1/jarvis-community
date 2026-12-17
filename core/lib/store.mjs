import fs from 'node:fs';
import path from 'node:path';
import {
  appendJsonl, ensureDir, nowIso, randomId, readJson, writeJsonPrivate,
} from './util.mjs';

const MAX_NOTIFICATIONS = 200;
const MAX_TASKS = 150;
const MAX_CONVERSATION = 60;
const MAX_FACTS = 500;
const MAX_PROPOSALS = 200;

function file(runtime, name) {
  return path.join(runtime.dataDir, name);
}

export function createStore(runtime) {
  ensureDir(runtime.dataDir);
  const paths = {
    conversations: file(runtime, 'conversations.json'),
    memory: file(runtime, 'memory.json'),
    tasks: file(runtime, 'tasks.json'),
    proposals: file(runtime, 'proposals.json'),
    notifications: file(runtime, 'notifications.json'),
    audit: file(runtime, 'audit.jsonl'),
    pairing: file(runtime, 'pairing.json'),
  };
  const conversations = readJson(paths.conversations, { sessions: {} });
  const memory = readJson(paths.memory, { facts: [] });
  const tasksData = readJson(paths.tasks, { tasks: [], runnerSeenAt: null, runnerHost: null });
  const proposals = readJson(paths.proposals, { items: [] });
  const notifications = readJson(paths.notifications, { items: [] });
  const pairing = readJson(paths.pairing, { codes: [] });
  const listeners = new Set();
  let notificationSeq = notifications.items.reduce((max, n) => {
    const nMatch = String(n.id || '').match(/^n_(\d+)_/);
    return nMatch ? Math.max(max, Number(nMatch[1])) : max;
  }, 0);

  function saveConversations() {
    writeJsonPrivate(paths.conversations, conversations);
  }
  function saveMemory() {
    writeJsonPrivate(paths.memory, memory);
  }
  function saveTasks() {
    writeJsonPrivate(paths.tasks, tasksData);
  }
  function saveProposals() {
    writeJsonPrivate(paths.proposals, proposals);
  }
  function saveNotifications() {
    notifications.items = notifications.items.slice(-MAX_NOTIFICATIONS);
    writeJsonPrivate(paths.notifications, notifications);
  }
  function savePairing() {
    writeJsonPrivate(paths.pairing, pairing);
  }

  function audit(record) {
    appendJsonl(paths.audit, {
      ts: nowIso(),
      actor: 'jarvis',
      action: 'event',
      target: '',
      outcome: '',
      ...record,
    });
    try {
      const stat = fs.statSync(paths.audit);
      if (stat.size > 2 * 1024 * 1024) {
        const lines = fs.readFileSync(paths.audit, 'utf8').trim().split('\n').slice(-1500);
        fs.writeFileSync(paths.audit, lines.join('\n') + '\n', 'utf8');
      }
    } catch {
      // ignore
    }
  }

  function getConversation(session = 'main') {
    const list = conversations.sessions[session] || [];
    return Array.isArray(list) ? list : [];
  }
  function setConversation(session, messages) {
    conversations.sessions[session] = messages
      .filter((m) => m && (m.role === 'user' || m.role === 'assistant') && typeof m.content === 'string' && m.content.trim())
      .map((m) => ({ role: m.role, content: m.content }))
      .slice(-MAX_CONVERSATION);
    saveConversations();
  }

  function listFacts() {
    return memory.facts.map((f) => ({ ...f }));
  }
  function addFact(text) {
    const clean = String(text || '').replace(/\s+/g, ' ').trim().slice(0, 500);
    if (!clean) throw new Error('Fact text is empty');
    const existing = memory.facts.find((f) => f.text.toLowerCase() === clean.toLowerCase());
    if (existing) return { ...existing, duplicate: true };
    const fact = { id: randomId('m'), text: clean, createdAt: nowIso() };
    memory.facts.push(fact);
    memory.facts = memory.facts.slice(-MAX_FACTS);
    saveMemory();
    return fact;
  }
  function removeFact(id) {
    const before = memory.facts.length;
    memory.facts = memory.facts.filter((f) => f.id !== id);
    if (memory.facts.length !== before) saveMemory();
    return memory.facts.length !== before;
  }

  function notificationsForResponse(items) {
    return items.map((n) => ({
      id: n.id,
      title: n.title,
      message: n.message,
      open: n.open || '',
      actions: n.actions || [],
      kind: n.kind || 'info',
      key: n.key || '',
      taskId: n.taskId || null,
      proposalId: n.proposalId || null,
      createdAt: n.createdAt,
    }));
  }
  function addNotification(input) {
    notificationSeq += 1;
    const item = {
      id: `n_${notificationSeq}_${nowIso().replace(/\D/g, '').slice(-8)}`,
      title: String(input.title || 'JARVIS').slice(0, 80),
      message: String(input.message || '').slice(0, 1200),
      open: input.open || '',
      actions: Array.isArray(input.actions) ? input.actions.slice(0, 4).map((a) => ({
        id: String(a.id || '').slice(0, 40), label: String(a.label || a.id || '').slice(0, 40),
      })) : [],
      kind: input.kind || 'info',
      key: input.key || '',
      taskId: input.taskId || null,
      proposalId: input.proposalId || null,
      createdAt: nowIso(),
    };
    notifications.items.push(item);
    saveNotifications();
    for (const listener of listeners) {
      try {
        listener(item);
      } catch {
        // a dead SSE subscriber must not affect the rest
      }
    }
    return item;
  }
  function listNotifications(limit = 50) {
    return notifications.items.slice(-Math.max(1, Math.min(200, Number(limit) || 50))).reverse();
  }
  function getNotification(id) {
    return notifications.items.find((n) => n.id === id) || null;
  }
  function subscribeNotifications(listener) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  }

  function createTask({ text, source = 'chat', session = 'main' }) {
    const clean = String(text || '').trim().slice(0, 4000);
    if (!clean) throw new Error('Task text is empty');
    const task = {
      id: randomId('t'),
      text: clean,
      status: 'queued',
      source,
      session,
      createdAt: nowIso(),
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
    tasksData.tasks.push(task);
    tasksData.tasks = tasksData.tasks.slice(-MAX_TASKS);
    saveTasks();
    return task;
  }
  function listTasks(limit = 50) {
    return tasksData.tasks.slice(-Math.max(1, Math.min(150, Number(limit) || 50))).reverse();
  }
  function getTask(id) {
    return tasksData.tasks.find((t) => t.id === id) || null;
  }
  function updateTask(id, patch) {
    const task = getTask(id);
    if (!task) return null;
    Object.assign(task, patch);
    saveTasks();
    return task;
  }
  function claimTask(id, host) {
    const task = getTask(id);
    if (!task || task.status !== 'queued') return null;
    task.status = 'running';
    task.startedAt = nowIso();
    task.runnerHost = String(host || '').slice(0, 100) || null;
    task.activity = { title: 'claimed', detail: 'A runner picked up the job.', at: nowIso() };
    saveTasks();
    return task;
  }
  function noteTask(id, { title, detail } = {}) {
    const task = getTask(id);
    if (!task) return null;
    const note = {
      at: nowIso(),
      title: String(title || '').slice(0, 120),
      detail: String(detail || '').slice(0, 500),
    };
    task.activity = note;
    task.progress.push(note);
    task.progress = task.progress.slice(-100);
    saveTasks();
    return task;
  }
  function transcriptTask(id, text) {
    const task = getTask(id);
    if (!task) return null;
    task.transcript = (task.transcript + '\n' + String(text || '')).trim().slice(-20000);
    saveTasks();
    return task;
  }
  function finishTask(id, { status, result, error }) {
    const task = getTask(id);
    if (!task) return null;
    if (task.status === 'cancelled') {
      task.cancelRequested = false;
      saveTasks();
      return task;
    }
    const finals = ['done', 'failed', 'cancelled'];
    task.status = finals.includes(status) ? status : 'failed';
    task.completedAt = nowIso();
    task.result = result == null ? null : String(result).slice(0, 20000);
    task.error = error == null ? null : String(error).slice(0, 4000);
    task.progress = task.progress || [];
    saveTasks();
    return task;
  }
  function cancelTask(id) {
    const task = getTask(id);
    if (!task) return { task: null, already: false };
    if (task.status === 'cancelled') return { task, already: true };
    if (task.status === 'queued' || task.status === 'running') {
      task.status = 'cancelled';
      task.cancelRequested = true;
      task.completedAt = nowIso();
      saveTasks();
      return { task, already: false };
    }
    return { task, already: true };
  }
  function markRunnerSeen(host) {
    tasksData.runnerSeenAt = nowIso();
    tasksData.runnerHost = String(host || '').slice(0, 100) || tasksData.runnerHost;
    saveTasks();
  }
  function queuedTasks() {
    return tasksData.tasks.filter((t) => t.status === 'queued');
  }
  function runningTasks() {
    return tasksData.tasks.filter((t) => t.status === 'running');
  }
  function progressView(model = '') {
    const running = runningTasks();
    const queued = queuedTasks();
    const queue = [...running, ...queued].slice(0, 30).map((t) => ({
      id: t.id,
      text: t.text,
      status: t.status,
      startedAt: t.startedAt,
      elapsedSec: t.startedAt ? Math.max(0, Math.floor((Date.now() - new Date(t.startedAt).getTime()) / 1000)) : 0,
      activity: t.activity || null,
    }));
    return {
      ok: true,
      queue,
      counts: { queued: queued.length, running: running.length },
      agent: { model: model || '', context: null },
      runnerSeenAt: tasksData.runnerSeenAt || null,
    };
  }

  function createProposal({ question, source = 'jarvis', action }) {
    const item = {
      id: randomId('p'),
      question: String(question || 'May I do that?').slice(0, 500),
      source,
      action,
      status: 'pending',
      createdAt: nowIso(),
      resolvedAt: null,
      result: null,
    };
    proposals.items.push(item);
    proposals.items = proposals.items.slice(-MAX_PROPOSALS);
    saveProposals();
    return item;
  }
  function getProposal(id) {
    return proposals.items.find((p) => p.id === id) || null;
  }
  function pendingProposals() {
    return proposals.items.filter((p) => p.status === 'pending');
  }
  function listProposals(limit = 50) {
    return proposals.items.slice(-Math.max(1, Math.min(200, Number(limit) || 50))).reverse();
  }
  function resolveProposal(id, decision, result = null) {
    const item = getProposal(id);
    if (!item) return { item: null, state: 'missing' };
    if (item.status !== 'pending') return { item, state: 'already' };
    item.status = decision === 'accept' ? 'accepted' : 'declined';
    item.resolvedAt = nowIso();
    item.result = result == null ? null : String(result).slice(0, 1000);
    saveProposals();
    return { item, state: 'resolved' };
  }

  function createPairingCode() {
    const now = Date.now();
    pairing.codes = (pairing.codes || []).filter((c) => c.expiresAt > now);
    return pairing;
  }
  function prunePairing() {
    const now = Date.now();
    pairing.codes = (pairing.codes || []).filter((c) => c.expiresAt > now);
  }
  function savePairingCodes() {
    prunePairing();
    savePairing();
  }

  return {
    paths,
    audit,
    getConversation,
    setConversation,
    listFacts,
    addFact,
    removeFact,
    addNotification,
    listNotifications,
    getNotification,
    notificationsForResponse,
    subscribeNotifications,
    createTask,
    listTasks,
    getTask,
    updateTask,
    claimTask,
    noteTask,
    transcriptTask,
    finishTask,
    cancelTask,
    markRunnerSeen,
    queuedTasks,
    runningTasks,
    progressView,
    createProposal,
    getProposal,
    pendingProposals,
    listProposals,
    resolveProposal,
    createPairingCode,
    prunePairing,
    savePairingCodes,
  };
}
