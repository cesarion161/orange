import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Message, Thread } from './api';
import { ChatView, timeline } from './ChatView';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

function thread(item_kind: string | null): Thread {
  return {
    chat: { id: 'c1', title: 'Approve plan: CSV export', origin: 'orange', status: 'active', item_kind, last_message_at: null },
    messages: [{ id: 'm1', chat_id: 'c1', author: 'orange', body: 'Plan for shop:\n1. Export', status: 'complete', created_at: '2026-12-11T10:00:00Z' }],
    actions: [],
    replying: false,
  };
}

describe('ChatView', () => {
  it('a plan approval offers its answers as chips, and a chip sends its word', async () => {
    const sent: Message = { id: 'm2', chat_id: 'c1', author: 'user', body: 'approve', status: 'complete', created_at: '2026-12-11T10:01:00Z' };
    const fetch = vi.fn(async () => new Response(JSON.stringify(sent), { status: 200 }));
    vi.stubGlobal('fetch', fetch);
    const add = vi.fn();
    render(<ChatView id="c1" thread={thread('plan_approval')} row={undefined} reload={async () => {}} add={add} />);

    expect(screen.getByRole('button', { name: 'drop' })).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'approve' }));

    await waitFor(() => expect(add).toHaveBeenCalledWith(sent));
    const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/app/api/chats/c1/messages');
    expect(JSON.parse(String(init.body))).toEqual({ text: 'approve' });
  });

  it('no chips once the item no longer needs you, nor for a chat without one', () => {
    const row = { id: 'c1', title: 't', origin: 'orange', needs_you: false, urgency: null, last_line: null, last_message_at: null };
    const { rerender } = render(<ChatView id="c1" thread={thread('project_proposed')} row={row} reload={async () => {}} add={() => {}} />);
    expect(screen.queryByRole('button', { name: 'confirm' })).toBeNull();

    rerender(<ChatView id="c1" thread={thread(null)} row={undefined} reload={async () => {}} add={() => {}} />);
    expect(screen.queryByRole('button', { name: 'approve' })).toBeNull();
  });

  it('a project proposal offers confirm and ignore', () => {
    render(<ChatView id="c1" thread={thread('project_proposed')} row={undefined} reload={async () => {}} add={() => {}} />);

    expect(screen.getByRole('button', { name: 'confirm' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'ignore' })).toBeTruthy();
  });

  it('a deploy approval offers approve and drop (approve still asks for the Confirm card)', () => {
    render(<ChatView id="c1" thread={thread('deploy_approval')} row={undefined} reload={async () => {}} add={() => {}} />);

    expect(screen.getByRole('button', { name: 'approve' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'drop' })).toBeTruthy();
  });

  it('an action card follows the messages written before it', () => {
    const m = (id: string, at: string): Message => ({ id, chat_id: 'c1', author: 'user', body: id, status: 'complete', created_at: at });
    const a = { id: 'a1', chat_id: 'c1', tool: 'orange_set', summary: 's', status: 'pending', result: null, created_at: '2026-12-11T10:00:01.5Z' };

    const order = timeline([m('m1', '2026-12-11T10:00:01Z'), m('m2', '2026-12-11T10:00:02Z')], [a])
      .map((e) => (e.kind === 'message' ? e.m.id : e.kind === 'action' ? e.a.id : e.e.id));

    expect(order).toEqual(['m1', 'a1', 'm2']);
  });

  it('audit cards take their place among messages and actions', () => {
    const m = (id: string, at: string): Message => ({ id, chat_id: 'c1', author: 'user', body: id, status: 'complete', created_at: at });
    const a = { id: 'a1', chat_id: 'c1', tool: 'orange_set', summary: 's', status: 'pending', result: null, created_at: '2026-12-11T10:00:03Z' };
    const e = {
      id: 'e1', chat_id: 'c1', tool: 'orange_set', summary: 's', provenance: 'typed' as const, status: 'done' as const,
      result: null, undoable: true, undo_result: null, created_at: '2026-12-11T10:00:01.5Z',
    };

    const order = timeline([m('m1', '2026-12-11T10:00:01Z'), m('m2', '2026-12-11T10:00:02Z')], [a], [e])
      .map((x) => (x.kind === 'message' ? x.m.id : x.kind === 'action' ? x.a.id : x.e.id));

    expect(order).toEqual(['m1', 'e1', 'm2', 'a1']);
  });
});
