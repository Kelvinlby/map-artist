import { browserSupportsWebAuthn, startAuthentication } from '@simplewebauthn/browser';
import { useCallback, useEffect, useState, type FormEvent } from 'react';
import type { Me } from '../shared/website-api.ts';
import { api, errorText, setSignedOutHandler } from './api.ts';
import { BrandMark, Icon, Spinner, ThemeSwitch, ToastHost } from './components/ui.tsx';
import { useLive } from './live.ts';
import { AccountPage } from './pages/Account.tsx';
import { AgentsPage } from './pages/Agents.tsx';
import { ConvertPage } from './pages/Convert.tsx';
import { QueuePage } from './pages/Queue.tsx';
import { UsersPage } from './pages/Users.tsx';

type Route = 'agents' | 'queue' | 'convert' | 'users' | 'account';
const ROUTES: Route[] = ['agents', 'queue', 'convert', 'users', 'account'];

function routeFromHash(): Route {
  const r = location.hash.replace(/^#\/?/, '') as Route;
  return ROUTES.includes(r) ? r : 'agents';
}

export function App() {
  const [me, setMe] = useState<Me | null | undefined>(undefined);

  useEffect(() => {
    setSignedOutHandler(() => setMe(null));
    api.me().then(setMe, () => setMe(null));
  }, []);

  if (me === undefined) {
    return <div className="login-wrap"><Spinner /></div>;
  }
  return (
    <>
      {me ? <Shell me={me} onSignedOut={() => setMe(null)} /> : <Login onSignedIn={setMe} />}
      <ToastHost />
    </>
  );
}

function Shell({ me, onSignedOut }: { me: Me; onSignedOut: () => void }) {
  const [route, setRoute] = useState<Route>(routeFromHash);
  const live = useLive(true);
  const admin = me.role === 'admin';

  useEffect(() => {
    const on = () => setRoute(routeFromHash());
    addEventListener('hashchange', on);
    return () => removeEventListener('hashchange', on);
  }, []);

  const go = (r: Route) => {
    location.hash = `/${r}`;
  };
  const logout = async () => {
    try {
      await api.logout();
    } finally {
      onSignedOut();
    }
  };

  const nav: { r: Route; label: string; icon: string; admin?: boolean }[] = [
    { r: 'agents', label: 'Agents', icon: 'agents' },
    { r: 'queue', label: 'Queue', icon: 'queue' },
    { r: 'convert', label: 'New map art', icon: 'convert' },
  ];
  const page = route === 'users' && !admin ? 'agents' : route;

  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="brand"><BrandMark /> MapArtist</div>
        <div className="nav-section">Build</div>
        {nav.map((n) => (
          <button key={n.r} className={`nav-item ${page === n.r ? 'active' : ''}`} onClick={() => go(n.r)}>
            <Icon name={n.icon} /> {n.label}
          </button>
        ))}
        <div className="nav-section">Settings</div>
        {admin && (
          <button className={`nav-item ${page === 'users' ? 'active' : ''}`} onClick={() => go('users')}>
            <Icon name="users" /> Users
          </button>
        )}
        <button className={`nav-item ${page === 'account' ? 'active' : ''}`} onClick={() => go('account')}>
          <Icon name="account" /> Account
        </button>
        <div className="sidebar-foot">
          <div className="who">
            <span className="avatar">{me.username.slice(0, 1)}</span>
            <div className="grow" style={{ minWidth: 0 }}>
              <div style={{ fontWeight: 600, overflow: 'hidden', textOverflow: 'ellipsis' }}>{me.username}</div>
              <div className="tiny faint">{admin ? 'Administrator' : 'Member'}</div>
            </div>
            <button className="btn ghost sm icon" title="Sign out" aria-label="Sign out" onClick={() => void logout()}><Icon name="logout" size={16} /></button>
          </div>
          <ThemeSwitch />
        </div>
      </aside>
      <main className="main">
        {page === 'agents' && <AgentsPage me={me} live={live} />}
        {page === 'queue' && <QueuePage me={me} live={live} />}
        {page === 'convert' && <ConvertPage onSubmitted={() => go('queue')} />}
        {page === 'users' && admin && <UsersPage me={me} />}
        {page === 'account' && <AccountPage me={me} />}
      </main>
    </div>
  );
}

function Login({ onSignedIn }: { onSignedIn: (me: Me) => void }) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const webauthn = browserSupportsWebAuthn();

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      onSignedIn(await api.login(username, password));
    } catch (err) {
      setError(errorText(err));
      setPassword('');
    } finally {
      setBusy(false);
    }
  };

  const passkey = useCallback(async () => {
    setBusy(true);
    setError(null);
    try {
      const { ceremony, options } = await api.passkeyLoginOptions();
      const response = await startAuthentication({ optionsJSON: options });
      onSignedIn(await api.passkeyLogin(ceremony, response));
    } catch (err) {
      const msg = errorText(err);
      setError(/NotAllowed|abort|cancel/i.test(msg) ? 'Passkey sign-in was cancelled' : msg);
    } finally {
      setBusy(false);
    }
  }, [onSignedIn]);

  return (
    <div className="login-wrap">
      <div className="corner"><ThemeSwitch /></div>
      <div className="card login">
        <div className="brand"><BrandMark /> MapArtist</div>
        <form className="stack" onSubmit={submit}>
          <label className="field">
            Username
            <input className="input" autoComplete="username webauthn" autoCapitalize="none" spellCheck={false} value={username} onChange={(e) => setUsername(e.target.value)} required autoFocus />
          </label>
          <label className="field">
            Password
            <input className="input" type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required />
          </label>
          {error && <div className="alert error" role="alert">{error}</div>}
          <button className="btn primary block" disabled={busy}>{busy ? <Spinner /> : 'Sign in'}</button>
          {webauthn && (
            <>
              <div className="or">or</div>
              <button type="button" className="btn block" disabled={busy} onClick={() => void passkey()}>
                <Icon name="key" size={16} /> Sign in with a passkey
              </button>
            </>
          )}
        </form>
        <p className="faint small" style={{ textAlign: 'center', margin: '18px 0 0' }}>Accounts are created by an administrator.</p>
      </div>
    </div>
  );
}
