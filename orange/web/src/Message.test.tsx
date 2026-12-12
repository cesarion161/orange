import { cleanup, render } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { Message as M } from './api';
import { Message } from './Message';

afterEach(cleanup);

function msg(author: M['author'], body: string): M {
  return { id: 'm1', chat_id: 'c1', author, body, status: 'complete', created_at: '2026-12-11T10:00:00Z' };
}

describe('Message', () => {
  it('renders html as text', () => {
    const { container } = render(<Message message={msg('assistant', '<img src=x onerror=alert(1)>')} />);

    expect(container.querySelector('img')).toBeNull();
    expect(container.textContent).toContain('<img src=x onerror=alert(1)>');
  });

  it('a markdown image loads nothing: it is a link to click', () => {
    const { container } = render(<Message message={msg('assistant', '![chart](https://evil.example/x.png?d=secret)')} />);

    expect(container.querySelector('img')).toBeNull();
    const a = container.querySelector('a')!;
    expect(a.getAttribute('href')).toBe('https://evil.example/x.png?d=secret');
    expect(a.getAttribute('rel')).toBe('noopener noreferrer');
  });

  it('renders markdown, and links open in a new tab without an opener', () => {
    const { container } = render(<Message message={msg('assistant', '**bold** and [docs](https://example.com)')} />);

    expect(container.querySelector('strong')?.textContent).toBe('bold');
    const a = container.querySelector('a')!;
    expect(a.getAttribute('href')).toBe('https://example.com');
    expect(a.getAttribute('target')).toBe('_blank');
    expect(a.getAttribute('rel')).toBe('noopener noreferrer');
  });

  it('a one-line orange note is a quiet tool line', () => {
    const { container } = render(<Message message={msg('orange', 'orange_status: 2 running')} />);

    expect(container.querySelector('.tool-line')).not.toBeNull();
  });

  it('a one-line question from orange stays a message', () => {
    const { container } = render(<Message message={msg('orange', 'Approve the plan for shop?')} />);

    expect(container.querySelector('.tool-line')).toBeNull();
    expect(container.querySelector('.msg-orange')).not.toBeNull();
  });
});
