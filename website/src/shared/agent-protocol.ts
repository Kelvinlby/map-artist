/**
 * Agent API wire types, protocol version 1.
 *
 * Mirrors protocol/agent-api.md at the repo root, which is the source of truth.
 * The Java side lives in plugin/src/main/java/plugin/kelvinlby/mapartist/api/AgentApiServer.java.
 * Change all three together.
 */

export const PROTOCOL_VERSION = 1;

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
  dimension: string | null;
  x: number;
  y: number;
  z: number;
  health: number | null;
  food: number | null;
}

/** GET /v1/status, `status` event */
export interface AgentStatus {
  agentId: string;
  moduleEnabled: boolean;
  connection: AgentConnection;
  /** null while not connected to a server. */
  player: AgentPlayer | null;
  /** The current task, or null when there is none (or the agent cannot run tasks yet). */
  task: TaskStatus | null;
  /** Inventory summary; null while offline or when the agent cannot run tasks. Absent from older agents. */
  inventory?: InventoryStatus | null;
}

// ---- tasks ----

/** A block position. */
export interface BlockPos {
  x: number;
  y: number;
  z: number;
}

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
  /** Airplace every block: no supports, nothing dug, the platform floor (any block) untouched. */
  airplace: boolean;
  /** Blocks broken in one tick when the tool breaks them instantly; 1 = one at a time, at most 8. */
  instantBreaks: number;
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
  recycle: 'SCARCE',
  onDefect: 'CONTINUE',
  onMapLost: 'RESTART',
  onPlayerAttack: 'DISCONNECT',
  onStranger: 'IGNORE',
  cleanup: 'LEAVE',
  tools: [],
  airplace: false,
  instantBreaks: 3,
  spareTool: false,
  shulkers: 0,
  sprintJump: true,
  weapon: null,
  restoreInventory: true,
  deliverOnCancel: true,
};

/** Size of a decoded blueprint: one byte per map pixel, 128 x 128. */
export const BLUEPRINT_BYTES = 128 * 128;

/** PUT /v1/task body: one map-art task (doc/build-state-machine.md §1). */
export interface BuildTask {
  taskId: string;
  /** Base64 of 16384 bytes, colorId * 4 + shade (0 LOW, 1 NORMAL, 2 HIGH), indexed x + 128 * y. */
  blueprint: string;
  /** Map color id (as a JSON object key) -> block item id that gives it. */
  /** Map color id -> block item id, or "color:<id>" for any block of that map color. */
  palette: Record<string, string>;
  /** Map cell (a, b) and the ground block's Y. */
  platform: { a: number; b: number; groundY: number };
  /** Item id -> the chest holding it. */
  /** Item id or "color:<id>" token -> the one chest holding it. */
  restockChests: Record<string, BlockPos>;
  /** Filler item id; default minecraft:cobblestone. */
  filler?: string;
  dumpChest: BlockPos;
  foodChest: BlockPos;
  productChest: BlockPos;
  cartographyTable: BlockPos;
  /** Null or absent when no tool has mending. */
  xpBath?: BlockPos | null;
  spawnPoint: BlockPos;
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
