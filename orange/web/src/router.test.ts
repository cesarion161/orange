import { afterEach, describe, expect, it } from 'vitest';
import { afterSignIn, inAppTarget, toLogin } from './router';

afterEach(() => {
  window.history.replaceState(null, '', '/app/');
});

describe('sign-in keeps where the user was going', () => {
  it('a chat opened while signed out opens after sign-in', () => {
    window.history.replaceState(null, '', '/app/c/0193a4b2-7c1d-7e8f-9a0b-1c2d3e4f5a6b');

    toLogin();

    expect(window.location.pathname).toBe('/app/login');
    expect(window.location.search).toBe('');
    expect(window.location.hash).toBe('');
    afterSignIn();
    expect(window.location.pathname).toBe('/app/c/0193a4b2-7c1d-7e8f-9a0b-1c2d3e4f5a6b');
  });

  it('without a target sign-in lands on the list', () => {
    window.history.replaceState(null, '', '/app/login');

    afterSignIn();

    expect(window.location.pathname).toBe('/app/');
  });

  it('a second sign-out on the login page keeps the target', () => {
    window.history.replaceState(null, '', '/app/c/abc');
    toLogin();
    toLogin();

    afterSignIn();

    expect(window.location.pathname).toBe('/app/c/abc');
  });

  it('only in-app paths are targets', () => {
    expect(inAppTarget('/app/')).toBe('/app/');
    expect(inAppTarget('/app/c/abc-123')).toBe('/app/c/abc-123');
    expect(inAppTarget('/app/c/new')).toBe('/app/c/new');
    for (const bad of ['//evil.example/app/', 'https://evil.example/app/c/x', '/app/login', '/app/c/x/../../x',
      '/app/c/', '/other', '/app/c/a%2F..', 'javascript:alert(1)', '', null, undefined, 42, { next: '/app/' }]) {
      expect(inAppTarget(bad)).toBeNull();
    }
  });

  it('a forged target in history state is not followed', () => {
    window.history.replaceState({ next: '//evil.example/' }, '', '/app/login');

    afterSignIn();

    expect(window.location.pathname).toBe('/app/');
  });
});
