import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, onSignedOut } from './api';

afterEach(() => vi.unstubAllGlobals());

describe('api', () => {
  it('a GET sends the cookie but no request header', async () => {
    const fetch = vi.fn(async () => new Response('[]', { status: 200 }));
    vi.stubGlobal('fetch', fetch);

    await api.get('/app/api/chats');

    const [, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
    expect(init.credentials).toBe('same-origin');
    expect(new Headers(init.headers).has('X-Orange-Request')).toBe(false);
  });

  it('a 401 signs out', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 401 })));
    const signedOut = vi.fn();
    const stop = onSignedOut(signedOut);

    await expect(api.post('/app/api/chats', { text: 'hi' })).rejects.toThrow();

    expect(signedOut).toHaveBeenCalledTimes(1);
    stop();
  });
});
