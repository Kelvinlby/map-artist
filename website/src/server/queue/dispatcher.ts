/**
 * The work queue: projects (one image cut into maps) in a stored order, and their tasks (one per map). The dispatcher
 * hands the first queued task, in queue order (FIFO unless an admin reorders), to each idle agent that reports a
 * platform (configured on the agent; the website never knows where it is), and keeps each running task as a lease: when
 * the agent loses the task or stays unreachable past LEASE_MS, the task goes back to the queue and is sent again from
 * scratch, to be built on whichever agent's platform takes it next.
 */

import { BLUEPRINT_BYTES, type TaskStatus } from '../../shared/agent-protocol.ts';
import type { ProjectView, QueueTaskView, QueueView } from '../../shared/website-api.ts';
import { AgentHttpError } from '../agents/agent-client.ts';
import type { AgentHub } from '../agents/agent-hub.ts';
import type { Store, TaskRecord } from '../store.ts';
import { buildTaskFor, mapName } from './agent-task.ts';

const TICK_MS = 2_000;
/** How long a running task survives without contact with its agent. */
export const LEASE_MS = 120_000;
/** After sending a task, how long to wait before an agent reporting another task means the task was lost. */
const START_GRACE_MS = 15_000;
const TERMINAL = new Set(['DONE', 'FAILED', 'CANCELLED']);
const TASK_ID = /^ma-t(\d+)-a(\d+)$/;

export class Dispatcher {
  private readonly store: Store;
  private readonly hub: AgentHub;
  private timer: NodeJS.Timeout | null = null;
  private busy = false;
  private versionNo = 1;
  private readonly listeners = new Set<(version: number) => void>();
  /** Latest progress of running tasks, by queue task id. */
  private readonly progress = new Map<number, TaskStatus>();
  /** Last time each running task's agent was online, by queue task id. */
  private readonly contact = new Map<number, number>();
  /** Reason of the last `failed` event, by agent task id. */
  private readonly failReasons = new Map<string, string>();
  private unsubscribe: (() => void) | null = null;

  constructor(store: Store, hub: AgentHub) {
    this.store = store;
    this.hub = hub;
  }

  start(): void {
    this.unsubscribe = this.hub.onTaskEvent((agentId, event) => {
      if (event.kind === 'failed' && event.reason) this.failReasons.set(event.id, event.reason);
      if (event.kind === 'done' || event.kind === 'failed') void this.tick();
    });
    this.timer = setInterval(() => void this.tick(), TICK_MS);
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.unsubscribe?.();
  }

  get version(): number {
    return this.versionNo;
  }

