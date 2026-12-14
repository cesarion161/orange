import { type FormEvent, type KeyboardEvent, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { type Action, ApiError, type AuditEntry, type ChatRow, type Message as M, type Thread, api } from './api';
import { ActionCard } from './ActionCard';
import { AuditCard } from './AuditCard';
import { Message } from './Message';
import { linkProps, navigate } from './router';

/** The known answers of an item's chat: a chip sends its word as a message (typing it works too). */
export const QUICK_ANSWERS: Record<string, string[]> = {
  plan_approval: ['approve', 'drop'],
  project_proposed: ['confirm', 'ignore'],
  deploy_approval: ['approve', 'drop'],
};

type Card = { kind: 'action'; a: Action } | { kind: 'audit'; e: AuditEntry };
type Entry = { kind: 'message'; m: M } | Card;

/** Messages in the order orange gives them; each card (an action, an audit entry) after the messages written before it. */
export function timeline(messages: M[], actions: Action[], audit: AuditEntry[] = []): Entry[] {
  const at = (s: string) => {
    const t = Date.parse(s);
    return Number.isNaN(t) ? Infinity : t;
  };
  const created = (c: Card) => (c.kind === 'action' ? c.a.created_at : c.e.created_at);
  const left: Card[] = [
    ...actions.map((a): Card => ({ kind: 'action', a })),
    ...audit.map((e): Card => ({ kind: 'audit', e })),
  ].sort((x, y) => at(created(x)) - at(created(y)));
  const out: Entry[] = [];
  for (const m of messages) {
    while (left.length && at(created(left[0])) < at(m.created_at)) out.push(left.shift()!);
    out.push({ kind: 'message', m });
  }
  out.push(...left);
  return out;
}

interface Props {
  id: string;
  thread: Thread | null;
  row: ChatRow | undefined;
  /** Reads the thread again (also when the stream came back). */
  reload: () => Promise<void>;
  /** Shows a message orange took at once, before (or without) the stream's copy. */
  add: (m: M) => void;
}

export function ChatView({ id, thread, row, reload, add }: Props) {
  const isNew = id === 'new';
  const [text, setText] = useState('');
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [missing, setMissing] = useState(false);
  const bottom = useRef<HTMLDivElement>(null);
  const shown = thread && thread.chat.id === id ? thread : null;

  useEffect(() => {
    setMissing(false);
    setError(null);
    if (isNew) return;
    reload().catch((e) => {
      if (e instanceof ApiError && e.status === 404) setMissing(true);
      else if (!(e instanceof ApiError && e.status === 401)) setError('orange could not be reached.');
    });
  }, [id, isNew, reload]);

  const messages = shown?.messages ?? [];
  const actions = shown?.actions ?? [];
  const audit = shown?.audit ?? [];
  const lastBody = messages.length ? messages[messages.length - 1].body.length : 0;
  useLayoutEffect(() => {
    bottom.current?.scrollIntoView?.({ block: 'end' });
  }, [messages.length, actions.length, audit.length, lastBody]);

  const streaming = messages.some((m) => m.status === 'streaming');
  const kind = shown?.chat.item_kind ?? null;
  const open = row ? row.needs_you : true;
  const chips = kind && open ? QUICK_ANSWERS[kind] ?? [] : [];
  const title = row?.title ?? shown?.chat.title ?? (isNew ? 'New chat' : '');

  async function send(body: string, typed = true) {
    const t = body.trim();
    if (!t || sending) return;
    setSending(true);
    setError(null);
    try {
      if (isNew) {
        const chat = await api.start(t);
        if (typed) setText('');
        navigate(`/app/c/${encodeURIComponent(chat.id)}`, true);
      } else {
        add(await api.send(id, t));
        if (typed) setText('');
      }
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 401)) {
        setError(e instanceof ApiError ? e.message : 'orange could not be reached; your message was not sent.');
      }
    } finally {
      setSending(false);
    }
  }

  function submit(e: FormEvent) {
    e.preventDefault();
    void send(text);
  }

  function onKey(e: KeyboardEvent<HTMLTextAreaElement>) {
    // Enter sends on a keyboard; a phone's return key adds a line (it has the Send button).
    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing && window.matchMedia?.('(pointer: fine)').matches) {
      e.preventDefault();
      void send(text);
    }
  }

  async function stop() {
    try {
      await api.stop(id);
    } catch {
      setError('Could not stop the reply.');
    }
  }

  async function archive() {
    await api.archive(id).catch(() => undefined);
    navigate('/app/');
  }

  async function remove() {
    if (!window.confirm('Delete this chat and its messages?')) return;
    await api.remove(id).catch(() => undefined);
    navigate('/app/');
  }

  if (missing) {
    return (
      <main className="chat">
        <header className="chat-top"><a className="back" {...linkProps('/app/')} aria-label="Back">‹</a></header>
        <p className="empty">This chat is gone.</p>
      </main>
    );
  }

  return (
    <main className="chat">
      <header className="chat-top">
        <a className="back" {...linkProps('/app/')} aria-label="Back to chats">‹</a>
        <h1 className="chat-title">{title}</h1>
        {!isNew && (
          <details className="menu">
            <summary aria-label="Chat menu">⋯</summary>
            <div className="menu-items">
              <button type="button" onClick={archive}>Archive</button>
              <button type="button" className="danger" onClick={remove}>Delete</button>
            </div>
          </details>
        )}
      </header>

      <div className="thread">
        {isNew && <p className="empty">Ask orange anything: what is running, where to focus, or build something in a project.</p>}
        {timeline(messages, actions, audit).map((e) =>
          e.kind === 'message' ? <Message key={e.m.id} message={e.m} />
            : e.kind === 'action' ? <ActionCard key={e.a.id} action={e.a} />
              : <AuditCard key={e.e.id} entry={e.e} />)}
        <div ref={bottom} />
      </div>

      <div className="composer-wrap">
        {chips.length > 0 && (
          <div className="chips">
            {chips.map((c) => (
              <button key={c} type="button" className="chip" disabled={sending} onClick={() => send(c, false)}>{c}</button>
            ))}
          </div>
        )}
        {error && <p className="error" role="alert">{error}</p>}
        <form className="composer" onSubmit={submit}>
          <textarea
            rows={1}
            value={text}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={onKey}
            placeholder={isNew ? 'Ask orange…' : 'Reply, or ask anything…'}
            aria-label="Message"
          />
          {streaming && !isNew ? (
            <button type="button" className="btn btn-stop" onClick={stop} aria-label="Stop the reply">Stop</button>
          ) : null}
          <button type="submit" className="btn btn-primary" disabled={sending || !text.trim()}>Send</button>
        </form>
      </div>
    </main>
  );
}
