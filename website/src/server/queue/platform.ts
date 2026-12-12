/**
 * Builds the BuildTask for a map on an agent's home platform. Every station position follows doc/platform.md: all
 * relative to the cell (cx = 128a, cz = 128b, floor at G).
 */

import type { BlockPos, BuildTask } from '../../shared/agent-protocol.ts';
import { MAX_COLORS_PER_MAP } from '../../shared/map-colors.ts';
import type { AgentCell } from '../store.ts';

export const FILLER = 'minecraft:cobblestone';

/** Restock chest i (R0..R39) of the yard. */
export function restockChest(cell: AgentCell, i: number): BlockPos {
  const cx = 128 * cell.a;
  const cz = 128 * cell.b;
  const y = cell.groundY + 1;
  if (i < 20) return { x: cx + 2, y, z: cz + 66 + 2 * i };
  if (i < 40) return { x: cx + 5, y, z: cz + 66 + 2 * (i - 20) };
  throw new Error(`No restock chest ${i}: the yard has 40`);
}

/** Stations of the yard (doc/platform.md §2). */
export function stations(cell: AgentCell) {
  const cx = 128 * cell.a;
  const cz = 128 * cell.b;
  const y = cell.groundY + 1;
  return {
    dumpChest: { x: cx - 2, y, z: cz + 66 },
    foodChest: { x: cx - 2, y, z: cz + 68 },
    productChest: { x: cx - 2, y, z: cz + 70 },
    cartographyTable: { x: cx - 2, y, z: cz + 72 },
    xpBath: cell.xpBath ? { x: cx - 3, y, z: cz + 76 } : null,
    spawnPoint: { x: cx - 2, y, z: cz + 80 },
    safeSpot: { x: cx, y, z: cz + 84 },
  };
}

/** Color ids a blueprint uses, ascending. */
export function colorsUsed(blueprint: Uint8Array): number[] {
  const seen = new Set<number>();
  for (const b of blueprint) seen.add(b >> 2);
  return [...seen].sort((a, b) => a - b);
}

/** The task for one map on the agent's platform. Restock order: filler, map, glass pane, then the palette by color id. */
export function buildTaskFor(taskId: string, blueprint: Uint8Array, palette: Record<string, string>, cell: AgentCell): BuildTask {
  const colors = colorsUsed(blueprint);
  if (colors.length > MAX_COLORS_PER_MAP) throw new Error(`Map uses ${colors.length} colors; one yard holds ${MAX_COLORS_PER_MAP}`);
  const taskPalette: Record<string, string> = {};
  for (const c of colors) {
    const item = palette[String(c)];
    if (!item) throw new Error(`No block for color ${c}`);
    taskPalette[String(c)] = item;
  }
  const items = [FILLER, 'minecraft:map', 'minecraft:glass_pane', ...colors.map((c) => taskPalette[String(c)]!)];
  const restockChests: Record<string, BlockPos> = {};
  let i = 0;
  for (const item of items) if (!(item in restockChests)) restockChests[item] = restockChest(cell, i++);
  const s = stations(cell);
  return {
    taskId,
    blueprint: Buffer.from(blueprint).toString('base64'),
    palette: taskPalette,
    platform: { a: cell.a, b: cell.b, groundY: cell.groundY },
    restockChests,
    filler: FILLER,
    dumpChest: s.dumpChest,
    foodChest: s.foodChest,
    productChest: s.productChest,
    cartographyTable: s.cartographyTable,
    xpBath: s.xpBath,
    spawnPoint: s.spawnPoint,
    // the agent builds every map on the same cell, so it must leave the cell flat for the next one
    settings: { cleanup: 'RECOVER' },
  };
}

/**
 * Whether two home cells can be built at the same time (doc/platform.md §4): a build reserves its cell, the north strip
 * and its lane, and its yard lies in the cell to the south. So cells in the same column must be 2 apart.
 */
export function cellsConflict(a: { a: number; b: number }, b: { a: number; b: number }): boolean {
  return a.a === b.a && Math.abs(a.b - b.b) < 2;
}
