/**
 * Agent API wire types, protocol version 2. No type here carries a world coordinate: the platform lives only in
 * the agent's own config.
 *
 * Mirrors protocol/agent-api.md at the repo root, which is the source of truth.
 * The Java side lives in plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java.
 * Change all three together.
 */

export const PROTOCOL_VERSION = 2;

/** URL prefix of the agent API routes. */
export const API_PREFIX = `/v${PROTOCOL_VERSION}`;

/** GET /v1/info */
export interface AgentInfo {
  protocol: number;
  agentId: string;
  pluginVersion: string;
  mcVersion: string;
}

/** GET /v1/settings, PUT /v1/settings, `settings` event */
export interface AgentSettings {
  enabled: boolean;
  /** Seconds the server keeps a dropped item (server setting; vanilla 300); the agent collects within it. 10..3600, default 180. */
  dropDespawnSeconds: number;
}

export interface AgentConnection {
  online: boolean;
  server: string;
  inQueue: boolean;
  queuePosition: number;
}

export interface AgentPlayer {
  username: string | null;
  /** The player's profile UUID (with dashes). Absent from older agents. */
  uuid?: string | null;
  /**
   * Where the bot stands relative to its own cell's center (blocks, x east, z south), for the platform view; null
   * outside the view (cell, lane to row 255, yard), in another dimension or without a platform. Never a world
   * coordinate. Absent from older agents.
   */
  platformPos?: { x: number; z: number } | null;
  dimension: string | null;
  health: number | null;
  food: number | null;
}

/** GET /v1/status, `status` event */
export interface AgentStatus {
  agentId: string;
  moduleEnabled: boolean;
  connection: AgentConnection;
  /** The agent has a platform configured, so it can take tasks. */
  platform: boolean;
  /** null while not connected to a server. */
  player: AgentPlayer | null;
  /** The current task, or null when there is none (or the agent cannot run tasks yet). */
  task: TaskStatus | null;
  /** Inventory summary; null while offline or when the agent cannot run tasks. Absent from older agents. */
  inventory?: InventoryStatus | null;
  /** The Minecraft account and a swap in progress. Absent from agents without account swapping. */
  account?: AgentAccount;
}

// ---- account ----

/**
 * `status.account`. The account is ZenithProxy's own, signed in by ZenithProxy's Microsoft device-code login on the
 * agent: no token ever crosses the API, only the link and code the person signing in uses.
 */
export interface AgentAccount {
  /** Profile UUID (with dashes) while online; null otherwise. */
  uuid: string | null;
  /** The account's player name, while signed in. */
  name: string | null;
  /** ZenithProxy has an account to log in with (false after a logout or a failed login). */
  signedIn: boolean;
  /** A swap in progress, or null. */
  swap: AccountSwapState | null;
  /** Why the last swap failed, or null. */
  error: string | null;
}

export interface AccountSwapState {
  /** HANDOVER: the old account gives the task back; RECONNECT: signing out; LOGIN: waiting for the new account's sign-in. */
  state: 'HANDOVER' | 'RECONNECT' | 'LOGIN';
  /** A logout: no LOGIN follows. */
  logout: boolean;
  /** In LOGIN, once ZenithProxy has a device code: where to sign in. */
  login: AccountLogin | null;
}

export interface AccountLogin {
  /** Sign-in link with the code filled in. */
  url: string;
  /** Sign-in page without the code (https://www.microsoft.com/link). */
  verificationUri: string;
  code: string;
  /** Epoch millis. */
  expiresAt: number;
}

// ---- tasks ----

export type Recycle = 'SCARCE' | 'ALL' | 'NONE';
export type OnDefect = 'CONTINUE' | 'FAIL';
export type OnMapLost = 'RESTART' | 'FAIL';
export type OnPlayerAttack = 'DISCONNECT' | 'FLEE';
export type OnStranger = 'IGNORE' | 'PAUSE' | 'DISCONNECT';
export type Cleanup = 'LEAVE' | 'RECOVER';

