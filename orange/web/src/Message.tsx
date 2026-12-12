import Markdown, { type Components } from 'react-markdown';
import type { Message as M } from './api';

// Markdown without raw HTML (no rehype-raw): an HTML tag in a message is shown as its text. An
// image is a link, never loaded by itself: a URL a reply writes could carry what the chat holds.
const components: Components = {
  a: ({ node: _node, ...props }) => <a {...props} target="_blank" rel="noopener noreferrer" />,
  img: ({ src, alt }) => (
    <a href={typeof src === 'string' ? src : undefined} target="_blank" rel="noopener noreferrer">
      {`[image${alt ? `: ${alt}` : ''}]`}
    </a>
  ),
};

export function Body({ text }: { text: string }) {
  return <Markdown components={components}>{text}</Markdown>;
}

// orange's notes of a reply's tool calls are worded like orange_tail's ("orange_status", "orange_plan
// shop: …"), and a confirmed action's line starts "done: ".
const TOOL_LINE = /^(orange_[a-z_]+\b|done: )/;

/** orange's own one-line notes (a tool it used, "done: …") are quiet lines, not bubbles. */
export function isToolLine(m: M): boolean {
  const body = m.body.trim();
  return m.author === 'orange' && !body.includes('\n') && TOOL_LINE.test(body);
}

export function Message({ message: m }: { message: M }) {
  if (isToolLine(m)) {
    return (
      <div className="tool-line">
        <Body text={m.body} />
      </div>
    );
  }
  const who = m.author === 'user' ? 'You' : 'orange';
  return (
    <div className={`msg msg-${m.author}${m.status === 'failed' ? ' msg-failed' : ''}`}>
      {m.author !== 'user' && <div className="av av-o" aria-hidden="true">O</div>}
      <div className="bubble">
        <span className="sr-only">{who}: </span>
        {m.body ? <Body text={m.body} /> : m.status === 'streaming' ? null : <p className="muted">(empty)</p>}
        {m.status === 'streaming' && <span className="cursor" aria-label="writing" />}
        {m.status === 'failed' && <div className="failed-note">This reply did not finish.</div>}
      </div>
    </div>
  );
}
