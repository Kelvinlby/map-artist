/** Types for the website's own HTTP API (/api/...), shared by the server and the browser UI. */

import type { AgentInfo, AgentSettings, AgentStatus, TaskEvent } from './agent-protocol.ts';

/** How the website's link to one agent is doing. */
export type LinkState =
  | 'connecting'
  | 'online'
  | 'offline'
  | 'unauthorized' // agent rejected the token
  | 'incompatible'; // agent speaks another protocol version

/** One registered agent as the UI sees it. Never includes the token. */
export interface AgentView {
  id: number;
  name: string;
  url: string;
  link: LinkState;
  /** Last error from the link, if any. */
  error: string | null;
  /** Epoch millis of the last message from the agent. */
  lastSeen: number | null;
  info: AgentInfo | null;
  status: AgentStatus | null;
  settings: AgentSettings | null;
  /** The agent's most recent task events, oldest first. Kept in memory only. */
  taskEvents: TaskEventRecord[];
}

/** A task event as received by the website. */
export interface TaskEventRecord {
  /** Epoch millis when the website received it. */
  at: number;
  event: TaskEvent;
}

/** POST /api/agents */
export interface NewAgent {
  name: string;
  url: string;
  token: string;
}

export interface ApiError {
  error: string;
}
