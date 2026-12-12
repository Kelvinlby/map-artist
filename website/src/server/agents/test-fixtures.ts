/** Shared test data. */

import { BLUEPRINT_BYTES, type BuildTask } from '../../shared/agent-protocol.ts';

/** A well-formed task: an all-red map. */
export function sampleTask(taskId = 'task-1'): BuildTask {
  const blueprint = Buffer.alloc(BLUEPRINT_BYTES, 28 * 4 + 1).toString('base64');
  return {
    taskId,
    blueprint,
    palette: { '28': 'minecraft:red_concrete' },
    settings: { holdTicks: 30, recycle: 'ALL', tools: ['minecraft:diamond_axe'] },
  };
}
