/** The signed-in user's own account: password, passkeys, saved Minecraft accounts, sessions. Password changes need the current one. */

import { browserSupportsWebAuthn, startRegistration } from '@simplewebauthn/browser';
import { useCallback, useEffect, useState, type FormEvent } from 'react';
import type { Me, PasskeyView, SessionView } from '../../shared/website-api.ts';
import { LIMITS } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { McAccountsCard } from '../components/McAccounts.tsx';
import { Icon, Modal, timeAgo, toast } from '../components/ui.tsx';

export function AccountPage({ me }: { me: Me }) {
  const [passkeys, setPasskeys] = useState<PasskeyView[]>([]);
  const [sessions, setSessions] = useState<SessionView[]>([]);
  const [addingKey, setAddingKey] = useState(false);
  const [removing, setRemoving] = useState<PasskeyView | null>(null);

  const refresh = useCallback(async () => {
    try {
      const [p, s] = await Promise.all([api.passkeys(), api.sessions()]);
      setPasskeys(p);
      setSessions(s);
    } catch (e) {
      toast(errorText(e));
    }
  }, []);
  useEffect(() => void refresh(), [refresh]);

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Account</h1>
          <p>Signed in as <b>{me.username}</b> ({me.role === 'admin' ? 'administrator' : 'member'}).</p>
        </div>
      </div>
      <div className="grid-2">
        <PasswordCard />
        <div className="card">
          <div className="card-head">
            <h2>Passkeys</h2>
            <button className="btn sm" disabled={!browserSupportsWebAuthn()} onClick={() => setAddingKey(true)}><Icon name="plus" size={14} /> Add passkey</button>
          </div>
          <div className="card-pad stack" style={{ gap: 10 }}>
            <p className="muted small" style={{ margin: 0 }}>Sign in with your fingerprint, face, device PIN or a security key instead of the password.</p>
            {passkeys.length === 0 && <div className="faint small">No passkeys yet.</div>}
            {passkeys.map((p) => (
              <div key={p.id} className="spread" style={{ padding: '8px 0', borderTop: '1px solid var(--border)' }}>
                <div className="row"><Icon name="key" size={16} /><div><b>{p.name}</b><div className="tiny faint">added {timeAgo(p.createdAt)} · used {timeAgo(p.lastUsedAt)}</div></div></div>
                <button className="btn sm danger" onClick={() => setRemoving(p)}>Remove</button>
              </div>
            ))}
          </div>
        </div>
      </div>
      <McAccountsCard me={me} />
      <div className="card" style={{ marginTop: 18 }}>
        <div className="card-head"><h2>Signed-in sessions</h2></div>
        <div style={{ overflowX: 'auto' }}>
          <table className="table">
            <thead><tr><th>Device</th><th>Address</th><th>Signed in</th><th>Last active</th><th /></tr></thead>
            <tbody>
              {sessions.map((s) => (
                <tr key={s.id}>
                  <td className="small">{describeAgent(s.userAgent)} {s.current && <span className="badge plain accent">this one</span>}</td>
                  <td className="mono faint">{s.ip}</td>
                  <td className="muted">{timeAgo(s.createdAt)}</td>
                  <td className="muted">{timeAgo(s.lastSeenAt)}</td>
                  <td style={{ textAlign: 'right' }}>
                    {!s.current && <button className="btn sm" onClick={() => void api.revokeSession(s.id).then(refresh, (e) => toast(errorText(e)))}>Sign out</button>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
      {addingKey && <AddPasskeyModal onClose={() => setAddingKey(false)} onAdded={() => { setAddingKey(false); toast('Passkey added'); void refresh(); }} />}
      {removing && <RemovePasskeyModal passkey={removing} onClose={() => setRemoving(null)} onRemoved={() => { setRemoving(null); toast('Passkey removed'); void refresh(); }} />}
    </>
  );
}

function describeAgent(ua: string): string {
  const browser = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser';
  const os = /Windows/.test(ua) ? 'Windows' : /Mac OS X/.test(ua) ? 'macOS' : /Android/.test(ua) ? 'Android' : /iPhone|iPad/.test(ua) ? 'iOS' : /Linux/.test(ua) ? 'Linux' : '';
  return os ? `${browser} on ${os}` : browser;
}

function PasswordCard() {
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [again, setAgain] = useState('');
  const [error, setError] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);
    if (next !== again) return setError('The new passwords differ');
    try {
      await api.changePassword(current, next);
      setCurrent('');
      setNext('');
      setAgain('');
      toast('Password changed; other sessions were signed out');
    } catch (err) {
      setError(errorText(err));
    }
  };
  return (
    <div className="card">
      <div className="card-head"><h2>Password</h2></div>
      <form className="card-pad stack" onSubmit={submit}>
        <label className="field">Current password<input className="input" type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required /></label>
        <label className="field">New password<input className="input" type="password" autoComplete="new-password" minLength={LIMITS.passwordMin} maxLength={LIMITS.passwordMax} value={next} onChange={(e) => setNext(e.target.value)} required />
          <span className="hint">At least {LIMITS.passwordMin} characters. A passphrase of a few words works well.</span>
        </label>
        <label className="field">New password again<input className="input" type="password" autoComplete="new-password" value={again} onChange={(e) => setAgain(e.target.value)} required /></label>
        {error && <div className="alert error">{error}</div>}
        <div><button className="btn primary">Change password</button></div>
      </form>
    </div>
  );
}

function AddPasskeyModal({ onClose, onAdded }: { onClose: () => void; onAdded: () => void }) {
  const [password, setPassword] = useState('');
  const [name, setName] = useState(() => (/Mac|iPhone|iPad/.test(navigator.userAgent) ? 'Apple device' : /Android/.test(navigator.userAgent) ? 'Android phone' : /Windows/.test(navigator.userAgent) ? 'Windows Hello' : 'Passkey'));
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      const { ceremony, options } = await api.passkeyOptions(password);
      const response = await startRegistration({ optionsJSON: options });
      await api.addPasskey(ceremony, response, name);
      onAdded();
    } catch (err) {
      const msg = errorText(err);
      setError(/NotAllowed|abort|cancel/i.test(msg) ? 'The passkey prompt was cancelled' : msg);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal title="Add a passkey" onClose={onClose}>
      <form className="stack" onSubmit={submit}>
        <label className="field">Name<input className="input" value={name} maxLength={60} onChange={(e) => setName(e.target.value)} required /></label>
        <label className="field">Your password<input className="input" type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required autoFocus />
          <span className="hint">Confirms it is you before a new way to sign in is added.</span>
        </label>
        {error && <div className="alert error">{error}</div>}
        <div className="row" style={{ justifyContent: 'flex-end' }}>
          <button type="button" className="btn" onClick={onClose}>Cancel</button>
          <button className="btn primary" disabled={busy}>Continue</button>
        </div>
      </form>
    </Modal>
  );
}

function RemovePasskeyModal({ passkey, onClose, onRemoved }: { passkey: PasskeyView; onClose: () => void; onRemoved: () => void }) {
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    try {
      await api.removePasskey(passkey.id, password);
      onRemoved();
    } catch (err) {
      setError(errorText(err));
    }
  };
  return (
    <Modal title={`Remove "${passkey.name}"`} onClose={onClose}>
      <form className="stack" onSubmit={submit}>
        <label className="field">Your password<input className="input" type="password" autoComplete="current-password" value={password} onChange={(e) => setPassword(e.target.value)} required autoFocus /></label>
        {error && <div className="alert error">{error}</div>}
        <div className="row" style={{ justifyContent: 'flex-end' }}>
          <button type="button" className="btn" onClick={onClose}>Cancel</button>
          <button className="btn danger">Remove passkey</button>
        </div>
      </form>
    </Modal>
  );
}
