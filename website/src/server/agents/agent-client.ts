/**
 * The website's link to one agent: checks /v1/info, then follows /v1/events and keeps the
 * latest status and settings, and the recent task events. Reconnects with backoff until stopped. See protocol/agent-api.md.
 */

import {
  PROTOCOL_VERSION,
  type AgentInfo,
  type AgentSettings,
  type AgentStatus,
  type BuildTask,
  type TaskEvent,
  type TaskMap,
  type TaskStatus,
} from '../../shared/agent-protocol.ts';
import type { AgentView, LinkState, TaskEventRecord } from '../../shared/website-api.ts';
import type { AgentRecord } from '../store.ts';
import { parseSse } from './sse.ts';

const REQUEST_TIMEOUT_MS = 5_000;
/** The agent sends status every second; this long without any event means the link is dead. */
const SILENCE_TIMEOUT_MS = 10_000;
const MIN_BACKOFF_MS = 1_000;
const MAX_BACKOFF_MS = 30_000;
/** Task events kept per agent for the UI. */
const TASK_EVENT_HISTORY = 50;

export type TaskEventListener = (event: TaskEvent) => void;

export class AgentHttpError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

export class AgentClient {
  readonly record: AgentRecord;
  private link: LinkState = 'connecting';
  private error: string | null = null;
  private lastSeen: number | null = null;
  private info: AgentInfo | null = null;
  private status: AgentStatus | null = null;
  private settings: AgentSettings | null = null;
  private taskEvents: TaskEventRecord[] = [];
  private readonly taskListeners = new Set<TaskEventListener>();
  private readonly stopper = new AbortController();

  constructor(record: AgentRecord) {
    this.record = record;
  }

  start(): void {
    void this.run();
  }

  stop(): void {
    this.stopper.abort();
  }

  view(): AgentView {
    const { id, name, url } = this.record;
    return {
      id, name, url,
      link: this.link,
      error: this.error,
      lastSeen: this.lastSeen,
      info: this.info,
      status: this.status,
      settings: this.settings,
      taskEvents: [...this.taskEvents],
      cell: this.record.cell ? { ...this.record.cell } : null,
    };
  }

  /** Calls the listener for every `task` event from now on. Returns a function that removes it. */
  onTaskEvent(listener: TaskEventListener): () => void {
    this.taskListeners.add(listener);
    return () => this.taskListeners.delete(listener);
  }

  /** PUT /v1/task. Throws AgentHttpError 409 when a task is running, 400 on a bad task, 503 when the agent cannot run tasks. */
  async putTask(task: BuildTask): Promise<TaskStatus | null> {
    const status = await this.request<TaskStatus | null>('/v1/task', { method: 'PUT', body: JSON.stringify(task) });
    if (this.status) this.status = { ...this.status, task: status ?? null };
    return status ?? null;
  }

  /** DELETE /v1/task: cancel the current task (no-op when there is none). */
  async cancelTask(): Promise<void> {
    await this.request<void>('/v1/task', { method: 'DELETE' });
  }

  /** GET /v1/task/map: the held map's colors, or null when the agent has none (404, or an agent without the route). */
  async getTaskMap(): Promise<TaskMap | null> {
    try {
      return await this.request<TaskMap>('/v1/task/map');
    } catch (e) {
      if (e instanceof AgentHttpError && (e.status === 404 || e.status === 503)) return null;
      throw e;
    }
  }

  /** POST /v1/task/release-control: let a player take over; the task pauses until control is locked again. */
  async releaseControl(): Promise<void> {
    await this.request<void>('/v1/task/release-control', { method: 'POST' });
  }

  async putSettings(settings: AgentSettings): Promise<AgentSettings> {
    this.settings = await this.request<AgentSettings>('/v1/settings', {
      method: 'PUT',
      body: JSON.stringify(settings),
    });
    return this.settings;
  }

