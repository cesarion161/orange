import { useState } from 'react';
import { type AuditEntry, ApiError, api } from './api';

const LABEL: Record<string, string> = {
  typed: 'Done from your message',
  confirmed: 'Done after your confirmation',
};

/**
 * A change to a project's setup that a chat made (base branch, done, a repo), as the audit log has it:
 * what it did, and an Undo that runs at most once. orange refuses an undo when something changed since.
 */
export function AuditCard({ entry }: { entry: AuditEntry }) {
  const [busy, setBusy] = useState(false);
  const [note, setNote] = useState<string | null>(null);
  const [done, setDone] = useState(false);

  async function undo() {
    if (busy || done) return;
    setBusy(true);
    try {
      const res = await api.undo(entry.id);
      setNote(res?.message ?? 'undone');
      setDone(true);
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        setNote(e.message || 'This cannot be undone any more.');
        setDone(true);
      } else {
        setNote(e instanceof ApiError ? e.message : 'orange could not be reached; try again.');
        setBusy(false);
      }
    }
  }

  const status = entry.status === 'undone' ? 'Undone' : entry.status === 'failed' ? 'Failed' : null;
  return (
    <div className={`action-card audit-card${entry.undoable && !done ? '' : ' action-ended'}`}>
      <div className="action-label">{LABEL[entry.provenance] ?? 'Done'}</div>
      {/* Literal, never markdown: the summary carries the call's own arguments. */}
      <div className="action-summary">{entry.summary}</div>
      {status && (
        <div className="action-status">
          {status}
          {entry.status === 'failed' && entry.result ? `: ${entry.result}` : ''}
        </div>
      )}
      {entry.undoable && (
        <div className="action-buttons">
          <button type="button" className="btn" disabled={busy || done} onClick={undo}>
            Undo
          </button>
        </div>
      )}
      {note && <div className="action-note" role="status">{note}</div>}
    </div>
  );
}
