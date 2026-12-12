// A router of three routes is a few lines: /app/ (the list), /app/c/<id> (a chat; "new" starts one)
// and /app/login. Anything else under /app/ shows the list.
import { useEffect, useState } from 'react';

export type Route = { name: 'list' } | { name: 'chat'; id: string } | { name: 'login' };

export function parse(path: string): Route {
  if (path === '/app/login') return { name: 'login' };
  const m = /^\/app\/c\/([^/]+)\/?$/.exec(path);
  if (m) return { name: 'chat', id: decodeURIComponent(m[1]) };
  return { name: 'list' };
}

const listeners = new Set<() => void>();

export function navigate(to: string, replace = false, state: unknown = null) {
  if (to === window.location.pathname) return;
  if (replace) window.history.replaceState(state, '', to);
  else window.history.pushState(state, '', to);
  listeners.forEach((l) => l());
}

const LOGIN = '/app/login';

/**
 * Where sign-in may go back to: the list or a chat, as a path of this app. Anything else (another
 * site, a protocol-relative or absolute URL, the login page, a path with dots or encoded slashes) is null.
 */
export function inAppTarget(path: unknown): string | null {
  if (typeof path !== 'string') return null;
  if (path === '/app/') return path;
  return /^\/app\/c\/[A-Za-z0-9-]+\/?$/.test(path) ? path : null;
}

/**
 * Signed out: to the login page, remembering in this history entry's state (never in the URL) the
 * chat the user was opening, e.g. from a push. On the login page already, the target stays.
 */
export function toLogin() {
  const here = window.location.pathname;
  if (here === LOGIN) return;
  navigate(LOGIN, true, { next: inAppTarget(here) });
}

/** Signed in: back where the user was going, else the list. */
export function afterSignIn() {
  const state = window.history.state as { next?: unknown } | null;
  navigate(inAppTarget(state?.next) ?? '/app/', true);
}

export function useRoute(): Route {
  const [path, setPath] = useState(window.location.pathname);
  useEffect(() => {
    const update = () => setPath(window.location.pathname);
    listeners.add(update);
    window.addEventListener('popstate', update);
    return () => {
      listeners.delete(update);
      window.removeEventListener('popstate', update);
    };
  }, []);
  return parse(path);
}

/** A link that moves within the app without a page load. */
export function linkProps(to: string) {
  return {
    href: to,
    onClick: (e: React.MouseEvent) => {
      if (e.metaKey || e.ctrlKey || e.shiftKey || e.button !== 0) return;
      e.preventDefault();
      navigate(to);
    },
  };
}