  private async run(): Promise<void> {
    let backoff = MIN_BACKOFF_MS;
    while (!this.stopper.signal.aborted) {
      try {
        const info = await this.request<AgentInfo>('/v1/info');
        this.info = info;
        if (info.protocol !== PROTOCOL_VERSION) {
          this.setLink('incompatible', `Agent speaks protocol ${info.protocol}, website speaks ${PROTOCOL_VERSION}`);
        } else {
          this.settings = await this.request<AgentSettings>('/v1/settings');
          await this.follow(() => {
            backoff = MIN_BACKOFF_MS;
          });
          if (!this.stopper.signal.aborted) this.setLink('offline', 'Event stream ended');
        }
      } catch (e) {
        if (this.stopper.signal.aborted) break;
        if (e instanceof AgentHttpError && e.status === 401) this.setLink('unauthorized', 'Agent rejected the token');
        else this.setLink('offline', describe(e));
      }
      // an incompatible or unauthorized agent will not fix itself quickly: retry slowly
      const wait = this.link === 'offline' ? backoff : MAX_BACKOFF_MS;
      backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
      await sleep(wait, this.stopper.signal);
    }
  }

  /** Reads /v1/events until it ends, goes silent, or the client stops. */
  private async follow(onOpen: () => void): Promise<void> {
    const conn = new AbortController();
    const signal = AbortSignal.any([this.stopper.signal, conn.signal]);
    let lastEvent = Date.now();
    const watchdog = setInterval(() => {
      if (Date.now() - lastEvent > SILENCE_TIMEOUT_MS) conn.abort(new Error('Agent went silent'));
    }, 1_000);
    try {
      const res = await fetch(this.url('/v1/events'), { headers: this.headers(), signal });
      if (!res.ok || !res.body) throw new AgentHttpError(res.status, `GET /v1/events: HTTP ${res.status}`);
      this.setLink('online', null);
      onOpen();
      for await (const ev of parseSse(res.body)) {
        lastEvent = Date.now();
        this.lastSeen = lastEvent;
        if (ev.event === 'status') this.status = JSON.parse(ev.data) as AgentStatus;
        else if (ev.event === 'settings') this.settings = JSON.parse(ev.data) as AgentSettings;
        else if (ev.event === 'task') this.taskEvent(JSON.parse(ev.data) as TaskEvent);
      }
    } catch (e) {
      if (conn.signal.aborted && !this.stopper.signal.aborted) throw conn.signal.reason;
      throw e;
    } finally {
      clearInterval(watchdog);
      conn.abort();
    }
  }

  private taskEvent(event: TaskEvent): void {
    this.taskEvents.push({ at: Date.now(), event });
    if (this.taskEvents.length > TASK_EVENT_HISTORY) this.taskEvents.splice(0, this.taskEvents.length - TASK_EVENT_HISTORY);
    for (const listener of this.taskListeners) {
      try {
        listener(event);
      } catch (e) {
        console.error(`Task event listener failed for agent ${this.record.id}:`, e);
      }
    }
  }

  private async request<T>(path: string, init: RequestInit = {}): Promise<T> {
    const res = await fetch(this.url(path), {
      ...init,
      headers: { ...this.headers(), ...(init.body ? { 'Content-Type': 'application/json' } : {}) },
      signal: AbortSignal.any([this.stopper.signal, AbortSignal.timeout(REQUEST_TIMEOUT_MS)]),
    });
    const text = await res.text();
    if (!res.ok) {
      let message = `HTTP ${res.status}`;
      try {
        message = (JSON.parse(text) as { error?: string }).error ?? message;
      } catch {
        // not JSON
      }
      throw new AgentHttpError(res.status, `${init.method ?? 'GET'} ${path}: ${message}`);
    }
    this.lastSeen = Date.now();
    return (text ? JSON.parse(text) : undefined) as T;
  }

  private url(path: string): string {
    return this.record.url + path;
  }

  private headers(): Record<string, string> {
    return { Authorization: `Bearer ${this.record.token}` };
  }

  private setLink(link: LinkState, error: string | null): void {
    this.link = link;
    this.error = error;
  }
}

function describe(e: unknown): string {
  if (e instanceof Error) {
    const cause = (e as { cause?: unknown }).cause;
    return cause instanceof Error ? `${e.message}: ${cause.message}` : e.message;
  }
  return String(e);
}

function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const t = setTimeout(resolve, ms);
    signal.addEventListener('abort', () => { clearTimeout(t); resolve(); }, { once: true });
  });
}
