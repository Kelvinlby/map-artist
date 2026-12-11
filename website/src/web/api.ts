/** Browser-side client for the website API. */

import type { AgentSettings } from '../shared/agent-protocol.ts';
import type { AgentView, ApiError, NewAgent } from '../shared/website-api.ts';

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch(`/api${path}`, {
    method,
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (res.status === 204) return undefined as T;
  const data = (await res.json()) as T | ApiError;
  if (!res.ok) throw new Error((data as ApiError).error ?? `HTTP ${res.status}`);
  return data as T;
}

export const api = {
  listAgents: () => call<AgentView[]>('GET', '/agents'),
  addAgent: (agent: NewAgent) => call<AgentView>('POST', '/agents', agent),
  removeAgent: (id: number) => call<void>('DELETE', `/agents/${id}`),
  putSettings: (id: number, settings: AgentSettings) => call<AgentSettings>('PUT', `/agents/${id}/settings`, settings),
  cancelTask: (id: number) => call<void>('DELETE', `/agents/${id}/task`),
  releaseControl: (id: number) => call<void>('POST', `/agents/${id}/task/release-control`),
};
