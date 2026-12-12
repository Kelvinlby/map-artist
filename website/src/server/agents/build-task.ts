/**
 * Light validation of a BuildTask before it is sent to an agent (PUT /v1/task). It checks shapes and types only;
 * the agent's VALIDATE state does the real checks (doc/build-state-machine.md §1). Unknown fields pass through.
 */

import { BLUEPRINT_BYTES, type BlockPos, type BuildTask } from '../../shared/agent-protocol.ts';

const ENUMS: Record<string, readonly string[]> = {
  recycle: ['SCARCE', 'ALL', 'NONE'],
  onDefect: ['CONTINUE', 'FAIL'],
  onMapLost: ['RESTART', 'FAIL'],
  onPlayerAttack: ['DISCONNECT', 'FLEE'],
  onStranger: ['IGNORE', 'PAUSE', 'DISCONNECT'],
  cleanup: ['LEAVE', 'RECOVER'],
};
const INTS = ['holdTicks', 'toolReserve', 'foodReserve', 'healthLow', 'shulkers'];
const BOOLS = ['airplace', 'spareTool', 'sprintJump', 'restoreInventory', 'deliverOnCancel'];
const STATIONS = ['dumpChest', 'foodChest', 'productChest', 'cartographyTable', 'spawnPoint'] as const;
const BASE64 = /^[A-Za-z0-9+/]*={0,2}$/;

/** Returns the task, or a message saying what is wrong with it. */
export function validateBuildTask(body: unknown): BuildTask | string {
  if (!isObject(body)) return 'Expected a JSON object';
  const t = body;
  if (typeof t.taskId !== 'string' || !t.taskId.trim()) return 'taskId is required';
  if (typeof t.blueprint !== 'string' || !BASE64.test(t.blueprint) || t.blueprint.length % 4 !== 0) {
    return 'blueprint must be base64';
  }
  const bytes = Buffer.from(t.blueprint, 'base64').length;
  if (bytes !== BLUEPRINT_BYTES) return `blueprint must be ${BLUEPRINT_BYTES} bytes, got ${bytes}`;

  if (!isObject(t.palette) || Object.keys(t.palette).length === 0) return 'palette must be a non-empty object';
  for (const [color, item] of Object.entries(t.palette)) {
    if (!/^\d+$/.test(color) || Number(color) < 1 || Number(color) > 63) return `palette: bad color id "${color}"`;
    if (typeof item !== 'string' || !item) return `palette.${color} must be an item id`;
  }

  if (!isObject(t.platform) || !isInt(t.platform.a) || !isInt(t.platform.b) || !isInt(t.platform.groundY)) {
    return 'platform must be {a, b, groundY} integers';
  }
  if (!isObject(t.restockChests)) return 'restockChests must be an object';
  for (const [item, pos] of Object.entries(t.restockChests)) {
    if (!isBlockPos(pos)) return `restockChests.${item} must be {x, y, z} integers`;
  }
  if (t.filler !== undefined && (typeof t.filler !== 'string' || !t.filler)) return 'filler must be an item id';
  for (const key of STATIONS) {
    if (!isBlockPos(t[key])) return `${key} must be {x, y, z} integers`;
  }
  if (t.xpBath !== undefined && t.xpBath !== null && !isBlockPos(t.xpBath)) return 'xpBath must be {x, y, z} or null';

  if (t.settings !== undefined) {
    if (!isObject(t.settings)) return 'settings must be an object';
    const s = t.settings;
    for (const [key, values] of Object.entries(ENUMS)) {
      if (s[key] !== undefined && !values.includes(s[key] as string)) return `settings.${key} must be one of ${values.join(', ')}`;
    }
    for (const key of INTS) {
      if (s[key] !== undefined && (!isInt(s[key]) || (s[key] as number) < 0)) return `settings.${key} must be a non-negative integer`;
    }
    if (s.instantBreaks !== undefined && (!isInt(s.instantBreaks) || (s.instantBreaks as number) < 1 || (s.instantBreaks as number) > 8)) {
      return 'settings.instantBreaks must be an integer 1..8';
    }
    for (const key of BOOLS) {
      if (s[key] !== undefined && typeof s[key] !== 'boolean') return `settings.${key} must be a boolean`;
    }
    if (s.tools !== undefined && (!Array.isArray(s.tools) || !s.tools.every((x) => typeof x === 'string'))) {
      return 'settings.tools must be a list of item ids';
    }
    if (s.weapon !== undefined && s.weapon !== null && typeof s.weapon !== 'string') return 'settings.weapon must be an item id or null';
  }
  return t as unknown as BuildTask;
}

function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

function isInt(v: unknown): v is number {
  return typeof v === 'number' && Number.isInteger(v);
}

function isBlockPos(v: unknown): v is BlockPos {
  return isObject(v) && isInt(v.x) && isInt(v.y) && isInt(v.z);
}
