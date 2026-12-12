/**
 * One agent in the visualizer: a top view of its platform (the map cell, the lane and the station yard of
 * doc/platform.md) with the bot's position and trail, the map item as the agent sees it, and the three metrics of the
 * build: trip, blocks walked, rows final.
 */

import { useEffect, useRef, useState } from 'react';
import { BLUEPRINT_BYTES } from '../../shared/agent-protocol.ts';
import type { LiveAgent, Me } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { useBlueprints, paintMap, RGBA } from './blueprints.ts';
import { phaseOf, TERMINAL } from './phases.ts';
import { CellModal } from './CellModal.tsx';
import { Icon, timeAgo, toast } from './ui.tsx';

/** World view: blocks x in [cx-66, cx+66), z in [cz-66, cz+194): the cell, the north strip, the lane to row 255. */
const VIEW_W = 132;
const VIEW_H = 260;
const PAD = 2;
/** The map preview's size; the platform view is as tall as the map plus the metrics under it. */
export const MAP_PX = 200;
const WORLD_PX = 304;
const S = WORLD_PX / (VIEW_H + PAD * 2);

interface Props {
  agent: LiveAgent;
  map: { version: number; mapId: number | null; colors: Uint8Array | null } | undefined;
  me: Me;
}

export function AgentCard({ agent: a, map, me }: Props) {
  const admin = me.role === 'admin';
  const task = a.status?.task ?? null;
  const running = task !== null && !TERMINAL.has(task.state);
  const blueprints = useBlueprints(a.queueTask?.projectId ?? null);
  const blueprint = a.queueTask && blueprints ? (blueprints[a.queueTask.idx] ?? null) : null;
  const [phase, desc] = phaseOf(task?.state);
  const [editCell, setEditCell] = useState(false);

  const act = (f: () => Promise<unknown>, done?: string) => async () => {
    try {
      await f();
      if (done) toast(done);
    } catch (e) {
      toast(errorText(e));
    }
  };

  const link = a.link === 'online' ? (a.status?.connection.online ? 'ok' : 'warn') : a.link === 'connecting' ? 'warn' : 'bad';
  const linkText = a.link !== 'online' ? a.link : a.status?.connection.online ? 'in game' : a.status?.connection.inQueue ? `queue #${a.status.connection.queuePosition}` : 'not in game';
  const p = a.status?.player;
  const percent = task ? Math.floor((task.pixelsVerified / BLUEPRINT_BYTES) * 100) : 0;

  return (
    <div className="card agent-card">
      <div className="agent-top">
        <span className="avatar" style={{ borderRadius: 9 }}>{a.name.slice(0, 1)}</span>
        <div className="grow" style={{ minWidth: 0 }}>
          <div className="name">{a.name}</div>
          <div className="tiny faint">
            {p?.username ?? 'no player'}
            {a.cell ? ` · cell (${a.cell.a}, ${a.cell.b}) G=${a.cell.groundY}` : ' · no home platform'}
          </div>
        </div>
        <span className={`badge ${link} ${a.link === 'connecting' ? 'pulse' : ''}`}>{linkText}</span>
        {task && <span className={`badge plain ${task.state === 'DONE' ? 'ok' : task.state === 'FAILED' ? 'bad' : task.paused ? 'warn' : 'accent'}`}>{task.state}</span>}
      </div>
      <div className="agent-body">
        <div>
          <div className="canvas-label">Platform</div>
          <WorldView agent={a} colors={map?.colors ?? null} blueprint={blueprint} isAdmin={admin} />
        </div>
        <div className="agent-side">
          <div className="canvas-label" title={a.queueTask ? `${a.queueTask.projectName}, map ${a.queueTask.col + 1},${a.queueTask.row + 1}` : undefined}>
            Map{map?.mapId != null ? ` #${map.mapId}` : ''}
            {a.queueTask ? ` · ${a.queueTask.projectName} ${a.queueTask.col + 1},${a.queueTask.row + 1}` : ''}
          </div>
          <MapView colors={map?.colors ?? null} blueprint={blueprint} />
          <div className="phase" title={task?.paused ? `Paused: ${task.paused.reason}${task.paused.item ? ` (${task.paused.item})` : ''}` : desc}>
            {task?.paused ? `Paused: ${task.paused.item ?? task.paused.reason}` : phase}
          </div>
          <div className="metrics">
            <div className="metric"><div className="k">Trip</div><div className="v">{task ? <>{task.trip}<span className="of">/{task.trips || '–'}</span></> : '–'}</div></div>
            <div className="metric"><div className="k">Walked</div><div className="v">{task ? a.walked.toLocaleString() : '–'}</div></div>
            <div className="metric"><div className="k">Rows final</div><div className="v">{task ? <>{a.rowsFinal}<span className="of">/128</span></> : '–'}</div></div>
          </div>
          <div className="progress" title={task ? `${task.pixelsVerified.toLocaleString()} of 16,384 pixels verified${task.defects ? `, ${task.defects} defects` : ''}` : undefined}>
            <div style={{ width: `${percent}%` }} />
          </div>
        </div>
      </div>
      <div className="agent-foot">
        <div className="kv">
          {p && <span>HP <b>{p.health ?? '?'}</b></span>}
          {p && <span>Food <b>{p.food ?? '?'}</b></span>}
          {a.status?.inventory && <span>Totem <b>{a.status.inventory.totem ? 'yes' : 'no'}</b></span>}
          {task && <span>Load <b>{task.load}/{task.loads || '–'}</b></span>}
          {p && <span className="faint">{Math.floor(p.x)}, {Math.floor(p.y)}, {Math.floor(p.z)}</span>}
          {a.link !== 'online' && <span className="faint">{a.error ?? ''} · seen {timeAgo(a.lastSeen)}</span>}
        </div>
        {admin && (
          <div className="agent-actions">
            {running && a.link === 'online' && (
              <>
                <button className="btn sm" onClick={act(() => api.releaseControl(a.id), 'Control released')}>Release control</button>
                <button className="btn sm danger" onClick={act(async () => {
                  if (confirm(`Cancel the task on ${a.name}? A queued map goes back to the queue only through Retry.`)) await api.cancelTask(a.id);
                })}>Cancel task</button>
              </>
            )}
            <span className="grow" />
            <button className={`btn sm icon ghost ${a.settings?.enabled ? 'on' : ''}`} disabled={a.link !== 'online'}
              title={`Map Artist module is ${a.settings?.enabled ? 'on' : 'off'}: click to turn it ${a.settings?.enabled ? 'off' : 'on'}`}
              aria-label={a.settings?.enabled ? 'Turn module off' : 'Turn module on'}
              onClick={act(() => api.putSettings(a.id, { dropDespawnSeconds: 180, ...a.settings, enabled: !a.settings?.enabled }))}>
              <Icon name="power" size={16} />
            </button>
            <button className="btn sm icon ghost" title="Home platform" aria-label="Home platform" onClick={() => setEditCell(true)}><Icon name="map" size={16} /></button>
            <button className="btn sm icon ghost danger" title="Remove agent" aria-label="Remove agent" onClick={act(async () => {
              if (confirm(`Remove agent ${a.name}? Its running queue task goes back to the queue.`)) await api.removeAgent(a.id);
            }, 'Agent removed')}><Icon name="trash" size={16} /></button>
          </div>
        )}
      </div>
      {editCell && <CellModal agent={a} onClose={() => setEditCell(false)} />}
    </div>
  );
}

