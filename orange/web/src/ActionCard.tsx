import { useState } from 'react';
import { type Action, ApiError, api } from './api';

const ENDED: Record<string, string> = {
  confirmed: 'Confirmed',
  declined: 'Declined',
  expired: 'Expired: not confirmed within a day',
};

/** A critical call orange holds until the user says Confirm or Decline; each runs at most once. */
export function ActionCard({ action }: { action: Action }) {
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState<string | null>(null);
  const [done, setDone] = useState(false);

  const pending = action.status === 'pending' && !done;

  async function answer(kind: 'confirm' | 'decline') {
    if (busy || done) return;
    setBusy(true);
    try {
      const res = kind === 'confirm' ? await api.confirm(action.id) : await api.decline(action.id);
      setNote(res?.message ?? (kind === 'confirm' ? 'confirmed' : 'declined'));
      setDone(true);
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        setNote('This was already handled.');
        setDone(true);
      } else {
        setNote(e instanceof ApiError ? e.message : 'orange could not be reached; try again.');
        setBusy(false);
      }
    }
  }

  return (
    <div className={`action-card${pending ? '' : ' action-ended'}`}>
      <div className="action-label">Needs your confirmation</div>
      {/* Literal, never markdown: the summary carries the call's own arguments (steering-chats spec §7.4). */}
      <div className="action-summary">{action.summary}</div>
      {action.status === 'pending' ? (
        <div className="action-buttons">
          <button type="button" className="btn btn-primary" disabled={busy || done} onClick={() => answer('confirm')}>
            Confirm
          </button>
          <button type="button" className="btn" disabled={busy || done} onClick={() => answer('decline')}>
            Decline
          </button>
        </div>
      ) : (
        <div className="action-status">
          {ENDED[action.status] ?? action.status}
          {action.result ? `: ${action.result}` : ''}
        </div>
      )}
      {note && <div className="action-note" role="status">{note}</div>}
    </div>
  );
}
