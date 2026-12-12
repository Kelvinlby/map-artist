/**
 * One agent in the visualizer: a schematic of its platform (the map cell, the lane and the station yard of
 * doc/platform.md, drawn relative to the cell: the website never knows where it is), the map item as the agent sees it,
 * and the three metrics of the build: trip, blocks walked, rows final.
 */

import { useEffect, useRef, useState, type MouseEvent } from 'react';
import { BLUEPRINT_BYTES, type InventoryStatus } from '../../shared/agent-protocol.ts';
import type { LiveAgent, Me } from '../../shared/website-api.ts';
import { api, errorText } from '../api.ts';
import { useBlueprints, paintMap, RGBA } from './blueprints.ts';
import { phaseOf, TERMINAL } from './phases.ts';
import { AccountPanel, PlayerHead } from './AgentAccount.tsx';
import { Icon, Modal, timeAgo, toast } from './ui.tsx';
import { COLOR_BY_ID, MAP_COLORS, packedToRgb } from '../../shared/map-colors.ts';

/** Platform view, relative to the cell's center: x in [-66, 66), z in [-66, 194): the cell, the north strip, the lane to row 255. */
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
  const [open, setOpen] = useState(false);

  // A click anywhere on the card that is not on a control (or inside a modal opened from it) opens the details.
  const onCardClick = (e: MouseEvent<HTMLDivElement>) => {
    const target = e.target as HTMLElement;
    if (!e.currentTarget.contains(target)) return;
    if (target.closest('button, a, input, select, textarea, label, [role="dialog"], .backdrop')) return;
    if (window.getSelection()?.toString()) return;
    setOpen(true);
  };

  return (
    <>
    {open && <SuppliesModal name={a.name} inv={a.status?.inventory} running={running} onClose={() => setOpen(false)} />}
    <div className="card agent-card" onClick={onCardClick}>
      <div className="agent-top">
        <PlayerHead uuid={a.status?.account?.uuid ?? p?.uuid} fallback={a.name} size={30} />
        <div className="grow" style={{ minWidth: 0 }}>
          <div className="name">{a.name}</div>
          <div className="tiny faint">
            {p?.username ?? 'no player'}
            {a.status && !a.status.platform ? ' · no platform configured' : ''}
          </div>
        </div>
        <span className={`badge ${link} ${a.link === 'connecting' ? 'pulse' : ''}`}>{linkText}</span>
        {task && <span className={`badge plain ${task.state === 'DONE' ? 'ok' : task.state === 'FAILED' ? 'bad' : task.paused ? 'warn' : 'accent'}`}>{task.state}</span>}
      </div>
      <div className="agent-body">
        <div>
          <div className="canvas-label">Platform</div>
          <WorldView agent={a} colors={map?.colors ?? null} blueprint={blueprint} />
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
      <AccountPanel agent={a} me={me} />
      <div className="agent-foot">
        <div className="kv">
          {p && <span>HP <b>{p.health ?? '?'}</b></span>}
          {p && <span>Food <b>{p.food ?? '?'}</b></span>}
          {a.status?.inventory && <span>Totem <b>{a.status.inventory.totem ? 'yes' : 'no'}</b></span>}
          {task && <span>Load <b>{task.load}/{task.loads || '–'}</b></span>}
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
            <button className="btn sm icon ghost danger" title="Remove agent" aria-label="Remove agent" onClick={act(async () => {
              if (confirm(`Remove agent ${a.name}? Its running queue task goes back to the queue.`)) await api.removeAgent(a.id);
            }, 'Agent removed')}><Icon name="trash" size={16} /></button>
          </div>
        )}
      </div>
    </div>
    </>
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

