/** Shared test data. */

import { BLUEPRINT_BYTES, type BuildTask } from '../../shared/agent-protocol.ts';

/** A well-formed task: an all-red map. */
export function sampleTask(taskId = 'task-1'): BuildTask {
  const blueprint = Buffer.alloc(BLUEPRINT_BYTES, 28 * 4 + 1).toString('base64');
  const pos = (x: number, y: number, z: number) => ({ x, y, z });
  return {
    taskId,
    blueprint,
    palette: { '28': 'minecraft:red_concrete' },
    platform: { a: 2, b: -1, groundY: -61 },
    restockChests: {
      'minecraft:red_concrete': pos(100, -60, -300),
      'minecraft:cobblestone': pos(101, -60, -300),
      'minecraft:map': pos(102, -60, -300),
      'minecraft:glass_pane': pos(103, -60, -300),
    },
    dumpChest: pos(104, -60, -300),
    foodChest: pos(105, -60, -300),
    productChest: pos(106, -60, -300),
    cartographyTable: pos(107, -60, -300),
    xpBath: null,
    spawnPoint: pos(108, -60, -300),
    settings: { holdTicks: 30, recycle: 'ALL', tools: ['minecraft:diamond_axe'] },
  };
}