function useThemeName(): string {
  const [t, setT] = useState(document.documentElement.dataset.theme ?? 'light');
  useEffect(() => {
    const obs = new MutationObserver(() => setT(document.documentElement.dataset.theme ?? 'light'));
    obs.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    return () => obs.disconnect();
  }, []);
  return t;
}

function useCanvas(width: number, height: number) {
  const ref = useRef<HTMLCanvasElement>(null);
  const dpr = Math.min(2, window.devicePixelRatio || 1);
  useEffect(() => {
    const c = ref.current;
    if (!c) return;
    c.width = width * dpr;
    c.height = height * dpr;
  }, [width, height, dpr]);
  return { ref, dpr };
}

/** Pixels of the map that are final (equal to the blueprint) get their color; others are junk (gray); 0 is undrawn. */
function cellImage(colors: Uint8Array | null, blueprint: Uint8Array | null, junk: [number, number, number]): ImageData | null {
  if (!colors) return null;
  const img = new ImageData(128, 128);
  for (let i = 0; i < 128 * 128; i++) {
    const v = colors[i]!;
    if (v === 0) continue;
    const o = i * 4;
    if (blueprint && blueprint[i] !== v) {
      img.data[o] = junk[0];
      img.data[o + 1] = junk[1];
      img.data[o + 2] = junk[2];
      img.data[o + 3] = 255;
    } else {
      img.data[o] = RGBA[v * 4]!;
      img.data[o + 1] = RGBA[v * 4 + 1]!;
      img.data[o + 2] = RGBA[v * 4 + 2]!;
      img.data[o + 3] = 255;
    }
  }
  return img;
}

