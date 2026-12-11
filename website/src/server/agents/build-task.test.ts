import assert from 'node:assert/strict';
import { test } from 'node:test';
import { validateBuildTask } from './build-task.ts';
import { sampleTask } from './test-fixtures.ts';

test('accepts a well-formed task', () => {
  const task = sampleTask();
  assert.equal(validateBuildTask(task), task);
});

test('settings and filler are optional', () => {
  const { settings: _s, ...task } = sampleTask();
  assert.equal(typeof validateBuildTask(task), 'object');
});

test('rejects bad shapes with a message', () => {
  const cases: [string, (t: Record<string, unknown>) => void, RegExp][] = [
    ['no taskId', (t) => { t.taskId = ''; }, /taskId/],
    ['short blueprint', (t) => { t.blueprint = Buffer.alloc(100).toString('base64'); }, /16384 bytes, got 100/],
    ['not base64', (t) => { t.blueprint = 'not base64!'; }, /base64/],
    ['bad color', (t) => { t.palette = { red: 'minecraft:red_concrete' }; }, /color id/],
    ['empty palette', (t) => { t.palette = {}; }, /palette/],
    ['bad platform', (t) => { t.platform = { a: 1.5, b: 0, groundY: 0 }; }, /platform/],
    ['bad chest', (t) => { t.restockChests = { 'minecraft:map': { x: 1, y: 2 } }; }, /restockChests\.minecraft:map/],
    ['missing station', (t) => { delete t.cartographyTable; }, /cartographyTable/],
    ['bad enum', (t) => { t.settings = { recycle: 'SOME' }; }, /settings\.recycle/],
    ['negative int', (t) => { t.settings = { holdTicks: -1 }; }, /settings\.holdTicks/],
    ['bad tools', (t) => { t.settings = { tools: [1] }; }, /settings\.tools/],
  ];
  for (const [name, mutate, message] of cases) {
    const task = sampleTask() as unknown as Record<string, unknown>;
    mutate(task);
    const result = validateBuildTask(task);
    assert.equal(typeof result, 'string', name);
    assert.match(result as string, message, name);
  }
  assert.equal(validateBuildTask(null), 'Expected a JSON object');
  assert.equal(validateBuildTask([]), 'Expected a JSON object');
});
