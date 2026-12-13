/**
 * Builds the BuildTask for one map. It holds only what to build (blueprint, as color tokens) and policies: each agent
 * builds on the platform in its own config and picks the block for each color from whatever its restock chests hold, so
 * the website never knows or sends a coordinate or a block.
 */

import type { BuildTask } from '../../shared/agent-protocol.ts';
import { MAX_COLORS_PER_MAP } from '../../shared/map-colors.ts';

/** Color ids a blueprint uses, ascending. */
export function colorsUsed(blueprint: Uint8Array): number[] {
  const seen = new Set<number>();
  for (const b of blueprint) seen.add(b >> 2);
  return [...seen].sort((a, b) => a - b);
}

/** The color token of a map color: any block of that color will do. */
export function colorToken(color: number): string {
  return `color:${color}`;
}

/** The task for one map: the blueprint and a color token for every color it uses. */
export function buildTaskFor(taskId: string, blueprint: Uint8Array): BuildTask {
  const colors = colorsUsed(blueprint);
  if (colors.length > MAX_COLORS_PER_MAP) throw new Error(`Map uses ${colors.length} colors; one yard holds ${MAX_COLORS_PER_MAP}`);
  const palette: Record<string, string> = {};
  for (const c of colors) palette[String(c)] = colorToken(c);
  return {
    taskId,
    blueprint: Buffer.from(blueprint).toString('base64'),
    palette,
    // the agent builds every map on the same cell, so it must leave the cell flat for the next one
    settings: { cleanup: 'RECOVER' },
  };
}