function WorldView({ agent: a, colors, blueprint }: { agent: LiveAgent; colors: Uint8Array | null; blueprint: Uint8Array | null }) {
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
    if (a.status && !a.status.platform) {
      g.fillStyle = col.text;
      g.textAlign = 'center';
      g.font = '600 12px system-ui, sans-serif';
      g.fillText('No platform', W / 2, H / 2 - 16);
      g.font = '11px system-ui, sans-serif';
      ['Set it in the', "agent's config.json"].forEach((line, i) => g.fillText(line, W / 2, H / 2 + 4 + 15 * i));
      return;
    }
    // screen position of a block relative to the cell's center (x east, z south)
    const X = (x: number) => (x + 66 + PAD) * S;
    const Z = (z: number) => (z + 66 + PAD) * S;
    // ground: cell rows 0..127 and the north strip (row -1); lane column, rows 100..255
    g.fillStyle = col.strip;
    g.fillRect(X(-64), Z(-65), 128 * S, S);
    g.fillStyle = col.ground;
    g.fillRect(X(-64), Z(-64), 128 * S, 128 * S);
    g.fillStyle = col.yard;
    g.fillRect(X(-8), Z(66), 15 * S, 31 * S);
    g.fillStyle = col.lane;
    g.fillRect(X(0), Z(36), S, 156 * S);
    // the map as it stands
    // scaled here to whole device pixels and drawn 1:1, so every map row and column shows (see upscale)
    const img = cellImage(colors, blueprint, col.junk);
    if (img) {
      const dx = Math.round(X(-64) * dpr), dy = Math.round(Z(-64) * dpr);
      const dw = Math.round(X(64) * dpr) - dx, dh = Math.round(Z(64) * dpr) - dy;
      const off = new OffscreenCanvas(dw, dh);
      off.getContext('2d')!.putImageData(upscale(img, dw, dh), 0, 0);
      g.setTransform(1, 0, 0, 1, 0, 0);
      g.drawImage(off, dx, dy);
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
    }
    g.strokeStyle = col.edge;
    g.lineWidth = 1;
    g.strokeRect(X(-64) - 0.5, Z(-64) - 0.5, 128 * S + 1, 128 * S + 1);
    // stations (doc/platform.md §2)
    g.fillStyle = col.station;
    for (const dz of [66, 68, 70, 72]) g.fillRect(X(-2), Z(dz), S, S);
    g.fillRect(X(-3), Z(76), S, S);
    g.fillStyle = col.chest;
    for (let i = 0; i < 20; i++) {
      g.fillRect(X(2), Z(66 + 2 * i), S, S);
      g.fillRect(X(5), Z(66 + 2 * i), S, S);
    }
    g.fillStyle = col.text;
    g.font = '10px system-ui, sans-serif';
    g.textAlign = 'left';
    g.fillText('map', X(-64) + 2, Z(64) + 11);
    g.fillText('yard', X(8), Z(74));
    g.fillText('lane', X(3), Z(186));
  }, [a, colors, blueprint, theme, accent, W, H, dpr, ref]);

  return (
    <div style={{ position: 'relative', width: W, height: H }}>
      <canvas ref={ref} className="world-canvas" style={{ width: W, height: H }} />
      <BotLayer agent={a} width={W} height={H} accent={accent} dark={theme === 'dark'} />
    </div>
  );
}

/** Screen position of a point relative to the cell's center (fractional blocks). */
const SX = (x: number) => (x + 66 + PAD) * S;
const SZ = (z: number) => (z + 66 + PAD) * S;

/** A jump this far (blocks) between two samples is a teleport or respawn: the dot moves there at once. */
const TELEPORT = 24;
/** How long past the newest sample the dot keeps moving at the last speed before it waits (ms). */
const EXTRAPOLATE_MAX_MS = 1500;
/** Time constant (ms) of the easing that takes the dot onto the newest track instead of jumping. */
const EASE_MS = 250;

interface Sample { t: number; x: number; z: number }

/**
 * The bot's dot (and, while the map is held, its update ring) on a transparent canvas over the platform view, drawn
 * every animation frame. Status arrives about once a second: between samples the dot keeps going at the speed of the
 * last two samples (for at most EXTRAPOLATE_MAX_MS), and a new sample does not move it at once; it eases from where it
 * is drawn onto the new track. Agents without platformPos: the dot on the lane at the held row, while holding.
 */
