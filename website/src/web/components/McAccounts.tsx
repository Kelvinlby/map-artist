/**
 * Saved Minecraft accounts (Microsoft sign-ins) on the Account page: each member adds and deletes their own; admins
 * see and delete everyone's. Adding is a Microsoft device code: the member signs in on Microsoft's site, the website
 * keeps the sign-in encrypted on the server and never shows a token to anyone.
 */

import { useCallback, useEffect, useState } from 'react';
import type { McAccountView, McLoginView, Me } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { PlayerHead } from './AgentAccount.tsx';
import { Icon, Modal, timeAgo, toast } from './ui.tsx';

export function McAccountsCard({ me }: { me: Me }) {
  const admin = me.role === 'admin';
  const [list, setList] = useState<McAccountView[]>([]);
  const [adding, setAdding] = useState(false);
  const [deleting, setDeleting] = useState<McAccountView | null>(null);

  const refresh = useCallback(async () => {
    try {
      setList(await api.mcAccounts());
    } catch (e) {
      toast(errorText(e));
    }
  }, []);
  useEffect(() => void refresh(), [refresh]);

  return (
    <div className="card" style={{ marginTop: 18 }}>
      <div className="card-head">
        <h2>Minecraft accounts</h2>
        <button className="btn sm" onClick={() => setAdding(true)}><Icon name="plus" size={14} /> Add account</button>
      </div>
      <div className="card-pad stack" style={{ gap: 10 }}>
        <p className="muted small" style={{ margin: 0 }}>
          Accounts you can put on an agent (Agents page, "Use account"). You sign in on Microsoft's site; the sign-in is kept
          encrypted on this server and only ever handed to the agent you choose. Nobody, admins included, can read it back.
          {admin ? ' As an admin you see and manage everyone\'s accounts.' : ''}
        </p>
        {list.length === 0 && <div className="faint small">No accounts yet.</div>}
        {list.map((a) => (
          <div key={a.id} className="spread" style={{ padding: '8px 0', borderTop: '1px solid var(--border)' }}>
            <div className="row" style={{ gap: 10 }}>
              <PlayerHead uuid={a.uuid} fallback={a.name} size={28} />
              <div>
                <b>{a.name}</b>
                {admin && a.ownerId !== me.id && <span className="badge plain" style={{ marginLeft: 8 }}>{a.ownerName}</span>}
                <div className="tiny faint">
                  added {timeAgo(a.addedAt)} · checked {timeAgo(a.refreshedAt)}
                  {a.agents.length > 0 && <> · on {a.agents.map((g) => g.name).join(', ')}</>}
                </div>
                {a.error && <div className="tiny" style={{ color: 'var(--bad)' }}>{a.error}</div>}
              </div>
            </div>
            <button className="btn sm danger" onClick={() => setDeleting(a)}>Delete</button>
          </div>
        ))}
      </div>
      {adding && <AddAccountModal onClose={() => { setAdding(false); void refresh(); }} />}
      {deleting && (
        <Modal title={`Delete ${deleting.name}`} onClose={() => setDeleting(null)} footer={<>
          <button className="btn" onClick={() => setDeleting(null)}>Cancel</button>
          <button className="btn danger" onClick={async () => {
            try {
              await api.deleteMcAccount(deleting.id);
              toast('Account deleted');
            } catch (e) {
              toast(errorText(e));
            }
            setDeleting(null);
            void refresh();
          }}>Delete</button>
        </>}>
          <p className="small" style={{ margin: 0 }}>
            The saved sign-in is erased from this server.
            {deleting.agents.length > 0 && <> {deleting.agents.map((g) => g.name).join(', ')} {deleting.agents.length === 1 ? 'plays' : 'play'} as it now and will be signed out (a running task is handed back first).</>}
          </p>
        </Modal>
      )}
    </div>
  );
}

function AddAccountModal({ onClose }: { onClose: () => void }) {
  const [login, setLogin] = useState<McLoginView | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(Date.now());

  useEffect(() => {
    let stopped = false;
    let id: string | null = null;
    void (async () => {
      try {
        const l = await api.beginMcLogin();
        if (stopped) return void api.cancelMcLogin(l.id).catch(() => {});
        id = l.id;
        setLogin(l);
        while (!stopped) {
          await new Promise((r) => setTimeout(r, 2000));
          if (stopped) break;
          const next = await api.mcLogin(l.id);
          setLogin(next);
          if (next.state !== 'waiting') break;
        }
      } catch (e) {
        if (!stopped) setError(errorText(e));
      }
    })();
    const t = setInterval(() => setNow(Date.now()), 1000);
    return () => {
      stopped = true;
      clearInterval(t);
      if (id) void api.cancelMcLogin(id).catch(() => {}); // a finished sign-in ignores the cancel
    };
  }, []);

  const left = login ? Math.max(0, Math.round((login.expiresAt - now) / 1000)) : 0;
  return (
    <Modal title="Add a Minecraft account" onClose={onClose}>
      <div className="stack small">
        {error && <div className="alert error">{error}</div>}
        {!login && !error && <div className="faint">Asking Microsoft for a sign-in code…</div>}
        {login?.state === 'waiting' && (
          <>
            <p style={{ margin: 0 }}>Sign in with the Microsoft account that owns the Minecraft account:</p>
            <div className="row" style={{ gap: 10, flexWrap: 'wrap' }}>
              <a className="btn primary" href={login.url} target="_blank" rel="noopener noreferrer">Open Microsoft sign-in</a>
              <span>code <b className="mono" style={{ letterSpacing: 1 }}>{login.userCode}</b></span>
              <button className="btn sm ghost" onClick={() => void navigator.clipboard.writeText(login.userCode).then(() => toast('Code copied'))}>Copy</button>
            </div>
            <div className="tiny faint">Or enter the code at {login.verificationUri} · expires in {Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')} · this window updates by itself</div>
          </>
        )}
        {login?.state === 'done' && login.account && <div className="alert info">Added <b>{login.account.name}</b>.</div>}
        {login?.state === 'failed' && <div className="alert error">{login.error ?? 'The sign-in failed'}</div>}
        <div className="row" style={{ justifyContent: 'flex-end' }}>
          <button className="btn" onClick={onClose}>{login?.state === 'done' ? 'Done' : 'Close'}</button>
        </div>
      </div>
    </Modal>
  );
}