  /** Calls the listener whenever the queue changes. */
  onChange(listener: (version: number) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  changed(): void {
    this.versionNo++;
    for (const l of this.listeners) l(this.versionNo);
  }

  get dispatching(): boolean {
    return this.store.getValue('dispatching') === '1';
  }

  setDispatching(on: boolean): void {
    this.store.setValue('dispatching', on ? '1' : '0');
    this.changed();
    if (on) void this.tick();
  }

  /** The running queue task an agent works on, if any. */
  taskOfAgent(agentId: number): TaskRecord | null {
    return this.store.runningTasks().find((t) => t.agentId === agentId) ?? null;
  }

  // ---- queue edits ----

  /** Deletes a project; its running tasks are cancelled on their agents. */
  deleteProject(projectId: number): boolean {
    const running = this.store.tasksOf(projectId).filter((t) => t.state === 'running' && t.agentId !== null);
    if (!this.store.deleteProject(projectId)) return false;
    for (const t of running) {
      this.progress.delete(t.id);
      this.hub.cancelTask(t.agentId!).catch((e) => console.warn(`Cancel on agent ${t.agentId} failed: ${String(e)}`));
    }
    this.changed();
    return true;
  }

  reorder(ids: number[]): void {
    this.store.reorderProjects(ids);
    this.changed();
  }

  /** Puts a failed task back in the queue. */
  retry(taskId: number): boolean {
    const t = this.store.task(taskId);
    if (!t || t.state !== 'failed') return false;
    this.store.updateTask(taskId, { state: 'queued', agentId: null, agentTaskId: null, error: null, finishedAt: null });
    this.changed();
    void this.tick();
    return true;
  }

  // ---- the loop ----

  async tick(): Promise<void> {
    if (this.busy) return;
    this.busy = true;
    try {
      let changed = this.reconcile();
      if (this.dispatching) changed = (await this.assign()) || changed;
      if (changed) this.changed();
    } catch (e) {
      console.error('Dispatcher tick failed:', e);
    } finally {
      this.busy = false;
    }
  }

  /** Follows running tasks on their agents. Returns true when something changed. */
  private reconcile(): boolean {
    const now = Date.now();
    let changed = false;
    const agents = new Map(this.hub.list().map((a) => [a.id, a]));
    for (const t of this.store.runningTasks()) {
      const agent = t.agentId === null ? undefined : agents.get(t.agentId);
      if (!agent) {
        this.requeue(t, 'agent removed');
        changed = true;
        continue;
      }
      const online = agent.link === 'online' && agent.status !== null;
      if (!online) {
        if (now - (this.contact.get(t.id) ?? t.startedAt ?? now) > LEASE_MS) {
          this.requeue(t, 'agent unreachable: lease expired');
          changed = true;
        }
        continue;
      }
      this.contact.set(t.id, now);
      const st = agent.status!.task;
      if (st && st.id === t.agentTaskId) {
        const before = this.progress.get(t.id);
        this.progress.set(t.id, st);
        if (st.state === 'DONE') {
          this.finish(t, 'done', null, st.mapId);
          changed = true;
        } else if (st.state === 'FAILED' || st.state === 'CANCELLED') {
          const reason = this.failReasons.get(st.id) ?? (st.state === 'CANCELLED' ? 'cancelled on the agent' : 'failed');
          this.finish(t, 'failed', reason, st.mapId);
          changed = true;
        } else if (!before || before.state !== st.state || before.pixelsVerified !== st.pixelsVerified || before.trip !== st.trip) {
          changed = true;
        }
      } else if (now - (t.startedAt ?? 0) > START_GRACE_MS) {
        this.requeue(t, 'the agent lost the task');
        changed = true;
      }
    }
    return changed;
  }

  private finish(t: TaskRecord, state: 'done' | 'failed', error: string | null, mapId: number | null): void {
    this.store.updateTask(t.id, { state, error, mapId, finishedAt: Date.now() });
    this.progress.delete(t.id);
    this.contact.delete(t.id);
    if (t.agentTaskId) this.failReasons.delete(t.agentTaskId);
  }

  private requeue(t: TaskRecord, reason: string): void {
    console.warn(`Task ${t.id} back in the queue: ${reason}`);
    this.store.updateTask(t.id, { state: 'queued', agentId: null, agentTaskId: null, error: reason, startedAt: null });
    this.progress.delete(t.id);
    this.contact.delete(t.id);
  }

  /** Gives queued tasks to idle agents. Returns true when something changed. */
  private async assign(): Promise<boolean> {
    let changed = false;
    const running = this.store.runningTasks();
    const busyAgents = new Set(running.map((t) => t.agentId));
    for (const agent of this.hub.list()) {
      const st = agent.status;
      // only agents with a platform in their own config take tasks; the website never learns where it is
      if (busyAgents.has(agent.id) || agent.link !== 'online' || !st || !st.platform || !st.connection.online || !st.player) continue;
      if (st.account?.swap) continue; // swapping accounts: the old account is giving a task back or the new one signs in
      if (st.task && !TERMINAL.has(st.task.state)) {
        // a task of ours that is no longer assigned to this agent (it went back to the queue): stop it
        if (TASK_ID.test(st.task.id)) this.hub.cancelTask(agent.id).catch(() => {});
        continue;
      }
      const next = this.store.nextQueuedTask();
      if (!next) break;
      const project = this.store.project(next.projectId);
      const blueprint = this.store.blueprint(next.id);
      if (!project || !blueprint || blueprint.length !== BLUEPRINT_BYTES) continue;
      const attempt = next.attempt + 1;
      const agentTaskId = `ma-t${next.id}-a${attempt}`;
      let task;
      try {
        task = buildTaskFor(agentTaskId, blueprint, mapName(project, next.col, next.row));
      } catch (e) {
        this.store.updateTask(next.id, { state: 'failed', error: String(e instanceof Error ? e.message : e), finishedAt: Date.now() });
        changed = true;
        continue;
      }
      const startedAt = Date.now();
      this.store.updateTask(next.id, { state: 'running', agentId: agent.id, attempt, agentTaskId, startedAt, error: null, finishedAt: null });
      this.contact.set(next.id, startedAt);
      busyAgents.add(agent.id);
      changed = true;
      try {
        await this.hub.putTask(agent.id, task);
        console.log(`Task ${next.id} (project ${project.id} map ${next.idx}) sent to agent ${agent.name} as ${agentTaskId}`);
      } catch (e) {
        const message = e instanceof Error ? e.message : String(e);
        if (e instanceof AgentHttpError && e.status === 400) {
          this.store.updateTask(next.id, { state: 'failed', agentId: null, error: `Agent refused the task: ${message}`, finishedAt: Date.now() });
        } else {
          this.store.updateTask(next.id, { state: 'queued', agentId: null, agentTaskId: null, startedAt: null, error: `Could not start on ${agent.name}: ${message}` });
        }
        this.contact.delete(next.id);
      }
    }
    return changed;
  }

  // ---- views ----

  view(userId: number): QueueView {
    const agentNames = new Map(this.hub.list().map((a) => [a.id, a.name]));
    let place = 0;
    const projects: ProjectView[] = this.store.listProjects().map((p) => {
      const tasks: QueueTaskView[] = this.store.tasksOf(p.id).map((t) => {
        const pr = this.progress.get(t.id);
        return {
          id: t.id, idx: t.idx, col: t.col, row: t.row, state: t.state, agentId: t.agentId,
          agentName: t.agentId === null ? null : (agentNames.get(t.agentId) ?? null), attempt: t.attempt, error: t.error,
          mapId: t.mapId ?? pr?.mapId ?? null, colors: t.colors, startedAt: t.startedAt, finishedAt: t.finishedAt,
          pixelsVerified: t.state === 'running' ? (pr?.pixelsVerified ?? 0) : t.state === 'done' ? BLUEPRINT_BYTES : null,
          machineState: t.state === 'running' ? (pr?.state ?? null) : null,
        };
      });
      const open = tasks.some((t) => t.state === 'queued' || t.state === 'running');
      return {
        id: p.id, name: p.name, ownerName: p.ownerName, mine: p.ownerId === userId, gridW: p.gridW, gridH: p.gridH,
        palette: p.palette, createdAt: p.createdAt, place: open ? ++place : null, tasks,
      };
    });
    return { version: this.versionNo, dispatching: this.dispatching, projects };
  }
}
