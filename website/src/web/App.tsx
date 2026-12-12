import { useCallback, useEffect, useState, type FormEvent } from 'react';
import type { TaskStatus } from '../shared/agent-protocol.ts';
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
                <th>Task</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {agents.map((a) => (
                <AgentRow
                  key={a.id}
                  agent={a}
                  onToggle={act(() => api.putSettings(a.id, { dropDespawnSeconds: 180, ...a.settings, enabled: !a.settings?.enabled }))}
                  onCancelTask={act(async () => {
                    if (confirm(`Cancel the task on "${a.name}"?`)) await api.cancelTask(a.id);
                  })}
                  onReleaseControl={act(() => api.releaseControl(a.id))}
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

const TERMINAL = new Set(['DONE', 'FAILED', 'CANCELLED']);

interface AgentRowProps {
  agent: AgentView;
  onToggle: () => void;
  onRemove: () => void;
  onCancelTask: () => void;
  onReleaseControl: () => void;
}

function AgentRow({ agent: a, onToggle, onRemove, onCancelTask, onReleaseControl }: AgentRowProps) {
  const conn = a.status?.connection;
  const p = a.status?.player;
  const task = a.status?.task ?? null;
  const running = task !== null && !TERMINAL.has(task.state);
  const lastEvent = a.taskEvents.at(-1)?.event;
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
        <TaskCell task={task} />
        {lastEvent && (
          <div className="muted small">
            {lastEvent.kind}{lastEvent.reason ? `: ${lastEvent.reason}` : ''}
          </div>
        )}
        {running && a.link === 'online' && (
          <div>
            <button onClick={onReleaseControl}>Release control</button>{' '}
            <button className="danger" onClick={onCancelTask}>Cancel</button>
          </div>
        )}
      </td>
      <td>
        <button className="danger" onClick={onRemove}>Remove</button>
      </td>
    </tr>
  );
}

function TaskCell({ task }: { task: TaskStatus | null }) {
  if (!task) return <span className="muted">-</span>;
  const percent = Math.floor((task.pixelsVerified / (128 * 128)) * 100);
  return (
    <div>
      <strong>{task.id}</strong> {task.state}
      {task.paused && <span className="error small"> paused: {task.paused.reason}{task.paused.item ? ` (${task.paused.item})` : ''}</span>}
      <div className="muted small">
        trip {task.trip}/{task.trips}, load {task.load}/{task.loads}, row {task.holdRow}, {percent}% verified
        {task.defects > 0 ? `, ${task.defects} defects` : ''}
        {task.mapId !== null ? `, map #${task.mapId}` : ''}
      </div>
    </div>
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