function BotLayer({ agent: a, width, height, accent, dark }: { agent: LiveAgent; width: number; height: number; accent: string; dark: boolean }) {
  const { ref, dpr } = useCanvas(width, height);
  const samples = useRef<{ prev: Sample | null; last: Sample | null }>({ prev: null, last: null });
  const shown = useRef<{ x: number; z: number; t: number } | null>(null);
  const task = a.status?.task;
  const holding = task?.state === 'BUILD.HOLD' && task.holdRow >= 0;
  const pos = a.status?.player?.platformPos ?? (holding ? { x: 0.5, z: -64 + task!.holdRow + 0.5 } : null);
  const state = useRef({ holding, accent, dark, visible: pos !== null });
  state.current = { holding, accent, dark, visible: pos !== null };

  // a new sample with every status the agent sends (about once a second), moved or not: standing still is speed 0
  const px = pos?.x;
  const pz = pos?.z;
  const seen = a.lastSeen;
  useEffect(() => {
    if (px === undefined || pz === undefined) {
      samples.current = { prev: null, last: null };
      shown.current = null;
      return;
    }
    const s = samples.current;
    const now = performance.now();
    const next = { t: now, x: px, z: pz };
    if (s.last && Math.hypot(px - s.last.x, pz - s.last.z) > TELEPORT) {
      samples.current = { prev: null, last: next };
      shown.current = { x: px, z: pz, t: now };
    } else {
      samples.current = { prev: s.last, last: next };
    }
  }, [px, pz, seen]);

  useEffect(() => {
    let frame = 0;
    const draw = () => {
      frame = requestAnimationFrame(draw);
      const g = ref.current?.getContext('2d');
      if (!g) return;
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
      g.clearRect(0, 0, width, height);
      const { prev, last } = samples.current;
      if (!state.current.visible || !last) return;
      const now = performance.now();
      // where the track says the bot is now: the last sample plus the last speed, for a while
      let tx = last.x;
      let tz = last.z;
      if (prev && last.t > prev.t) {
        const dt = last.t - prev.t;
        const ahead = Math.min(now - last.t, EXTRAPOLATE_MAX_MS, dt);
        tx += ((last.x - prev.x) / dt) * ahead;
        tz += ((last.z - prev.z) / dt) * ahead;
      }
      // ease the drawn dot onto the track (no jump when a sample lands)
      const cur = shown.current;
      if (!cur) {
        shown.current = { x: tx, z: tz, t: now };
      } else {
        const k = 1 - Math.exp(-(now - cur.t) / EASE_MS);
        shown.current = { x: cur.x + (tx - cur.x) * k, z: cur.z + (tz - cur.z) * k, t: now };
      }
      const bx = SX(shown.current.x);
      const bz = SZ(shown.current.z);
      const st = state.current;
      if (st.holding) {
        g.strokeStyle = '#378add';
        g.lineWidth = 1.5;
        g.beginPath();
        g.arc(bx, bz, 127 * S, 0, Math.PI * 2);
        g.stroke();
      }
      g.fillStyle = st.accent;
      g.strokeStyle = st.dark ? '#000' : '#fff';
      g.lineWidth = 2;
      g.beginPath();
      g.arc(bx, bz, 4.5, 0, Math.PI * 2);
      g.fill();
      g.stroke();
    };
    frame = requestAnimationFrame(draw);
    return () => cancelAnimationFrame(frame);
  }, [ref, dpr, width, height]);

  return <canvas ref={ref} style={{ position: 'absolute', inset: 0, width, height, pointerEvents: 'none' }} />;
}

/**
 * A 128x128 map image scaled by nearest neighbour to w x h device pixels: device column d shows map column
 * floor(d * 128 / w). The browser's own scaling (CSS image-rendering: pixelated, drawImage without smoothing) at a
 * fractional ratio such as 1.25 DPR samples some device pixels exactly on a map pixel's edge and picks either side
 * column by column, so a map row looked a device pixel short in one view and not in the other.
 */
function upscale(src: ImageData, w: number, h: number): ImageData {
  const out = new ImageData(w, h);
  const s = new Uint32Array(src.data.buffer);
  const o = new Uint32Array(out.data.buffer);
  const cols = new Int32Array(w);
  for (let x = 0; x < w; x++) cols[x] = Math.floor((x * 128) / w);
  for (let y = 0; y < h; y++) {
    const row = Math.floor((y * 128) / h) * 128;
    for (let x = 0; x < w; x++) o[y * w + x] = s[row + cols[x]!]!;
  }
  return out;
}

/** The map preview's canvas size in device pixels: its CSS box less the 1 px border on each side. */
function mapDevicePx(): number {
  return Math.round((MAP_PX - 2) * (window.devicePixelRatio || 1));
}

function MapView({ colors, blueprint }: { colors: Uint8Array | null; blueprint: Uint8Array | null }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const px = mapDevicePx();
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
    g.putImageData(upscale(img, px, px), 0, 0);
  }, [colors, blueprint, px]);
  return <canvas ref={ref} width={px} height={px} className="map-canvas" style={{ width: MAP_PX, height: MAP_PX }} />;
}

/** Map color id for every block item id of the color table (doc/map-colors.md). */
const COLOR_OF_ITEM: ReadonlyMap<string, number> = new Map(MAP_COLORS.flatMap((c) => c.blocks.map((b) => [`minecraft:${b}`, c.id] as const)));

/** The map color an item id or color token stands for, or null. */
function colorOf(key: string): number | null {
  const m = /^color:(\d+)$/.exec(key);
  if (m) return Number(m[1]);
  return COLOR_OF_ITEM.get(key) ?? null;
}

/** An item id or color token as a short label: "red concrete", "any color_red block". */
function itemName(key: string): string {
  const m = /^color:(\d+)$/.exec(key);
  if (m) return `any ${(COLOR_BY_ID.get(Number(m[1]))?.name ?? `color ${m[1]}`).replace(/^COLOR_/, '').toLowerCase().replaceAll('_', ' ')} block`;
  return key.replace(/^minecraft:/, '').replaceAll('_', ' ');
}

