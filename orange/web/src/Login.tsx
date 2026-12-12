import { type FormEvent, useState } from 'react';
import { api } from './api';

/**
 * Paste orange's API token once. It goes to /app/api/login in the body and is forgotten: the field
 * is cleared, nothing keeps it, and what remains is the HttpOnly cookie orange set.
 */
export function Login({ onSignedIn }: { onSignedIn: () => void }) {
  const [token, setToken] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    const t = token.trim();
    setToken('');
    if (!t) return;
    setBusy(true);
    setError(null);
    try {
      if (await api.login(t)) onSignedIn();
      else setError("That is not orange's API token.");
    } catch {
      setError('orange could not be reached; try again.');
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="login">
      <div className="login-mark" aria-hidden="true">O</div>
      <h1>orange</h1>
      <form method="post" onSubmit={submit}>
        <label htmlFor="token">API token</label>
        <input
          id="token"
          type="password"
          autoComplete="current-password"
          autoCapitalize="off"
          autoCorrect="off"
          spellCheck={false}
          value={token}
          onChange={(e) => setToken(e.target.value)}
          placeholder="Paste orange's API token"
        />
        <button type="submit" className="btn btn-primary" disabled={busy || !token.trim()}>
          Sign in
        </button>
        {error && <p className="error" role="alert">{error}</p>}
      </form>
    </main>
  );
}
