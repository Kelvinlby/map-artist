/**
 * Light validation of a BuildTask before it is sent to an agent (PUT /v2/task). It checks shapes and types only;
 * the agent's VALIDATE state does the real checks (doc/build-state-machine.md §1). Unknown fields pass through.
 */

import { BLUEPRINT_BYTES, type BuildTask } from '../../shared/agent-protocol.ts';

const ENUMS: Record<string, readonly string[]> = {
  recycle: ['SCARCE', 'ALL', 'NONE'],
  onDefect: ['CONTINUE', 'FAIL'],
  onMapLost: ['RESTART', 'FAIL'],
  onPlayerAttack: ['DISCONNECT', 'FLEE'],
  onStranger: ['IGNORE', 'PAUSE', 'DISCONNECT'],
  cleanup: ['LEAVE', 'RECOVER'],
};
const INTS = ['holdTicks', 'toolReserve', 'foodReserve', 'healthLow', 'shulkers'];
const BOOLS = ['spareTool', 'sprintJump', 'restoreInventory', 'deliverOnCancel'];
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

  if (t.name !== undefined && (typeof t.name !== 'string' || t.name.length > 50)) return 'name must be a string of at most 50 characters';
  if (!isObject(t.palette) || Object.keys(t.palette).length === 0) return 'palette must be a non-empty object';
  for (const [color, item] of Object.entries(t.palette)) {
    if (!/^\d+$/.test(color) || Number(color) < 1 || Number(color) > 63) return `palette: bad color id "${color}"`;
    if (typeof item !== 'string' || !item) return `palette.${color} must be an item id or a color token`;
    if (item.startsWith('color:') && item !== `color:${color}`) return `palette.${color}: the token must be color:${color}`;
  }

  if (t.settings !== undefined) {
    if (!isObject(t.settings)) return 'settings must be an object';
    const s = t.settings;
    for (const [key, values] of Object.entries(ENUMS)) {
      if (s[key] !== undefined && !values.includes(s[key] as string)) return `settings.${key} must be one of ${values.join(', ')}`;
    }
    for (const key of INTS) {
      if (s[key] !== undefined && (!isInt(s[key]) || (s[key] as number) < 0)) return `settings.${key} must be a non-negative integer`;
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

