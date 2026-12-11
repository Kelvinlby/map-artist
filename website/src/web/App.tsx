import { useCallback, useEffect, useState, type FormEvent } from 'react';
import type { AgentView } from '../shared/website-api.ts';
import { api } from './api.ts';

const POLL_MS = 1_000;

export function App() {
  const [agents, setAgents] = useState<AgentView[]>([]);
  const [error, setError] = useState<string | null>(null);

  const refresh = useCallback(async () => {
    try {
      setAgents(await api.listAgents());
    } catch (e) {
      setError(String(e));
    }
  }, []);

  useEffect(() => {
    void refresh();
    const t = setInterval(() => void refresh(), POLL_MS);
    return () => clearInterval(t);
  }, [refresh]);

  const act = (action: () => Promise<unknown>) => async () => {
    setError(null);
    try {
      await action();
      await refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    }
  };

  return (
    <main>
      <header>
        <h1>MapArtist</h1>
        <span className="muted">{agents.filter((a) => a.link === 'online').length} of {agents.length} agents online</span>
      </header>
      {error && <p className="error">{error}</p>}
      <section>
        <h2>Agents</h2>
        {agents.length === 0 ? (
          <p className="muted">No agents yet. Add one below.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Link</th>
                <th>Server</th>
                <th>Player</th>
                <th>Position</th>
                <th>Module</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {agents.map((a) => (
                <AgentRow
                  key={a.id}
                  agent={a}
                  onToggle={act(() => api.putSettings(a.id, { enabled: !a.settings?.enabled }))}
                  onRemove={act(async () => {
                    if (confirm(`Remove agent "${a.name}"?`)) await api.removeAgent(a.id);
                  })}
                />
              ))}
            </tbody>
          </table>
        )}
      </section>
      <AddAgentForm onAdded={refresh} onError={setError} />
    </main>
  );
}

function AgentRow({ agent: a, onToggle, onRemove }: { agent: AgentView; onToggle: () => void; onRemove: () => void }) {
  const conn = a.status?.connection;
  const p = a.status?.player;
  return (
    <tr>
      <td>
        <strong>{a.name}</strong>
        <div className="muted small">{a.url}</div>
      </td>
      <td>
        <span className={`badge ${a.link}`}>{a.link}</span>
        {a.error && a.link !== 'online' && <div className="muted small">{a.error}</div>}
      </td>
      <td>{conn ? (conn.online ? conn.server : conn.inQueue ? `queue #${conn.queuePosition}` : 'disconnected') : '-'}</td>
      <td>{p ? `${p.username ?? '?'} (${p.health ?? '?'} hp, ${p.food ?? '?'} food)` : '-'}</td>
      <td>{p ? `${p.dimension ?? '?'} ${Math.floor(p.x)}, ${Math.floor(p.y)}, ${Math.floor(p.z)}` : '-'}</td>
      <td>
        <button disabled={a.link !== 'online'} onClick={onToggle}>
          {a.settings?.enabled ? 'Enabled' : 'Disabled'}
        </button>
      </td>
      <td>
        <button className="danger" onClick={onRemove}>Remove</button>
      </td>
    </tr>
  );
}

function AddAgentForm({ onAdded, onError }: { onAdded: () => Promise<void>; onError: (e: string | null) => void }) {
  const [name, setName] = useState('');
  const [url, setUrl] = useState('http://127.0.0.1:8686');
  const [token, setToken] = useState('');

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    onError(null);
    try {
      await api.addAgent({ name, url, token });
      setName('');
      setToken('');
      await onAdded();
    } catch (err) {
      onError(err instanceof Error ? err.message : String(err));
    }
  };

  return (
    <section>
      <h2>Add agent</h2>
      <form onSubmit={submit}>
        <label>
          Name
          <input value={name} onChange={(e) => setName(e.target.value)} placeholder="builder-1" required />
        </label>
        <label>
          Agent API URL
          <input value={url} onChange={(e) => setUrl(e.target.value)} required />
        </label>
        <label>
          Token
          <input value={token} onChange={(e) => setToken(e.target.value)} type="password" placeholder="api.token from the agent's config.json" required />
        </label>
        <button type="submit">Add</button>
      </form>
    </section>
  );
}
