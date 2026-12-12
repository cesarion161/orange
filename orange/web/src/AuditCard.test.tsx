import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { AuditEntry } from './api';
import { AuditCard } from './AuditCard';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

const entry: AuditEntry = {
  id: 'e1', chat_id: 'c1', tool: 'orange_set', summary: 'set base-branch of project "web" to "**develop**"',
  provenance: 'typed', status: 'done', result: 'set base-branch', undoable: true, undo_result: null,
  created_at: '2026-12-12T10:00:00Z',
};

function respond(status: number, body: unknown) {
  const fetch = vi.fn(async () => new Response(JSON.stringify(body), {
    status, headers: { 'Content-Type': 'application/json' },
  }));
  vi.stubGlobal('fetch', fetch);
  return fetch;
}

describe('AuditCard', () => {
  it('says it came from the user\'s message and shows the summary literally', () => {
    render(<AuditCard entry={entry} />);
    expect(screen.getByText('Done from your message')).toBeTruthy();
    expect(screen.getByText('set base-branch of project "web" to "**develop**"')).toBeTruthy();
  });

  it('Undo posts once', async () => {
    const fetch = respond(200, { message: 'undone: set base-branch' });
    render(<AuditCard entry={entry} />);
    const undo = screen.getByRole('button', { name: 'Undo' });

    fireEvent.click(undo);
    fireEvent.click(undo);

    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('undone: set base-branch'));
    expect((undo as HTMLButtonElement).disabled).toBe(true);
    expect(fetch).toHaveBeenCalledTimes(1);
    const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/app/api/audit/e1/undo');
    expect(init.method).toBe('POST');
    expect(new Headers(init.headers).get('X-Orange-Request')).toBe('1');
  });

  it('a refused undo says why', async () => {
    respond(409, { message: 'could not undo: it changed since' });
    render(<AuditCard entry={entry} />);

    fireEvent.click(screen.getByRole('button', { name: 'Undo' }));

    await waitFor(() => expect(screen.getByRole('status').textContent).toBe('could not undo: it changed since'));
  });

  it('no Undo when there is nothing to undo', () => {
    render(<AuditCard entry={{ ...entry, status: 'undone', undoable: false, provenance: 'confirmed' }} />);
    expect(screen.queryByRole('button', { name: 'Undo' })).toBeNull();
    expect(screen.getByText('Done after your confirmation')).toBeTruthy();
    expect(screen.getByText('Undone')).toBeTruthy();
  });
});
