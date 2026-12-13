import assert from 'node:assert/strict';
import { test } from 'node:test';
import { BLUEPRINT_BYTES } from '../../shared/agent-protocol.ts';
import { buildTaskFor, mapName, MAX_MAP_NAME } from './agent-task.ts';

test('a task carries color tokens only and the queued name for the anvil', () => {
  const blueprint = new Uint8Array(BLUEPRINT_BYTES).fill(28 * 4 + 1);
  blueprint[0] = 8 * 4 + 1;
  const task = buildTaskFor('ma-t1-a1', blueprint, 'Sunset 2,1');
  assert.deepEqual(task.palette, { '8': 'color:8', '28': 'color:28' });
  assert.equal(task.name, 'Sunset 2,1');
  assert.equal(buildTaskFor('ma-t1-a1', blueprint).name, undefined);
});

test('map names: the project name, the map place for several maps, cut to the anvil limit', () => {
  assert.equal(mapName({ name: 'Sunset', gridW: 1, gridH: 1 }, 0, 0), 'Sunset');
  assert.equal(mapName({ name: 'Sunset', gridW: 3, gridH: 2 }, 1, 0), 'Sunset 2,1');
  const long = mapName({ name: 'x'.repeat(80), gridW: 2, gridH: 1 }, 1, 0);
  assert.equal(long.length, MAX_MAP_NAME);
  assert.ok(long.endsWith(' 2,1'));
});
