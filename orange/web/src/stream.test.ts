import { describe, expect, it } from 'vitest';
import type { ChatRow, Message, Thread } from './api';
import { initial, reduce } from './stream';

const CHAT = 'c1';

function thread(messages: Message[] = []): Thread {
  return {
    chat: { id: CHAT, title: 't', origin: 'user', status: 'active', item_kind: null, last_message_at: null },
    messages,
    actions: [],
    replying: false,
  };
}

function msg(id: string, author: Message['author'], body: string, status: Message['status'] = 'complete'): Message {
  return { id, chat_id: CHAT, author, body, status, created_at: '2026-12-11T10:00:00Z' };
}

function row(id: string, needs_you: boolean, urgency: string | null, at: string): ChatRow {
  return { id, title: id, origin: 'orange', needs_you, urgency, last_line: null, last_message_at: at };
}

describe('reduce', () => {
  it('chunks append to the streaming message', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('u1', 'user', 'hi'), msg('d1', 'assistant', '', 'streaming')]) });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'Hel' } });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'lo' } });
    // A chunk of another chat leaves this thread alone.
    s = reduce(s, { type: 'chunk', chunk: { chat_id: 'other', message_id: 'd1', text: '!!' } });

    expect(s.thread!.messages.map((m) => m.body)).toEqual(['hi', 'Hello']);
    expect(s.thread!.messages[1].status).toBe('streaming');
  });

  it('a chunk before its draft arrived starts the draft', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('u1', 'user', 'hi')]) });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'Hel' } });

    expect(s.thread!.messages).toHaveLength(2);
    expect(s.thread!.messages[1]).toMatchObject({ id: 'd1', author: 'assistant', body: 'Hel', status: 'streaming' });
  });

  it('message replaces its streaming draft', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('d1', 'assistant', '', 'streaming')]) });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'Hel' } });
    s = reduce(s, { type: 'message', message: msg('d1', 'assistant', 'Hello there', 'complete') });
    s = reduce(s, { type: 'message', message: msg('n1', 'orange', 'orange_status: 2 running') });

    expect(s.thread!.messages.map((m) => [m.id, m.body, m.status])).toEqual([
      ['d1', 'Hello there', 'complete'],
      ['n1', 'orange_status: 2 running', 'complete'],
    ]);
  });

  it('a finished message never goes back to streaming', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('d1', 'assistant', '', 'streaming')]) });
    s = reduce(s, { type: 'message', message: msg('d1', 'assistant', 'Hello there', 'complete') });
    // A late streaming upsert, a late chunk and a stale re-read all arrive after the final message.
    s = reduce(s, { type: 'message', message: msg('d1', 'assistant', 'Hel', 'streaming') });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'lo' } });
    s = reduce(s, { type: 'thread', thread: thread([msg('d1', 'assistant', 'Hel', 'streaming')]) });

    expect(s.thread!.messages).toEqual([msg('d1', 'assistant', 'Hello there', 'complete')]);
  });

  it('a failed message stays failed and takes no chunks', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('d1', 'assistant', 'Hel', 'failed')]) });
    s = reduce(s, { type: 'chunk', chunk: { chat_id: CHAT, message_id: 'd1', text: 'lo' } });
    s = reduce(s, { type: 'message', message: msg('d1', 'assistant', 'Hel', 'streaming') });

    expect(s.thread!.messages).toEqual([msg('d1', 'assistant', 'Hel', 'failed')]);
  });

  it('a re-read may still finish a streaming message', () => {
    let s = reduce(initial, { type: 'thread', thread: thread([msg('d1', 'assistant', 'Hel', 'streaming')]) });
    s = reduce(s, { type: 'thread', thread: thread([msg('d1', 'assistant', 'Hello', 'complete')]) });

    expect(s.thread!.messages).toEqual([msg('d1', 'assistant', 'Hello', 'complete')]);
  });

  it('list event reorders needs-you first', () => {
    const s = reduce(initial, {
      type: 'list',
      chats: [
        row('recent-new', false, null, '2026-12-11T12:00:00Z'),
        row('normal', true, 'normal', '2026-12-11T11:00:00Z'),
        row('recent-old', false, null, '2026-12-10T12:00:00Z'),
        row('urgent-old', true, 'urgent', '2026-12-09T12:00:00Z'),
        row('urgent-new', true, 'urgent', '2026-12-11T09:00:00Z'),
        row('critical', true, 'critical', '2026-12-01T09:00:00Z'),
      ],
    });

    expect(s.chats.map((c) => c.id)).toEqual([
      'critical', 'urgent-new', 'urgent-old', 'normal', 'recent-new', 'recent-old',
    ]);
  });

  it('an action is added once and then updated', () => {
    let s = reduce(initial, { type: 'thread', thread: thread() });
    const a = { id: 'a1', chat_id: CHAT, tool: 'orange_set', summary: 'set evidence', status: 'pending', result: null, created_at: 'x' };
    s = reduce(s, { type: 'action', action: a });
    s = reduce(s, { type: 'action', action: { ...a, status: 'confirmed' } });

    expect(s.thread!.actions).toEqual([{ ...a, status: 'confirmed' }]);
  });

  it('an audit entry is added once, updated when undone, and only to its own chat', () => {
    let s = reduce(initial, { type: 'thread', thread: thread() });
    const e = {
      id: 'e1', chat_id: CHAT, tool: 'orange_set', summary: 'set base-branch', provenance: 'typed' as const,
      status: 'done' as const, result: null, undoable: true, undo_result: null, created_at: 'x',
    };
    s = reduce(s, { type: 'audit', entry: e });
    s = reduce(s, { type: 'audit', entry: { ...e, status: 'undone', undoable: false } });
    s = reduce(s, { type: 'audit', entry: { ...e, id: 'e2', chat_id: 'another' } });

    expect(s.thread!.audit).toEqual([{ ...e, status: 'undone', undoable: false }]);
  });
});
