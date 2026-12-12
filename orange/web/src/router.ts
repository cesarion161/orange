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

export function navigate(to: string, replace = false) {
  if (to === window.location.pathname) return;
  if (replace) window.history.replaceState(null, '', to);
  else window.history.pushState(null, '', to);
  listeners.forEach((l) => l());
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
