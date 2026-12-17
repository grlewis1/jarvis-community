import { safeErrorText } from './util.mjs';

/**
 * A Home Assistant write requested by the model is turned into a proposal. The
 * action only runs when the owner approves it in the HUD or on their phone.
 */
export function requestHomeService({ store, home, input, source = 'chat' }) {
  const clean = home.validateServiceInput(input);
  const question = `May I run ${clean.domain}.${clean.service} on ${Array.isArray(clean.entity_id) ? clean.entity_id.join(', ') : clean.entity_id}?`;
  const proposal = store.createProposal({
    question,
    source,
    action: { type: 'ha_service', ...clean },
  });
  const notification = store.addNotification({
    title: 'JARVIS · approval needed',
    message: question,
    open: '/',
    actions: [
      { id: 'accept', label: 'Approve' },
      { id: 'decline', label: 'Decline' },
    ],
    kind: 'approval',
    key: `proposal:${proposal.id}`,
    proposalId: proposal.id,
  });
  store.audit({ actor: source, action: 'approval.requested', target: proposal.id, outcome: 'pending' });
  return { proposal, notification };
}

export async function resolveProposal({ store, home, id, decision, actor = 'owner' }) {
  const existing = store.getProposal(id);
  if (!existing) return { ok: false, status: 404, error: 'That approval request no longer exists.' };
  if (existing.status !== 'pending') {
    return { ok: false, status: 409, error: `That request was already ${existing.status}.`, text: `That request was already ${existing.status}.` };
  }
  if (decision === 'decline') {
    store.resolveProposal(id, 'decline', 'Declined by the owner.');
    store.audit({ actor, action: 'approval.declined', target: id, outcome: 'declined' });
    return { ok: true, text: 'Declined.' };
  }
  const action = existing.action || {};
  if (action.type === 'ha_service') {
    try {
      const result = await home.callService({
        domain: action.domain,
        service: action.service,
        entity_id: action.entity_id,
        data: action.data,
      });
      store.resolveProposal(id, 'accept', result.text);
      store.audit({ actor, action: 'approval.accepted', target: id, outcome: 'done' });
      store.addNotification({
        title: 'JARVIS · done',
        message: result.text,
        open: '/',
        actions: [],
        kind: 'info',
        key: `proposal:${id}:done`,
      });
      return { ok: true, text: result.text };
    } catch (e) {
      const text = safeErrorText(e, [home?.['token']]);
      store.resolveProposal(id, 'accept', `Failed: ${text}`);
      store.audit({ actor, action: 'approval.accepted', target: id, outcome: 'failed' });
      store.addNotification({
        title: 'JARVIS · action failed',
        message: text,
        open: '/',
        actions: [],
        kind: 'error',
        key: `proposal:${id}:failed`,
      });
      return { ok: false, status: 502, error: text, text };
    }
  }
  store.resolveProposal(id, 'accept', 'Unsupported action.');
  return { ok: false, status: 400, error: 'That approval cannot be carried out by this edition.' };
}
