import type { ChatRow } from './api';
import { linkProps } from './router';
import { when } from './time';

const BADGE: Record<string, { label: string; cls: string }> = {
  critical: { label: 'critical', cls: 'badge-urgent' },
  urgent: { label: 'urgent', cls: 'badge-urgent' },
  normal: { label: 'waiting', cls: 'badge-wait' },
};

function Row({ chat }: { chat: ChatRow }) {
  const badge = chat.needs_you ? BADGE[chat.urgency ?? 'normal'] ?? BADGE.normal : null;
  const mine = chat.origin === 'user';
  return (
    <li>
      <a className="row" {...linkProps(`/app/c/${encodeURIComponent(chat.id)}`)}>
        <span className={`av ${mine ? 'av-y' : 'av-o'}`} aria-hidden="true">{mine ? 'Y' : 'O'}</span>
        <span className="row-main">
          <span className="row-title">
            <span className="row-title-text">{chat.title || 'New chat'}</span>
            {badge && <span className={`badge ${badge.cls}`}>{badge.label}</span>}
          </span>
          {chat.last_line && <span className="row-line">{chat.last_line}</span>}
        </span>
        <span className="row-when">{when(chat.last_message_at)}</span>
      </a>
    </li>
  );
}

/** The list: "+ New chat", then the chats that need the user, then the rest, newest first. */
export function ChatList({ chats, loaded, onSignOut }: { chats: ChatRow[]; loaded: boolean; onSignOut: () => void }) {
  const needs = chats.filter((c) => c.needs_you);
  const recent = chats.filter((c) => !c.needs_you);
  return (
    <main className="list">
      <header className="top">
        <h1>orange</h1>
        <a className="btn btn-primary btn-new" {...linkProps('/app/c/new')}>+ New chat</a>
      </header>
      {needs.length > 0 && (
        <section>
          <h2 className="sec">Needs you · {needs.length}</h2>
          <ul className="rows">{needs.map((c) => <Row key={c.id} chat={c} />)}</ul>
        </section>
      )}
      <section>
        <h2 className="sec">Recent</h2>
        {recent.length > 0
          ? <ul className="rows">{recent.map((c) => <Row key={c.id} chat={c} />)}</ul>
          : loaded && <p className="empty">{needs.length ? 'Nothing else yet.' : 'No chats yet. Start one: ask orange anything.'}</p>}
      </section>
      <footer className="foot">
        <button type="button" className="link" onClick={onSignOut}>Sign out</button>
      </footer>
    </main>
  );
}
