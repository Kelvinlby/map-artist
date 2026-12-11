/**
 * All registered agents and their live links. The only place the website talks to agents;
 * the scheduler (not written yet) will assign tasks through here.
 */

import type { AgentSettings } from '../../shared/agent-protocol.ts';
import type { AgentView, NewAgent } from '../../shared/website-api.ts';
import type { Store } from '../store.ts';
import { AgentClient } from './agent-client.ts';

export class AgentHub {
  private readonly store: Store;
  private readonly clients = new Map<number, AgentClient>();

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

  private connect(client: AgentClient): void {
    this.clients.set(client.record.id, client);
    client.start();
  }
}
