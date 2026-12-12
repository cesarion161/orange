// The page's state and how events change it. `reduce` is pure: the list as orange last sent it and
// the open thread, changed by what /app/api/stream says (message, chunk, action) and by what the
// page reads (list, thread). `connect` is the stream itself.

import type { Action, AuditEntry, ChatRow, Chunk, Message, Thread } from './api';

export interface State {
  chats: ChatRow[];
  chatsLoaded: boolean;
  thread: Thread | null;
}

export type Event =
  | { type: 'list'; chats: ChatRow[] }
  | { type: 'thread'; thread: Thread | null }
  | { type: 'message'; message: Message }
  | { type: 'chunk'; chunk: Chunk }
  | { type: 'action'; action: Action }
  | { type: 'audit'; entry: AuditEntry };

export const initial: State = { chats: [], chatsLoaded: false, thread: null };

const URGENCY_RANK: Record<string, number> = { critical: 0, urgent: 1, normal: 2 };

function time(at: string | null): number {
  const t = at ? Date.parse(at) : NaN;
  return Number.isNaN(t) ? 0 : t;
}

/** Needs you first (critical, urgent, normal, then newest), then the rest, newest first. */
export function order(chats: ChatRow[]): ChatRow[] {
  const rank = (c: ChatRow) => (c.needs_you ? URGENCY_RANK[c.urgency ?? 'normal'] ?? 2 : 3);
  return [...chats].sort((a, b) => rank(a) - rank(b) || time(b.last_message_at) - time(a.last_message_at));
}

/** A message that is complete or failed is final: nothing moves it back to streaming. */
function final(m: Message | undefined): boolean {
  return m !== undefined && m.status !== 'streaming';
}

function upsert<T extends { id: string }>(items: T[], item: T): T[] {
  const i = items.findIndex((x) => x.id === item.id);
  if (i < 0) return [...items, item];
  const next = items.slice();
  next[i] = item;
  return next;
}

export function reduce(state: State, event: Event): State {
  switch (event.type) {
    case 'list':
      return { ...state, chats: order(event.chats), chatsLoaded: true };
    case 'thread': {
      const incoming = event.thread;
      if (!incoming) return { ...state, thread: null };
      // Chunks are never stored: a re-read mid-reply keeps the text this page already streamed.
      const old = state.thread?.chat.id === incoming.chat.id ? state.thread.messages : [];
      const messages = incoming.messages.map((m) => {
        const mine = old.find((o) => o.id === m.id);
        if (m.status !== 'streaming' || !mine) return m;
        // A re-read read before the reply ended: what this page already has as final stays.
        if (final(mine)) return mine;
        return mine.body.length > m.body.length ? { ...m, body: mine.body } : m;
      });
      return { ...state, thread: { ...incoming, messages } };
    }
    case 'message': {
      const t = state.thread;
      if (!t || t.chat.id !== event.message.chat_id) return state;
      const mine = t.messages.find((m) => m.id === event.message.id);
      if (event.message.status === 'streaming' && final(mine)) return state;
      return { ...state, thread: { ...t, messages: upsert(t.messages, event.message) } };
    }
    case 'chunk': {
      const t = state.thread;
      const c = event.chunk;
      if (!t || t.chat.id !== c.chat_id) return state;
      const draft = t.messages.find((m) => m.id === c.message_id);
      if (final(draft)) return state;
      const next: Message = draft
        ? { ...draft, body: draft.body + c.text }
        : { id: c.message_id, chat_id: c.chat_id, author: 'assistant', body: c.text, status: 'streaming', created_at: new Date().toISOString() };
      return { ...state, thread: { ...t, messages: upsert(t.messages, next) } };
    }
    case 'action': {
      const t = state.thread;
      if (!t || t.chat.id !== event.action.chat_id) return state;
      return { ...state, thread: { ...t, actions: upsert(t.actions, event.action) } };
    }
    case 'audit': {
      const t = state.thread;
      if (!t || t.chat.id !== event.entry.chat_id) return state;
      return { ...state, thread: { ...t, audit: upsert(t.audit ?? [], event.entry) } };
    }
  }
}

export interface StreamHandlers {
  /** A stream event for the reducer. */
  event(e: Event): void;
  /** The list changed: read it again. */
  listChanged(chatId: string | null): void;
  /** The stream came back after a break: read again what the page shows (there is no replay). */
  resync(): void;
  /** The stream cannot open: maybe signed out. */
  broken(): void;
}

/** Opens /app/api/stream; close the result to end it. */
export function connect(h: StreamHandlers): () => void {
  let source: EventSource | null = null;
  let opened = false;
  let closed = false;
  let retry: ReturnType<typeof setTimeout> | undefined;

  const parse = (e: MessageEvent) => {
    try {
      return JSON.parse(e.data);
    } catch {
      return null;
    }
  };

  const open = () => {
    if (closed) return;
    const s = new EventSource('/app/api/stream');
    source = s;
    s.onopen = () => {
      if (opened) h.resync();
      opened = true;
    };
    s.onerror = () => {
      // The browser retries by itself unless the answer was not a stream (401, 403, 5xx page).
      if (s.readyState === EventSource.CLOSED && !closed) {
        h.broken();
        retry = setTimeout(open, 5000);
      }
    };
    s.addEventListener('list', (e) => {
      const d = parse(e as MessageEvent);
      h.listChanged(d?.chat_id ?? null);
    });
    s.addEventListener('message', (e) => {
      const d = parse(e as MessageEvent);
      if (d) h.event({ type: 'message', message: d });
    });
    s.addEventListener('chunk', (e) => {
      const d = parse(e as MessageEvent);
      if (d) h.event({ type: 'chunk', chunk: d });
    });
    s.addEventListener('action', (e) => {
      const d = parse(e as MessageEvent);
      if (d) h.event({ type: 'action', action: d });
    });
    s.addEventListener('audit', (e) => {
      const d = parse(e as MessageEvent);
      if (d) h.event({ type: 'audit', entry: d });
    });
  };

  open();
  return () => {
    closed = true;
    clearTimeout(retry);
    source?.close();
  };
}
