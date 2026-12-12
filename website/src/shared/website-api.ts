/** Types for the website's own HTTP API (/api/...), shared by the server and the browser UI. */

import type { AgentInfo, AgentSettings, AgentStatus, TaskEvent } from './agent-protocol.ts';

export type Role = 'admin' | 'user';

/** How the website's link to one agent is doing. */
export type LinkState =
  | 'connecting'
  | 'online'
  | 'offline'
  | 'unauthorized' // agent rejected the token
  | 'incompatible'; // agent speaks another protocol version

/** One registered agent as the UI sees it. Never includes the token; `url` only for admins. */
export interface AgentView {
  id: number;
  name: string;
  url: string | null;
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
  /** Whose Minecraft account the agent plays as, and who started a swap under way (account swaps through the website). */
  account?: AgentAccountView;
}

export interface AgentAccountView {
  /** The website user whose account is on the agent; null when unknown (the agent's own account). */
  ownerId: number | null;
  ownerName: string | null;
  /** The user who started the swap under way, or null. Only they get `status.account.swap.login`. */
  swapBy: number | null;
  swapByName: string | null;
  /** The saved account the agent plays as, or null (signed in another way, or the account was deleted). */
  accountId: number | null;
}

/** A saved Microsoft sign-in (GET /api/mc-accounts). Never carries a token. */
export interface McAccountView {
  id: number;
  uuid: string;
  /** Player name. */
  name: string;
  ownerId: number;
  ownerName: string;
  addedAt: number;
  /** Last time the sign-in was refreshed (and so known to work). */
  refreshedAt: number;
  /** Why the sign-in does not work, or null. */
  error: string | null;
  /** Agents playing as this account. */
  agents: { id: number; name: string }[];
}

/** A Microsoft device-code sign-in under way (POST /api/mc-accounts/login). */
export interface McLoginView {
  id: string;
  state: 'waiting' | 'done' | 'failed';
  userCode: string;
  verificationUri: string;
  /** The sign-in link with the code filled in. */
  url: string;
  expiresAt: number;
  error: string | null;
  /** The account saved, once done. */
  account: McAccountView | null;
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

/** Live view of one agent for the visualizer (SSE `agents` event on /api/live). */
export interface LiveAgent extends AgentView {
  /** Blocks walked (horizontal) during the current task. */
  walked: number;
  /** Map rows whose 128 pixels all match the blueprint (or pixelsVerified / 128 for tasks the website did not send). */
  rowsFinal: number;
  /** Version of the agent's map colors; changes when new colors arrive (SSE `map` event). */
  mapVersion: number;
  /** The queue task the agent runs, when it came from this website. */
  queueTask: { taskId: number; projectId: number; projectName: string; idx: number; col: number; row: number } | null;
}

/** SSE `map` event on /api/live. */
export interface LiveMap {
  agentId: number;
  version: number;
  mapId: number | null;
  /** Base64 of 16384 map color bytes, or null when the agent has none. */
  colors: string | null;
}

/** SSE `queue` event on /api/live: the queue changed; refetch it. */
export interface LiveQueue {
  version: number;
}

export interface UserView {
  id: number;
  username: string;
  role: Role;
  disabled: boolean;
  createdAt: number;
  passkeys: number;
  sessions: number;
}

export interface Me {
  id: number;
  username: string;
  role: Role;
}

export interface SessionView {
  id: string; // a short, non-secret id (prefix of the token hash)
  current: boolean;
  createdAt: number;
  lastSeenAt: number;
  ip: string;
  userAgent: string;
}

export interface PasskeyView {
  id: string;
  name: string;
  createdAt: number;
  lastUsedAt: number | null;
}

export interface AuditEntry {
  id: number;
  at: number;
  username: string | null;
  event: string;
  detail: string | null;
  ip: string | null;
}

/** Public theme config: GET /api/theme (also served as /theme.css). */
export interface ThemeConfig {
  accent: string;
}

// ---- queue ----

export type TaskState = 'queued' | 'running' | 'done' | 'failed';

export interface QueueTaskView {
  id: number;
  idx: number;
  col: number;
  row: number;
  state: TaskState;
  agentId: number | null;
  agentName: string | null;
  attempt: number;
  error: string | null;
  mapId: number | null;
  colors: number;
  startedAt: number | null;
  finishedAt: number | null;
  /** Live progress while running: verified pixels of 16384. */
  pixelsVerified: number | null;
  machineState: string | null;
}

export interface ProjectView {
  id: number;
  name: string;
  ownerName: string;
  /** The caller owns it. */
  mine: boolean;
  gridW: number;
  gridH: number;
  palette: Record<string, string>;
  createdAt: number;
  /** 1-based place in the queue among projects with work left; null when finished. */
  place: number | null;
  tasks: QueueTaskView[];
}

export interface QueueView {
  version: number;
  /** The dispatcher hands tasks to idle agents. */
  dispatching: boolean;
  projects: ProjectView[];
}

/** POST /api/projects */
export interface NewProject {
  name: string;
  gridW: number;
  gridH: number;
  /** Color id -> block item id (minecraft:...), for every color the maps use. */
  palette: Record<string, string>;
  /** Row-major (row 0 first), gridW * gridH entries: base64 of 16384 blueprint bytes each. */
  maps: string[];
}

export interface ApiError {
  error: string;
}

/** Limits enforced by the server (and shown by the UI). */
export const LIMITS = {
  maxGrid: 8,
  maxQueuedProjectsPerUser: 10,
  projectNameMax: 80,
  passwordMin: 12,
  passwordMax: 256,
  usernamePattern: '^[a-z0-9][a-z0-9_.-]{2,31}$',
} as const;
