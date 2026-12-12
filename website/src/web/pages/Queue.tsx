/**
 * The work queue. Everyone sees the whole queue and where their projects stand. Normal users follow FIFO and can only
 * withdraw their own project before it starts; admins reorder, delete, retry, and switch the dispatcher on and off.
 */

import { useCallback, useEffect, useRef, useState } from 'react';
import type { Me, ProjectView, QueueTaskView, QueueView } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { loadBlueprints, paintMap } from '../components/blueprints.ts';
import { Icon, Spinner, timeAgo, toast } from '../components/ui.tsx';
import type { LiveState } from '../live.ts';

export function QueuePage({ me, live }: { me: Me; live: LiveState }) {
  const admin = me.role === 'admin';
  const [queue, setQueue] = useState<QueueView | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [showDone, setShowDone] = useState(false);

  const refresh = useCallback(async () => {
    try {
      setQueue(await api.queue());
      setError(null);
    } catch (e) {
      setError(errorText(e));
    }
  }, []);

  // refetch whenever the server says the queue changed, and every few seconds for live progress
  useEffect(() => {
    void refresh();
  }, [refresh, live.queueVersion]);
  useEffect(() => {
    const t = setInterval(() => void refresh(), 4_000);
    return () => clearInterval(t);
  }, [refresh]);

  const act = (f: () => Promise<unknown>, done?: string) => async () => {
    try {
      await f();
      if (done) toast(done);
      await refresh();
    } catch (e) {
      toast(errorText(e));
    }
  };

  if (!queue) return error ? <div className="alert error">{error}</div> : <div className="empty"><Spinner /></div>;

  const open = queue.projects.filter((p) => p.place !== null);
  const finished = queue.projects.filter((p) => p.place === null);
  const openIds = open.map((p) => p.id);
  const move = (id: number, to: number) => {
    const ids = openIds.filter((x) => x !== id);
    ids.splice(Math.max(0, Math.min(ids.length, to)), 0, id);
    return act(() => api.reorder(ids));
  };
  const counts = { queued: 0, running: 0, done: 0, failed: 0 };
  for (const p of queue.projects) for (const t of p.tasks) counts[t.state]++;

  return (
    <>
      <div className="page-head">
        <div>
          <h1>Queue</h1>
          <p>{admin ? 'Projects are built top to bottom. Change the order with the arrows; maps go to agents as they become free.' : 'Projects are built first come, first served. Admins can change the order.'}</p>
        </div>
        <div className="toolbar">
          <span className={`badge ${queue.dispatching ? 'ok' : 'warn'}`}>{queue.dispatching ? 'Dispatching' : 'Dispatch paused'}</span>
          {admin && (
            <button className="btn" onClick={act(() => api.setDispatching(!queue.dispatching), queue.dispatching ? 'Dispatch paused' : 'Dispatch started')}>
              <Icon name={queue.dispatching ? 'pause' : 'play'} size={15} /> {queue.dispatching ? 'Pause dispatch' : 'Start dispatch'}
            </button>
          )}
        </div>
      </div>
      <div className="summary">
        <div className="card"><div className="k">Maps queued</div><div className="v">{counts.queued}</div></div>
        <div className="card"><div className="k">Building</div><div className="v">{counts.running}</div></div>
        <div className="card"><div className="k">Done</div><div className="v">{counts.done}</div></div>
        <div className="card"><div className="k">Failed</div><div className="v">{counts.failed}</div></div>
      </div>
      {error && <div className="alert error" style={{ marginBottom: 12 }}>{error}</div>}
      <div className="card">
        <div className="card-head"><h2>Up next</h2><span className="faint small">{open.length} projects</span></div>
        {open.length === 0 && <div className="empty">The queue is empty. Convert an image to add map art.</div>}
        {open.map((p, i) => (
          <ProjectRow key={p.id} project={p} admin={admin} me={me}
            onUp={i > 0 ? move(p.id, i - 1) : undefined}
            onDown={i < open.length - 1 ? move(p.id, i + 1) : undefined}
            onTop={i > 0 ? move(p.id, 0) : undefined}
            onDelete={act(async () => {
              const running = p.tasks.some((t) => t.state === 'running');
              if (confirm(`${p.mine && !admin ? 'Withdraw' : 'Delete'} "${p.name}"?${running ? ' Maps being built are cancelled on their agents.' : ''}`)) await api.deleteProject(p.id);
            }, 'Project removed')}
            onRetry={(t) => act(() => api.retryTask(t.id), 'Map back in the queue')()}
          />
        ))}
      </div>
      {finished.length > 0 && (
        <div className="card" style={{ marginTop: 18 }}>
          <div className="card-head">
            <h2>Finished</h2>
            <button className="btn sm ghost" onClick={() => setShowDone(!showDone)}>{showDone ? 'Hide' : `Show ${finished.length}`}</button>
          </div>
          {showDone && finished.map((p) => (
            <ProjectRow key={p.id} project={p} admin={admin} me={me}
              onDelete={act(async () => { if (confirm(`Delete "${p.name}" from the list?`)) await api.deleteProject(p.id); }, 'Project removed')}
              onRetry={(t) => act(() => api.retryTask(t.id), 'Map back in the queue')()}
            />
          ))}
        </div>
      )}
    </>
  );
}