/** The color card of the map art converter: the color's three shades, or an empty card for items without a color. */
function ColorCard({ item }: { item: string }) {
  const id = colorOf(item);
  const color = id === null ? undefined : COLOR_BY_ID.get(id);
  if (!color) return <span className="swatch none" aria-hidden="true" />;
  return (
    <span className="swatch" title={color.name.toLowerCase().replaceAll('_', ' ')}>
      {[2, 1, 0].map((s) => { const rgb = packedToRgb(color.id * 4 + s)!; return <span key={s} style={{ background: `rgb(${rgb.join(',')})` }} />; })}
    </span>
  );
}

const fmt = (n: number | undefined) => (n === undefined ? '–' : n.toLocaleString());

/**
 * The agent's details: the build materials (carried, in the restock chests as last read, still needed by the remaining
 * trips) and every tool carried with its durability.
 */
function SuppliesModal({ name, inv, running, onClose }: { name: string; inv: InventoryStatus | null | undefined; running: boolean; onClose: () => void }) {
  return (
    <Modal title={`${name}: materials and tools`} size="wide" onClose={onClose} footer={<button className="btn" onClick={onClose}>Close</button>}>
      {inv ? <Supplies inv={inv} running={running} /> : <p className="muted" style={{ margin: 0 }}>No inventory: the agent is offline or cannot run tasks.</p>}
    </Modal>
  );
}

function Supplies({ inv, running }: { inv: InventoryStatus; running: boolean }) {
  const chests = inv.chests ?? null;
  const needed = inv.needed ?? null;
  const keys = [...new Set([...Object.keys(needed ?? {}), ...Object.keys(chests ?? {}), ...Object.keys(inv.items)])]
    .sort((x, y) => (needed?.[y] ?? 0) - (needed?.[x] ?? 0) || x.localeCompare(y));
  return (
    <div className="supplies">
      <section>
        <h3>Materials</h3>
        {keys.length === 0 ? (
          <p className="faint small">Nothing carried{running ? '; chest counts appear once the bot reads its restock chests' : ''}.</p>
        ) : (
          <table className="table compact">
            <thead>
              <tr><th>Block</th><th className="num">Carried</th><th className="num" title="Restock chests, as last read during this task">In chests</th><th className="num" title="Estimated blocks the remaining trips still place">Needed</th></tr>
            </thead>
            <tbody>
              {keys.map((k) => {
                const have = (inv.items[k] ?? 0) + (chests?.[k] ?? 0);
                const need = needed?.[k];
                const short = chests !== null && k in chests && need !== undefined && have < need;
                return (
                  <tr key={k} className={short ? 'short' : undefined} title={short ? `Short by about ${(need - have).toLocaleString()}` : undefined}>
                    <td><span className="item-cell"><ColorCard item={k} /><span>{itemName(k)}</span></span></td>
                    <td className="num">{fmt(inv.items[k])}</td>
                    <td className="num">{chests ? fmt(chests[k]) : '–'}</td>
                    <td className="num">{fmt(need)}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
        <p className="faint small">
          {running && !chests ? 'Chest counts appear once the bot reads its restock chests. ' : ''}
          {running ? 'In chests is what the bot last saw in each restock chest; needed is an estimate for the remaining trips, with mined blocks reused. Red: carried and in chests together fall short.' : 'Chest counts and needs are known only while a task runs.'}
        </p>
      </section>
      <section>
        <h3>Tools</h3>
        {inv.tools.length === 0 ? <p className="faint small">No tools carried.</p> : (
          <div className="tools">
            {inv.tools.map((t, i) => {
              const f = t.maxDurability > 0 ? t.durability / t.maxDurability : 0;
              return (
                <div key={i} className="tool">
                  <span className="tool-name">{itemName(t.item)}{t.mending && <span className="faint"> · mending</span>}</span>
                  <div className={`progress ${f < 0.1 ? 'bad' : f < 0.3 ? 'warn' : ''}`}><div style={{ width: `${Math.round(f * 100)}%` }} /></div>
                  <span className="num">{t.durability.toLocaleString()} / {t.maxDurability.toLocaleString()}</span>
                </div>
              );
            })}
          </div>
        )}
        <div className="kv" style={{ marginTop: 12 }}>
          <span>Food <b>{inv.food}</b></span>
          <span>Totem <b>{inv.totem ? 'yes' : 'no'}</b></span>
        </div>
      </section>
    </div>
  );
}
