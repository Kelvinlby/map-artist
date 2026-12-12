/**
 * Builds the BuildTask for one map. It holds only what to build (blueprint, palette) and policies: each agent builds on
 * the platform in its own config, so the website never knows or sends a coordinate.
 */

import type { BuildTask } from '../../shared/agent-protocol.ts';
import { MAX_COLORS_PER_MAP } from '../../shared/map-colors.ts';

/** Color ids a blueprint uses, ascending. */
export function colorsUsed(blueprint: Uint8Array): number[] {
  const seen = new Set<number>();
  for (const b of blueprint) seen.add(b >> 2);
  return [...seen].sort((a, b) => a - b);
}

/** The task for one map: the blueprint and the palette entries of the colors it uses. */
export function buildTaskFor(taskId: string, blueprint: Uint8Array, palette: Record<string, string>): BuildTask {
  const colors = colorsUsed(blueprint);
  if (colors.length > MAX_COLORS_PER_MAP) throw new Error(`Map uses ${colors.length} colors; one yard holds ${MAX_COLORS_PER_MAP}`);
  const taskPalette: Record<string, string> = {};
  for (const c of colors) {
    const item = palette[String(c)];
    if (!item) throw new Error(`No block for color ${c}`);
    taskPalette[String(c)] = item;
  }
  return {
    taskId,
    blueprint: Buffer.from(blueprint).toString('base64'),
    palette: taskPalette,
    // the agent builds every map on the same cell, so it must leave the cell flat for the next one
    settings: { cleanup: 'RECOVER' },
  };
}