/** Per-task thresholds and policies. Every field is optional on the wire; the defaults are in BUILD_SETTINGS_DEFAULTS. */
export interface BuildSettings {
  holdTicks: number;
  toolReserve: number;
  foodReserve: number;
  healthLow: number;
  recycle: Recycle;
  onDefect: OnDefect;
  onMapLost: OnMapLost;
  onPlayerAttack: OnPlayerAttack;
  onStranger: OnStranger;
  cleanup: Cleanup;
  /** One extra tool item id for hotbar 3 (pickaxe, shovel and axe are always carried); later entries are ignored. */
  tools: string[];
  spareTool: boolean;
  shulkers: number;
  sprintJump: boolean;
  weapon: string | null;
  restoreInventory: boolean;
  deliverOnCancel: boolean;
}

export const BUILD_SETTINGS_DEFAULTS: BuildSettings = {
  holdTicks: 20,
  toolReserve: 10,
  foodReserve: 16,
  healthLow: 10,
  recycle: 'ALL',
  onDefect: 'CONTINUE',
  onMapLost: 'RESTART',
  onPlayerAttack: 'DISCONNECT',
  onStranger: 'IGNORE',
  cleanup: 'RECOVER',
  tools: [],
  spareTool: false,
  shulkers: 0,
  sprintJump: true,
  weapon: null,
  restoreInventory: true,
  deliverOnCancel: true,
};

/** Size of a decoded blueprint: one byte per map pixel, 128 x 128. */
export const BLUEPRINT_BYTES = 128 * 128;

/**
 * PUT /v2/task body: one map-art task (doc/build-state-machine.md §1). The agent builds it on its own configured
 * platform; the site (cell, chests, stations, filler, airplace) never crosses the wire.
 */
export interface BuildTask {
  taskId: string;
  /** The name the finished map gets at the agent's anvil (at most 50 characters); omitted: not renamed. */
  name?: string;
  /** Base64 of 16384 bytes, colorId * 4 + shade (0 LOW, 1 NORMAL, 2 HIGH), indexed x + 128 * y. */
  blueprint: string;
  /** Map color id -> "color:<id>" (any block of that map color; what the website sends) or one block item id. */
  palette: Record<string, string>;
  settings?: Partial<BuildSettings>;
}

/** status.task (doc/build-state-machine.md §9). */
export interface TaskStatus {
  id: string;
  /** Machine state, e.g. VALIDATE, PREPARE.EQUIP, BUILD.HOLD, PAUSED, DONE, FAILED, CANCELLED. */
  state: string;
  trip: number;
  trips: number;
  load: number;
  loads: number;
  holdRow: number;
  pixelsVerified: number;
  defects: number;
  mapId: number | null;
  paused: { reason: string; item: string | null } | null;
  /** Horizontal distance the bot moved during the task, in blocks. */
  metersWalked: number;
}

export interface InventoryTool {
  item: string;
  durability: number;
  maxDurability: number;
  mending: boolean;
}

/** status.inventory */
export interface InventoryStatus {
  /** Count by item id. */
  items: Record<string, number>;
  tools: InventoryTool[];
  food: number;
  totem: boolean;
  /** While a task runs: restock chest contents by item id (or color token) as last read. Absent/null otherwise. */
  chests?: Record<string, number> | null;
  /** While a task runs: estimated blocks the remaining trips still place, by item id (or color token). Absent/null before the plan. */
  needed?: Record<string, number> | null;
}

export type TaskEventKind = 'done' | 'failed' | 'cancelled' | 'paused' | 'resumed' | 'warning' | 'defect' | 'supply';

/** `task` event on GET /v1/events. */
export interface TaskEvent {
  /** The task id. */
  id: string;
  kind: TaskEventKind;
  reason: string | null;
  /** Kind-specific extra data (e.g. {item, needed} for supply); may be null. */
  detail: unknown;
}

/** Event names sent on GET /v1/events. */
export type AgentEventName = 'status' | 'settings' | 'task';

/** GET /v1/task/map: the current task's map colors. 404 while there is none. */
export interface TaskMap {
  mapId: number;
  /** Base64 of 16384 packed color bytes, indexed x + 128 * y; 0 where nothing is drawn yet. */
  colors: string;
}
