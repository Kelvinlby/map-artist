import { useState, type FormEvent } from 'react';
import type { Me } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { AgentCard } from '../components/AgentCard.tsx';
import { TERMINAL } from '../components/phases.ts';
import { Icon, Modal, toast } from '../components/ui.tsx';
import type { LiveState } from '../live.ts';

export function AgentsPage({ me, live }: { me: Me; live: LiveState }) {
  const admin = me.role === 'admin';
  const [adding, setAdding] = useState(false);
  const agents = live.agents;
  const online = agents.filter((a) => a.link === 'online' && a.status?.connection.online).length;
  const building = agents.filter((a) => a.status?.task && !TERMINAL.has(a.status.task.state)).length;
  const walked = agents.reduce((s, a) => s + (a.status?.task ? a.walked : 0), 0);

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Agents</h1>
          <p>Every bot builds its own map at the same time. Positions and maps update live.</p>
          <div className="legend" style={{ marginTop: 6 }}>
            <span><i style={{ background: 'var(--accent)' }} />bot and trail</span>
            <span><i style={{ border: '1.5px solid #378add', borderRadius: '50%' }} />map update disc (while holding)</span>
            <span><i style={{ background: '#8a8a84' }} />junk pixels, rewritten later</span>
            <span><i style={{ background: '#ba7517' }} />restock chests</span>
          </div>
        </div>
        <div className="toolbar">
          <span className={`badge ${live.connected ? 'ok' : 'warn pulse'}`}>{live.connected ? 'Live' : 'Reconnecting'}</span>
          {admin && <button className="btn primary" onClick={() => setAdding(true)}><Icon name="plus" size={16} /> Add agent</button>}
        </div>
      </div>
      <div className="summary">
        <div className="card"><div className="k">Agents</div><div className="v">{agents.length}</div></div>
        <div className="card"><div className="k">In game</div><div className="v">{online}</div></div>
        <div className="card"><div className="k">Building</div><div className="v">{building}</div></div>
        <div className="card"><div className="k">Walked this task</div><div className="v">{walked.toLocaleString()}</div></div>
      </div>
      {agents.length === 0 ? (
        <div className="card empty">
          <h2 style={{ marginBottom: 6 }}>No agents yet</h2>
          <div>{admin ? 'Add a ZenithProxy agent with its API URL and token.' : 'An admin adds agents.'}</div>
        </div>
      ) : (
        <div className="agents-grid">
          {agents.map((a) => <AgentCard key={a.id} agent={a} map={live.maps.get(a.id)} me={me} />)}
        </div>
      )}
      {adding && <AddAgentModal onClose={() => setAdding(false)} />}
    </>
  );
}

function AddAgentModal({ onClose }: { onClose: () => void }) {
  const [name, setName] = useState('');
  const [url, setUrl] = useState('http://127.0.0.1:8686');
  const [token, setToken] = useState('');
  const [withCell, setWithCell] = useState(true);
  const [a, setA] = useState('0');
  const [b, setB] = useState('0');
  const [g, setG] = useState('-61');
  const [xp, setXp] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    try {
      await api.addAgent({ name, url, token, cell: withCell ? { a: Number(a), b: Number(b), groundY: Number(g), xpBath: xp } : null });
      toast(`Agent ${name} added`);
      onClose();
    } catch (err) {
      setError(errorText(err));
    }
  };

  return (
    <Modal title="Add agent" onClose={onClose}>
      <form className="stack" onSubmit={submit}>
        <label className="field">Name<input className="input" value={name} onChange={(e) => setName(e.target.value)} placeholder="builder-1" required maxLength={60} /></label>
        <label className="field">Agent API URL<input className="input" value={url} onChange={(e) => setUrl(e.target.value)} required /></label>
        <label className="field">
          Token
          <input className="input" type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)} required />
          <span className="hint">api.token from the agent's plugins/map-artist/config.json. Stored on the server only.</span>
        </label>
        <label className="check"><input type="checkbox" checked={withCell} onChange={(e) => setWithCell(e.target.checked)} /> Home platform (needed to receive queue tasks)</label>
        {withCell && (
          <>
            <div className="form-grid" style={{ gridTemplateColumns: 'repeat(3, 1fr)' }}>
              <label className="field">Cell a<input className="input" type="number" value={a} onChange={(e) => setA(e.target.value)} /></label>
              <label className="field">Cell b<input className="input" type="number" value={b} onChange={(e) => setB(e.target.value)} /></label>
              <label className="field">Floor Y<input className="input" type="number" value={g} onChange={(e) => setG(e.target.value)} /></label>
            </div>
            <label className="check"><input type="checkbox" checked={xp} onChange={(e) => setXp(e.target.checked)} /> Has an xp bath</label>
          </>
        )}
        {error && <div className="alert error">{error}</div>}
        <div className="row" style={{ justifyContent: 'flex-end' }}>
          <button type="button" className="btn" onClick={onClose}>Cancel</button>
          <button className="btn primary">Add agent</button>
        </div>
      </form>
    </Modal>
  );
}
