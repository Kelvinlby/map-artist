/**
 * All registered agents and their live links. The only place the website talks to agents;
 * the scheduler (not written yet) will assign tasks through here.
 */

import type { AgentSettings, BuildTask, TaskEvent, TaskStatus } from '../../shared/agent-protocol.ts';
import type { AgentView, NewAgent } from '../../shared/website-api.ts';
import type { Store } from '../store.ts';
import { AgentClient } from './agent-client.ts';

/** A task event from one agent. */
export type HubTaskEventListener = (agentId: number, event: TaskEvent) => void;

export class AgentHub {
  private readonly store: Store;
  private readonly clients = new Map<number, AgentClient>();
  private readonly taskListeners = new Set<HubTaskEventListener>();

  constructor(store: Store) {
    this.store = store;
  }

  start(): void {
    for (const record of this.store.listAgents()) this.connect(new AgentClient(record));
  }

  stop(): void {
    for (const client of this.clients.values()) client.stop();
    this.clients.clear();
  }

  list(): AgentView[] {
    return [...this.clients.values()].map((c) => c.view());
  }

  add(agent: NewAgent): AgentView {
    const client = new AgentClient(this.store.addAgent(agent));
    this.connect(client);
    return client.view();
  }

  remove(id: number): boolean {
    this.clients.get(id)?.stop();
    this.clients.delete(id);
    return this.store.removeAgent(id);
  }

  async putSettings(id: number, settings: AgentSettings): Promise<AgentSettings | null> {
    const client = this.clients.get(id);
    return client ? client.putSettings(settings) : null;
  }

  get(id: number): AgentView | null {
    return this.clients.get(id)?.view() ?? null;
  }

  /** Gives the agent a task. Null when there is no such agent; throws AgentHttpError when the agent refuses. */
  async putTask(id: number, task: BuildTask): Promise<{ task: TaskStatus | null } | null> {
    const client = this.clients.get(id);
    return client ? { task: await client.putTask(task) } : null;
  }

  /** Cancels the agent's task. False when there is no such agent. */
  async cancelTask(id: number): Promise<boolean> {
    const client = this.clients.get(id);
    if (!client) return false;
    await client.cancelTask();
    return true;
  }

  /** Releases the control lock on the agent. False when there is no such agent. */
  async releaseControl(id: number): Promise<boolean> {
    const client = this.clients.get(id);
    if (!client) return false;
    await client.releaseControl();
    return true;
  }

  /** Calls the listener for every task event from any agent. Returns a function that removes it. */
  onTaskEvent(listener: HubTaskEventListener): () => void {
    this.taskListeners.add(listener);
    return () => this.taskListeners.delete(listener);
  }

  private connect(client: AgentClient): void {
    this.clients.set(client.record.id, client);
    client.onTaskEvent((event) => {
      for (const listener of this.taskListeners) listener(client.record.id, event);
    });
    client.start();
  }
}
