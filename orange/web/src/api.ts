// The web app's view of orange's /app/api (AppApiController). Every call sends the session cookie
// (same origin only) and every write the X-Orange-Request header, which a cross-site form cannot
// set. A 401 means signed out: the listeners (the app) go to /app/login. Nothing here keeps,
// logs or puts in a URL the token or the session id: the cookie is HttpOnly, the page never sees it.

export type Author = 'user' | 'orange' | 'assistant';
export type MessageStatus = 'complete' | 'streaming' | 'failed';

export interface Message {
  id: string;
  chat_id: string;
  author: Author;
  body: string;
  status: MessageStatus;
  created_at: string;
  run_id?: string | null;
}

/** A row of the chat list. */
export interface ChatRow {
  id: string;
  title: string;
  origin: string;
  needs_you: boolean;
  urgency: string | null;
  last_line: string | null;
  last_message_at: string | null;
}

/** A chat as its thread shows it; item_kind is its attention item's kind while that is open. */
export interface Chat {
  id: string;
  title: string;
  origin: string;
  status: string;
  item_kind: string | null;
  last_message_at: string | null;
}

/** A critical steering call that waits for Confirm or Decline. */
export interface Action {
  id: string;
  chat_id: string;
  tool: string;
  summary: string;
  status: string;
  result: string | null;
  created_at: string;
}

/** A change a chat made to a project's setup, from the audit log; `undoable` shows the Undo button. */
export interface AuditEntry {
  id: string;
  chat_id: string | null;
  tool: string;
  summary: string;
  provenance: 'typed' | 'confirmed';
  status: 'done' | 'failed' | 'undone';
  result: string | null;
  undoable: boolean;
  undo_result: string | null;
  created_at: string;
}

export interface Thread {
  chat: Chat;
  messages: Message[];
  actions: Action[];
  audit?: AuditEntry[];
  replying: boolean;
}

export interface Chunk {
  chat_id: string;
  message_id: string;
  text: string;
}

export class ApiError extends Error {
  readonly status: number;
  readonly body: unknown;

  constructor(status: number, body: unknown) {
    super(typeof body === 'object' && body !== null && 'message' in body
      ? String((body as { message: unknown }).message)
      : typeof body === 'object' && body !== null && 'error' in body
        ? String((body as { error: unknown }).error)
        : `orange answered ${status}`);
    this.status = status;
    this.body = body;
  }
}

const signedOutListeners = new Set<() => void>();

/** Called on every 401; returns the unsubscribe. */
export function onSignedOut(listener: () => void): () => void {
  signedOutListeners.add(listener);
  return () => signedOutListeners.delete(listener);
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (method !== 'GET') headers['X-Orange-Request'] = '1';
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(path, {
    method,
    headers,
    credentials: 'same-origin',
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await res.text();
  let parsed: unknown = null;
  if (text) {
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = null;
    }
  }
  if (res.status === 401) signedOutListeners.forEach((l) => l());
  if (!res.ok) throw new ApiError(res.status, parsed);
  return parsed as T;
}

export const api = {
  get: <T>(path: string) => request<T>('GET', path),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body),
  del: <T>(path: string) => request<T>('DELETE', path),

  /** Signs in with the API token: true, or false when orange refused it. The token is not kept. */
  async login(token: string): Promise<boolean> {
    try {
      await request<void>('POST', '/app/api/login', { token });
      return true;
    } catch (e) {
      if (e instanceof ApiError && e.status === 403) return false;
      throw e;
    }
  },
  logout: () => request<void>('POST', '/app/api/logout'),
  me: () => request<{ signed_in: boolean; auth: string }>('GET', '/app/api/me'),

  chats: (archived = false) => request<ChatRow[]>('GET', `/app/api/chats?archived=${archived}`),
  thread: (id: string) => request<Thread>('GET', `/app/api/chats/${encodeURIComponent(id)}`),
  start: (text: string) => request<Chat>('POST', '/app/api/chats', { text }),
  send: (id: string, text: string) => request<Message>('POST', `/app/api/chats/${encodeURIComponent(id)}/messages`, { text }),
  stop: (id: string) => request<{ stopped: boolean }>('POST', `/app/api/chats/${encodeURIComponent(id)}/stop`),
  archive: (id: string) => request<void>('POST', `/app/api/chats/${encodeURIComponent(id)}/archive`),
  remove: (id: string) => request<void>('DELETE', `/app/api/chats/${encodeURIComponent(id)}`),
  confirm: (id: string) => request<{ message: string }>('POST', `/app/api/actions/${encodeURIComponent(id)}/confirm`),
  decline: (id: string) => request<{ message: string }>('POST', `/app/api/actions/${encodeURIComponent(id)}/decline`),
  undo: (id: string) => request<{ message: string }>('POST', `/app/api/audit/${encodeURIComponent(id)}/undo`),
};
