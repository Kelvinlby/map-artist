/** Admin: users (create with a generated password, role, disable, reset, sign out everywhere, delete) and the audit log. */

import { useCallback, useEffect, useState, type FormEvent } from 'react';
import type { AuditEntry, Me, Role, UserView } from '../../shared/website-api.ts';
import { LIMITS } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { Icon, Modal, SecretModal, timeAgo, toast } from '../components/ui.tsx';

export function UsersPage({ me }: { me: Me }) {
  const [users, setUsers] = useState<UserView[]>([]);
  const [audit, setAudit] = useState<AuditEntry[]>([]);
  const [adding, setAdding] = useState(false);
  const [secret, setSecret] = useState<{ title: string; intro: string; password: string } | null>(null);

  const refresh = useCallback(async () => {
    try {
      const [u, a] = await Promise.all([api.users(), api.audit()]);
      setUsers(u);
      setAudit(a);
    } catch (e) {
      toast(errorText(e));
    }
  }, []);
  useEffect(() => void refresh(), [refresh]);

  const act = (f: () => Promise<unknown>, done?: string) => async () => {
    try {
      await f();
      if (done) toast(done);
      await refresh();
    } catch (e) {
      toast(errorText(e));
    }
  };

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Users</h1>
          <p>Admins add users, manage agents and order the queue. Members submit map art and follow the queue.</p>
        </div>
        <button className="btn primary" onClick={() => setAdding(true)}><Icon name="plus" size={16} /> Add user</button>
      </div>
      <div className="card" style={{ overflowX: 'auto' }}>
        <table className="table">
          <thead>
            <tr><th>User</th><th>Role</th><th>Status</th><th>Passkeys</th><th>Sessions</th><th>Created</th><th /></tr>
          </thead>
          <tbody>
            {users.map((u) => {
              const self = u.id === me.id;
              return (
                <tr key={u.id}>
                  <td><div className="row" style={{ gap: 10 }}><span className="avatar">{u.username[0]}</span><b>{u.username}</b>{self && <span className="badge plain accent">you</span>}</div></td>
                  <td>
                    <select className="select" style={{ width: 120, height: 30 }} value={u.role} disabled={self}
                      onChange={(e) => void act(() => api.updateUser(u.id, { role: e.target.value as Role }), 'Role changed; the user signs in again')()}>
                      <option value="user">Member</option>
                      <option value="admin">Admin</option>
                    </select>
                  </td>
                  <td>{u.disabled ? <span className="badge bad">disabled</span> : <span className="badge ok">active</span>}</td>
                  <td>{u.passkeys}</td>
                  <td>{u.sessions}</td>
                  <td className="muted">{timeAgo(u.createdAt)}</td>
                  <td>
                    <div className="row" style={{ justifyContent: 'flex-end', gap: 6 }}>
                      {!self && (
                        <>
                          <button className="btn sm" onClick={act(async () => {
                            if (!confirm(`Reset the password of ${u.username}? They are signed out everywhere.`)) return;
                            const r = await api.resetPassword(u.id);
                            setSecret({ title: `New password for ${u.username}`, intro: 'Give it to the user over a private channel.', password: r.password });
                          })}>Reset password</button>
                          <button className="btn sm" onClick={act(() => api.revokeSessions(u.id), 'Signed out everywhere')}>Sign out</button>
                          <button className="btn sm" onClick={act(() => api.updateUser(u.id, { disabled: !u.disabled }), u.disabled ? 'Enabled' : 'Disabled')}>{u.disabled ? 'Enable' : 'Disable'}</button>
                          <button className="btn sm icon danger" title="Delete user" aria-label="Delete user" onClick={act(async () => {
                            if (confirm(`Delete ${u.username}? Their projects stay in the queue.`)) await api.deleteUser(u.id);
                          }, 'User deleted')}><Icon name="trash" size={15} /></button>
                        </>
                      )}
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <div className="card" style={{ marginTop: 18 }}>
        <div className="card-head"><h2>Security log</h2><span className="faint small">latest {audit.length}</span></div>
        <div style={{ maxHeight: 420, overflow: 'auto' }}>
          <table className="table">
            <thead><tr><th>When</th><th>User</th><th>Event</th><th>Detail</th><th>Address</th></tr></thead>
            <tbody>
              {audit.map((e) => (
                <tr key={e.id}>
                  <td className="muted small" title={new Date(e.at).toLocaleString()}>{timeAgo(e.at)}</td>
                  <td>{e.username ?? <span className="faint">–</span>}</td>
                  <td><span className={`badge plain ${e.event.includes('failed') || e.event.includes('throttled') ? 'bad' : e.event.startsWith('login') ? 'ok' : ''}`}>{e.event}</span></td>
                  <td className="small muted">{e.detail}</td>
                  <td className="mono faint">{e.ip}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
      {adding && <AddUserModal onClose={() => setAdding(false)} onCreated={(name, password) => {
        setAdding(false);
        setSecret({ title: `${name} created`, intro: 'Give this password to the user over a private channel. They can change it and add a passkey in Account.', password });
        void refresh();
      }} />}
      {secret && <SecretModal title={secret.title} intro={secret.intro} secret={secret.password} onClose={() => setSecret(null)} />}
    </>
  );
}

function AddUserModal({ onClose, onCreated }: { onClose: () => void; onCreated: (name: string, password: string) => void }) {
  const [username, setUsername] = useState('');
  const [role, setRole] = useState<Role>('user');
  const [error, setError] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    try {
      const r = await api.addUser(username.trim().toLowerCase(), role);
      onCreated(r.user.username, r.password);
    } catch (err) {
      setError(errorText(err));
    }
  };
  return (
    <Modal title="Add user" onClose={onClose}>
      <form className="stack" onSubmit={submit}>
        <label className="field">Username
          <input className="input" value={username} onChange={(e) => setUsername(e.target.value)} pattern={LIMITS.usernamePattern} autoCapitalize="none" required autoFocus />
          <span className="hint">3–32 characters: a–z, 0–9, _ . -</span>
        </label>
        <div className="field">Role
          <div className="seg">
            <button type="button" className={role === 'user' ? 'on' : ''} onClick={() => setRole('user')}>Member</button>
            <button type="button" className={role === 'admin' ? 'on' : ''} onClick={() => setRole('admin')}>Admin</button>
          </div>
        </div>
        <div className="faint small">A strong password is generated and shown once.</div>
        {error && <div className="alert error">{error}</div>}
        <div className="row" style={{ justifyContent: 'flex-end' }}>
          <button type="button" className="btn" onClick={onClose}>Cancel</button>
          <button className="btn primary">Create user</button>
        </div>
      </form>
    </Modal>
  );
}