function WorldView({ agent: a, colors, blueprint, isAdmin }: { agent: LiveAgent; colors: Uint8Array | null; blueprint: Uint8Array | null; isAdmin: boolean }) {
  const W = (VIEW_W + PAD * 2) * S;
  const H = (VIEW_H + PAD * 2) * S;
  const { ref, dpr } = useCanvas(W, H);
  const theme = useThemeName();
  const accent = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim() || '#4f6df5';

  useEffect(() => {
    const c = ref.current;
    const g = c?.getContext('2d');
    if (!c || !g) return;
    const dark = theme === 'dark';
    const col = {
      bg: dark ? '#1b1e24' : '#f3f4f6',
      ground: dark ? '#263022' : '#c9dfae',
      strip: dark ? '#2e3a29' : '#b9d39a',
      lane: dark ? '#3a4431' : '#eef4e4',
      yard: dark ? '#2b3027' : '#e4ead9',
      edge: dark ? '#5f6b5a' : '#55604f',
      text: dark ? '#a3a9b7' : '#5b6170',
      chest: '#ba7517',
      station: dark ? '#9a7b55' : '#8f7748',
      junk: (dark ? [92, 92, 88] : [138, 138, 132]) as [number, number, number],
    };
    g.setTransform(dpr, 0, 0, dpr, 0, 0);
    g.clearRect(0, 0, W, H);
    g.fillStyle = col.bg;
    g.fillRect(0, 0, W, H);
    const cell = a.cell;
    if (!cell) {
      g.fillStyle = col.text;
      g.font = '12px system-ui, sans-serif';
      g.textAlign = 'center';
      g.fillText('No home platform set', W / 2, H / 2 - 8);
      g.fillText(isAdmin ? 'Set one with the map button' : 'An admin sets it', W / 2, H / 2 + 10);
      return;
    }
    const cx = 128 * cell.a;
    const cz = 128 * cell.b;
    // screen position of block (x, z)
    const X = (x: number) => (x - (cx - 66) + PAD) * S;
    const Z = (z: number) => (z - (cz - 66) + PAD) * S;
    // ground: cell rows 0..127 and the north strip (row -1); lane column, rows 100..255
    g.fillStyle = col.strip;
    g.fillRect(X(cx - 64), Z(cz - 65), 128 * S, S);
    g.fillStyle = col.ground;
    g.fillRect(X(cx - 64), Z(cz - 64), 128 * S, 128 * S);
    g.fillStyle = col.yard;
    g.fillRect(X(cx - 8), Z(cz + 66), 15 * S, 31 * S);
    g.fillStyle = col.lane;
    g.fillRect(X(cx), Z(cz + 36), S, 156 * S);
    // the map as it stands
    const img = cellImage(colors, blueprint, col.junk);
    if (img) {
      const off = new OffscreenCanvas(128, 128);
      off.getContext('2d')!.putImageData(img, 0, 0);
      g.imageSmoothingEnabled = false;
      g.drawImage(off, X(cx - 64), Z(cz - 64), 128 * S, 128 * S);
    }
    g.strokeStyle = col.edge;
    g.lineWidth = 1;
    g.strokeRect(X(cx - 64) - 0.5, Z(cz - 64) - 0.5, 128 * S + 1, 128 * S + 1);
    // stations (doc/platform.md §2)
    g.fillStyle = col.station;
    for (const dz of [66, 68, 70, 72]) g.fillRect(X(cx - 2), Z(cz + dz), S, S);
    g.fillRect(X(cx - 3), Z(cz + 76), S, S);
    g.fillStyle = col.chest;
    for (let i = 0; i < 20; i++) {
      g.fillRect(X(cx + 2), Z(cz + 66 + 2 * i), S, S);
      g.fillRect(X(cx + 5), Z(cz + 66 + 2 * i), S, S);
    }
    g.fillStyle = col.text;
    g.font = '10px system-ui, sans-serif';
    g.textAlign = 'left';
    g.fillText('map', X(cx - 64) + 2, Z(cz + 64) + 11);
    g.fillText('yard', X(cx + 8), Z(cz + 74));
    g.fillText('lane', X(cx + 3), Z(cz + 186));
    // the bot
    const p = a.status?.player;
    if (a.trail.length > 1) {
      g.strokeStyle = accent;
      g.globalAlpha = 0.35;
      g.lineWidth = 1.5;
      g.beginPath();
      a.trail.forEach(([x, z], i) => (i ? g.lineTo(X(x), Z(z)) : g.moveTo(X(x), Z(z))));
      g.stroke();
      g.globalAlpha = 1;
    }
    if (p) {
      const inView = p.x >= cx - 66 && p.x < cx + 66 && p.z >= cz - 66 && p.z < cz + 194;
      const bx = Math.max(X(cx - 66) + 6, Math.min(X(cx + 66) - 6, X(p.x)));
      const bz = Math.max(Z(cz - 66) + 6, Math.min(Z(cz + 194) - 6, Z(p.z)));
      if (a.status?.task?.state === 'BUILD.HOLD' && inView) {
        g.strokeStyle = '#378add';
        g.lineWidth = 1.5;
        g.beginPath();
        g.arc(bx, bz, 127 * S, 0, Math.PI * 2);
        g.stroke();
      }
      g.fillStyle = accent;
      g.strokeStyle = dark ? '#000' : '#fff';
      g.lineWidth = 2;
      g.beginPath();
      g.arc(bx, bz, inView ? 4.5 : 3.5, 0, Math.PI * 2);
      g.fill();
      g.stroke();
      if (!inView) {
        g.fillStyle = col.text;
        g.textAlign = bx > W / 2 ? 'right' : 'left';
        g.fillText(`away: ${Math.floor(p.x)}, ${Math.floor(p.z)}`, bx + (bx > W / 2 ? -8 : 8), bz + 4);
      }
    }
  }, [a, colors, blueprint, theme, accent, W, H, dpr, ref, isAdmin]);

  return <canvas ref={ref} className="world-canvas" style={{ width: W, height: H }} />;
}

function MapView({ colors, blueprint }: { colors: Uint8Array | null; blueprint: Uint8Array | null }) {
  const ref = useRef<HTMLCanvasElement>(null);
  useEffect(() => {
    const g = ref.current?.getContext('2d');
    if (!g) return;
    const img = new ImageData(128, 128);
    // a faint ghost of the blueprint under what the map holds so far
    if (blueprint) paintMap(img, blueprint, 0, 0, 0.16);
    if (colors) {
      for (let i = 0; i < 128 * 128; i++) {
        const v = colors[i]!;
        if (v === 0) continue;
        img.data.set([RGBA[v * 4]!, RGBA[v * 4 + 1]!, RGBA[v * 4 + 2]!, 255], i * 4);
      }
    }
    g.clearRect(0, 0, 128, 128);
    g.putImageData(img, 0, 0);
  }, [colors, blueprint]);
  return <canvas ref={ref} width={128} height={128} className="map-canvas" style={{ width: MAP_PX, height: MAP_PX }} />;
}
