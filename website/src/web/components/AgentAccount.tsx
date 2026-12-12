/**
 * The agent's Minecraft account on its card: the player's head as the avatar, and the account swap controls.
 *
 * A swap runs on the agent: it hands the running task back, signs the account out of its ZenithProxy, and waits for a
 * Microsoft sign-in through ZenithProxy's own device-code login. Only the member who started the swap gets the link
 * and code here (the server strips them from everyone else's view); no token ever reaches the website.
 */

import { useEffect, useRef, useState } from 'react';
import type { LiveAgent, Me } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { Modal, toast } from './ui.tsx';

/** The face (with the hat layer) of a player's skin, drawn pixelated; the agent's initial until it loads. */
export function PlayerHead({ uuid, fallback, size = 30 }: { uuid: string | null | undefined; fallback: string; size?: number }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const [ok, setOk] = useState(false);
  useEffect(() => {
    setOk(false);
    if (!uuid) return;
    const img = new Image();
    img.onload = () => {
      const g = ref.current?.getContext('2d');
      if (!g) return;
      g.imageSmoothingEnabled = false;
      g.clearRect(0, 0, 8, 8);
      g.drawImage(img, 8, 8, 8, 8, 0, 0, 8, 8);
      g.drawImage(img, 40, 8, 8, 8, 0, 0, 8, 8);
      setOk(true);
    };
    img.src = `/api/heads/${encodeURIComponent(uuid)}`;
    return () => { img.onload = null; };
  }, [uuid]);
  return (
    <>
      <canvas ref={ref} width={8} height={8} className="player-head" style={{ width: size, height: size, display: ok ? 'block' : 'none' }} aria-label="Player head" />
      {!ok && <span className="avatar" style={{ borderRadius: 6, width: size, height: size }}>{fallback.slice(0, 1)}</span>}
    </>
  );
}

const STATE_TEXT: Record<string, string> = {
  HANDOVER: 'Handing the task back',
  RECONNECT: 'Signing the account out',
  LOGIN: 'Waiting for the sign-in',
};

export function AccountPanel({ agent: a, me }: { agent: LiveAgent; me: Me }) {
  const [confirming, setConfirming] = useState<'swap' | 'logout' | null>(null);
  const acc = a.status?.account;
  if (!acc || a.link !== 'online') return null;
  const admin = me.role === 'admin';
  const own = a.account ?? { ownerId: null, ownerName: null, swapBy: null, swapByName: null };
  const swap = acc.swap;
  const mine = own.swapBy === me.id;

  const act = (f: () => Promise<unknown>, done?: string) => async () => {
    try {
      await f();
      if (done) toast(done);
    } catch (e) {
      toast(errorText(e));
    }
  };

  return (
    <div className="account-panel">
      <div className="spread">
        <div className="tiny">
          {acc.signedIn ? <>Account <b>{acc.name ?? '?'}</b>{own.ownerName ? <> · {own.ownerId === me.id ? 'yours' : own.ownerName}</> : <span className="faint"> · the agent's own</span>}</> : <span className="faint">No account signed in</span>}
        </div>
        <div className="row" style={{ gap: 6 }}>
          {!swap && <button className="btn sm" onClick={() => setConfirming('swap')}>Use my account</button>}
          {!swap && acc.signedIn && (admin || (own.ownerId !== null && own.ownerId === me.id)) && (
            <button className="btn sm" onClick={() => setConfirming('logout')}>Sign out</button>
          )}
          {swap && (mine || admin) && swap.state !== 'RECONNECT' && (
            <button className="btn sm danger" onClick={act(() => api.cancelAccountSwap(a.id), 'Swap cancelled')}>Cancel swap</button>
          )}
        </div>
      </div>
      {swap && (
        <div className="tiny faint">
          {swap.logout ? 'Signing out' : 'Swapping accounts'}: {STATE_TEXT[swap.state] ?? swap.state}
          {own.swapByName && !mine ? ` (started by ${own.swapByName})` : ''}
        </div>
      )}
      {swap?.login && mine && <SignIn login={swap.login} />}
      {swap?.state === 'LOGIN' && !swap.login && mine && <div className="tiny faint">Getting a sign-in code from Microsoft…</div>}
      {acc.error && !swap && <div className="tiny" style={{ color: 'var(--bad)' }}>{acc.error}</div>}
      {confirming && (
        <Modal title={confirming === 'swap' ? `Use your account on ${a.name}` : `Sign out of ${a.name}`} onClose={() => setConfirming(null)}
          footer={<>
            <button className="btn" onClick={() => setConfirming(null)}>Cancel</button>
            <button className="btn primary" onClick={async () => {
              const which = confirming;
              setConfirming(null);
              await act(() => (which === 'swap' ? api.swapAccount(a.id) : api.logoutAccount(a.id)), which === 'swap' ? 'Swap started' : 'Signing out')();
            }}>{confirming === 'swap' ? 'Swap' : 'Sign out'}</button>
          </>}>
          <div className="stack small">
            {a.status?.task && !['DONE', 'FAILED', 'CANCELLED'].includes(a.status.task.state) && (
              <p style={{ margin: 0 }}>The running task stops now: the current account puts the map and the blocks back in the station chests and takes its own items back. {confirming === 'swap' ? 'Your account then carries the task on.' : 'The task waits until an account is signed in again.'}</p>
            )}
            {confirming === 'swap' ? (
              <p style={{ margin: 0 }}>The current account is signed out of the agent. You then get a Microsoft link and code here: sign in with the account the agent should play as. The sign-in happens on Microsoft's site and the agent keeps the login; this website never sees a password or token.</p>
            ) : (
              <p style={{ margin: 0 }}>The account is signed out of the agent and the agent goes offline until someone uses their account.</p>
            )}
            <p className="faint" style={{ margin: 0 }}>Your account logs in wherever it last was: it has to be at the agent's platform to build.</p>
          </div>
        </Modal>
      )}
    </div>
  );
}

function SignIn({ login }: { login: { url: string; verificationUri: string; code: string; expiresAt: number } }) {
  const [now, setNow] = useState(Date.now());
  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(t);
  }, []);
  const left = Math.max(0, Math.round((login.expiresAt - now) / 1000));
  return (
    <div className="alert info small stack" style={{ gap: 6 }}>
      <div>Sign in with the Microsoft account the agent should play as:</div>
      <div className="row" style={{ gap: 10, flexWrap: 'wrap' }}>
        <a className="btn sm primary" href={login.url} target="_blank" rel="noopener noreferrer">Open Microsoft sign-in</a>
        <span>code <b className="mono" style={{ letterSpacing: 1 }}>{login.code}</b></span>
        <button className="btn sm ghost" onClick={() => void navigator.clipboard.writeText(login.code).then(() => toast('Code copied'))}>Copy</button>
      </div>
      <div className="tiny faint">Or enter the code at {login.verificationUri} · expires in {Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')}</div>
    </div>
  );
}