interface RowProps {
  project: ProjectView;
  admin: boolean;
  me: Me;
  onUp?: () => void;
  onDown?: () => void;
  onTop?: () => void;
  onDelete: () => void;
  onRetry: (t: QueueTaskView) => void;
}

function ProjectRow({ project: p, admin, onUp, onDown, onTop, onDelete, onRetry }: RowProps) {
  const done = p.tasks.filter((t) => t.state === 'done').length;
  const failed = p.tasks.filter((t) => t.state === 'failed');
  const running = p.tasks.filter((t) => t.state === 'running');
  const untouched = p.tasks.every((t) => t.state === 'queued' && t.attempt === 0);
  const canDelete = admin || (p.mine && untouched);
  return (
    <div className={`project ${p.place === null ? 'done' : ''}`}>
      <Thumb project={p} />
      <div style={{ minWidth: 0 }}>
        <div className="row" style={{ gap: 8 }}>
          {p.place !== null && <span className="place">#{p.place}</span>}
          <h3 style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{p.name}</h3>
          {p.mine && <span className="badge accent plain">yours</span>}
        </div>
        <div className="kv" style={{ marginTop: 4 }}>
          <span>by <b>{p.ownerName}</b></span>
          <span><b>{p.gridW} × {p.gridH}</b> maps</span>
          <span><b>{Object.keys(p.palette).length}</b> colors</span>
          <span><b>{done}</b> / {p.tasks.length} done</span>
          {running.length > 0 && <span><b>{running.length}</b> building</span>}
          <span className="faint">{timeAgo(p.createdAt)}</span>
        </div>
        <div className="tiles" style={{ gridTemplateColumns: `repeat(${p.gridW}, 26px)` }}>
          {p.tasks.map((t) => (
            <div key={t.id} className={`tile ${t.state}`} title={tileTitle(t)}>
              {t.state === 'running' && <span style={{ width: `${((t.pixelsVerified ?? 0) / 16384) * 100}%` }} />}
            </div>
          ))}
        </div>
        {failed.length > 0 && (
          <div className="stack" style={{ gap: 6, marginTop: 10 }}>
            {failed.map((t) => (
              <div key={t.id} className="row small">
                <span className="badge bad">map {t.col + 1},{t.row + 1} failed</span>
                <span className="muted">{t.error}</span>
                {admin && <button className="btn sm" onClick={() => onRetry(t)}><Icon name="retry" size={14} /> Retry</button>}
              </div>
            ))}
          </div>
        )}
      </div>
      <div className="project-actions">
        {admin && p.place !== null && (
          <div className="row" style={{ gap: 4 }}>
            <button className="btn sm icon" title="Move to the top" aria-label="Move to the top" disabled={!onTop} onClick={onTop}><Icon name="top" size={15} /></button>
            <button className="btn sm icon" title="Move up" aria-label="Move up" disabled={!onUp} onClick={onUp}><Icon name="up" size={15} /></button>
            <button className="btn sm icon" title="Move down" aria-label="Move down" disabled={!onDown} onClick={onDown}><Icon name="down" size={15} /></button>
          </div>
        )}
        {canDelete && (
          <button className="btn sm danger" onClick={onDelete}><Icon name="trash" size={14} /> {admin ? 'Delete' : 'Withdraw'}</button>
        )}
      </div>
    </div>
  );
}

function tileTitle(t: QueueTaskView): string {
  const where = `Map ${t.col + 1},${t.row + 1}`;
  switch (t.state) {
    case 'queued': return `${where}: queued${t.error ? ` (last attempt: ${t.error})` : ''}`;
    case 'running': return `${where}: ${t.agentName ?? 'agent'} · ${t.machineState ?? 'starting'} · ${Math.floor(((t.pixelsVerified ?? 0) / 16384) * 100)}%`;
    case 'done': return `${where}: done${t.mapId !== null ? ` · map #${t.mapId}` : ''}`;
    case 'failed': return `${where}: failed · ${t.error ?? ''}`;
  }
}

/** The whole art, drawn from the blueprints (fetched once per project). */
function Thumb({ project }: { project: ProjectView }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const w = 128 * project.gridW;
  const h = 128 * project.gridH;
  useEffect(() => {
    let live = true;
    loadBlueprints(project.id).then((maps) => {
      const g = ref.current?.getContext('2d');
      if (!live || !g) return;
      const img = new ImageData(w, h);
      maps.forEach((m, i) => paintMap(img, m, (i % project.gridW) * 128, Math.floor(i / project.gridW) * 128));
      g.putImageData(img, 0, 0);
    }, () => {});
    return () => {
      live = false;
    };
  }, [project.id, project.gridW, w, h]);
  return <canvas ref={ref} width={w} height={h} className="thumb" style={{ aspectRatio: `${w} / ${h}` }} />;
}
