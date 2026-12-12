/**
 * Live data for the visualizer: per agent the distance walked and the trail during the current task, and the colors
 * of the map it holds (GET /v1/task/map, polled while a task has a map). Listeners get the agents every second and a
 * map whenever its colors change.
 */

import { BLUEPRINT_BYTES } from '../shared/agent-protocol.ts';
import type { LiveAgent, LiveMap } from '../shared/website-api.ts';
import type { AgentHub } from './agents/agent-hub.ts';
import type { Dispatcher } from './queue/dispatcher.ts';
import type { Store } from './store.ts';

const TICK_MS = 1_000;
const MAP_POLL_MS = 2_000;
const TRAIL_POINTS = 600;
/** A jump longer than this between two status samples is a teleport or respawn, not walking. */
const MAX_STEP = 30;

interface Track {
  taskId: string | null;
  walked: number;
  last: [number, number] | null;
  trail: [number, number][];
  mapVersion: number;
  mapId: number | null;
  colors: string | null;
  rowsFinal: number | null;
  lastMapPoll: number;
  polling: boolean;
}

export type LiveListener = { agents(agents: LiveAgent[]): void; map(map: LiveMap): void };

export class LiveTracker {
  private readonly hub: AgentHub;
  private readonly store: Store;
  private readonly dispatcher: Dispatcher;
  private readonly tracks = new Map<number, Track>();
  private readonly listeners = new Set<LiveListener>();
  private timer: NodeJS.Timeout | null = null;
  private snapshot: LiveAgent[] = [];

  constructor(hub: AgentHub, store: Store, dispatcher: Dispatcher) {
    this.hub = hub;
    this.store = store;
    this.dispatcher = dispatcher;
  }

  start(): void {
    this.timer = setInterval(() => this.tick(), TICK_MS);
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
  }

  subscribe(listener: LiveListener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  /** The latest agent list (as sent to listeners); admins also get agent URLs. */
  agents(withUrls: boolean): LiveAgent[] {
    return withUrls ? this.snapshot : this.snapshot.map((a) => ({ ...a, url: null }));
  }

  maps(): LiveMap[] {
    return [...this.tracks.entries()].map(([agentId, t]) => ({ agentId, version: t.mapVersion, mapId: t.mapId, colors: t.colors }));
  }

  private track(id: number): Track {
    let t = this.tracks.get(id);
    if (!t) {
      t = { taskId: null, walked: 0, last: null, trail: [], mapVersion: 0, mapId: null, colors: null, rowsFinal: null, lastMapPoll: 0, polling: false };
      this.tracks.set(id, t);
    }
    return t;
  }

  private tick(): void {
    const now = Date.now();
    const views = this.hub.list(true);
    const ids = new Set(views.map((v) => v.id));
    for (const id of [...this.tracks.keys()]) if (!ids.has(id)) this.tracks.delete(id);

    this.snapshot = views.map((v) => {
      const t = this.track(v.id);
      const task = v.status?.task ?? null;
      const taskId = task?.id ?? null;
      if (taskId !== t.taskId) {
        t.taskId = taskId;
        t.walked = 0;
        t.trail = [];
        t.last = null;
        t.rowsFinal = null;
      }
      const p = v.status?.player;
      if (p && v.link === 'online') {
        const pos: [number, number] = [Math.round(p.x * 10) / 10, Math.round(p.z * 10) / 10];
        if (t.last) {
          const d = Math.hypot(pos[0] - t.last[0], pos[1] - t.last[1]);
          if (d < MAX_STEP) t.walked += d;
        }
        const tail = t.trail.at(-1);
        if (!tail || Math.hypot(pos[0] - tail[0], pos[1] - tail[1]) > 0.3) {
          t.trail.push(pos);
          if (t.trail.length > TRAIL_POINTS) t.trail.splice(0, t.trail.length - TRAIL_POINTS);
        }
        t.last = pos;
      }
      // the map: poll while the task has one
      if (task?.mapId != null && v.link === 'online') {
        if (!t.polling && now - t.lastMapPoll >= MAP_POLL_MS) void this.pollMap(v.id, t);
      } else if (!task && t.colors !== null) {
        this.setMap(v.id, t, null, null);
      }
      const queueTask = this.dispatcher.taskOfAgent(v.id);
      const project = queueTask ? this.store.project(queueTask.projectId) : null;
      return {
        ...v,
        walked: Math.round(t.walked),
        rowsFinal: t.rowsFinal ?? Math.floor((task?.pixelsVerified ?? 0) / 128),
        trail: t.trail,
        mapVersion: t.mapVersion,
        queueTask: queueTask && project
          ? { taskId: queueTask.id, projectId: project.id, projectName: project.name, idx: queueTask.idx, col: queueTask.col, row: queueTask.row }
          : null,
      };
    });
    for (const l of this.listeners) l.agents(this.snapshot);
  }

  private async pollMap(agentId: number, t: Track): Promise<void> {
    t.polling = true;
    t.lastMapPoll = Date.now();
    try {
      const map = await this.hub.getTaskMap(agentId);
      if (!map) return;
      if (typeof map.colors !== 'string' || Buffer.from(map.colors, 'base64').length !== BLUEPRINT_BYTES) return;
      if (map.colors !== t.colors || map.mapId !== t.mapId) this.setMap(agentId, t, map.mapId, map.colors);
    } catch {
      // unreachable: try again next poll
    } finally {
      t.polling = false;
    }
  }

  private setMap(agentId: number, t: Track, mapId: number | null, colors: string | null): void {
    t.mapId = mapId;
    t.colors = colors;
    t.mapVersion++;
    t.rowsFinal = colors ? this.rowsFinal(agentId, Buffer.from(colors, 'base64')) : null;
    const event: LiveMap = { agentId, version: t.mapVersion, mapId, colors };
    for (const l of this.listeners) l.map(event);
  }

  /** Rows whose pixels all match the blueprint, when the agent runs one of our tasks. */
  private rowsFinal(agentId: number, colors: Buffer): number | null {
    const task = this.dispatcher.taskOfAgent(agentId);
    const blueprint = task ? this.store.blueprint(task.id) : null;
    if (!blueprint) return null;
    let rows = 0;
    for (let y = 0; y < 128; y++) {
      let all = true;
      for (let x = 0; x < 128 && all; x++) all = colors[x + 128 * y] === blueprint[x + 128 * y];
      if (all) rows++;
    }
    return rows;
  }
}
