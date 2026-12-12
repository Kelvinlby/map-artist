/**
 * End to end against scripts/mock-agent.ts: the website API starts, watches, pauses and cancels tasks through the
 * AgentHub and the real AgentClient.
 */

import assert from 'node:assert/strict';
import { spawn, type ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import path from 'node:path';
import { after, before, test } from 'node:test';
import type { TaskEvent, TaskStatus } from '../../shared/agent-protocol.ts';
import type { AgentView } from '../../shared/website-api.ts';
import { testApp } from '../test-app.ts';
import type { AgentHub } from './agent-hub.ts';
import { sampleTask } from './test-fixtures.ts';

const MOCK = path.resolve(import.meta.dirname, '../../../scripts/mock-agent.ts');

let mock: ChildProcess;
let app: ReturnType<typeof testApp>;
let hub: AgentHub;
let admin: ReturnType<ReturnType<typeof testApp>['client']>;
let agentId: number;
const events: TaskEvent[] = [];

before(async () => {
  mock = spawn(process.execPath, ['--import', 'tsx', MOCK, '--port', '0', '--token', 't', '--step-ms', '20', '--status-ms', '10', '--trips', '2'], {
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const [line] = (await once(mock.stdout!, 'data')) as [Buffer];
  const url = /on (http:\/\/\S+)/.exec(line.toString())?.[1];
  assert.ok(url, `mock agent did not print its URL: ${line}`);
  app = testApp();
  hub = app.hub;
  hub.start();
  hub.onTaskEvent((_, e) => events.push(e));
  await app.addUser('admin', 'correct horse battery', 'admin');
  admin = app.client();
  await admin.login('admin', 'correct horse battery');
  const res = await call('POST', '/agents', { name: 'mock', url, token: 't' });
  agentId = ((await res.json()) as AgentView).id;
  await until(() => hub.get(agentId)?.link === 'online' && hub.get(agentId)?.status != null);
});

after(() => {
  app.close();
  mock.kill();
});

test('runs a task to done and reports progress', async () => {
  const res = await call('PUT', `/agents/${agentId}/task`, sampleTask('t1'));
  assert.equal(res.status, 200);
  const { task } = (await res.json()) as { task: TaskStatus };
  assert.equal(task.id, 't1');

  const busy = await call('PUT', `/agents/${agentId}/task`, sampleTask('t2'));
  assert.equal(busy.status, 409);

  const seen = new Set<string>();
  await until(() => {
    const s = hub.get(agentId)?.status?.task;
    if (s) seen.add(s.state);
    return events.some((e) => e.id === 't1' && e.kind === 'done');
  }, 20_000);
  assert.ok(seen.has('BUILD.HOLD'), `states seen: ${[...seen].join(', ')}`);
  assert.ok(events.some((e) => e.id === 't1' && e.kind === 'warning'));
  await until(() => hub.get(agentId)?.status?.task?.state === 'DONE');
  const status = hub.get(agentId)!.status!;
  assert.equal(status.task!.pixelsVerified, 16384);
  assert.equal(status.task!.trip, 2);
  assert.ok(status.inventory);
  assert.ok(hub.get(agentId)!.taskEvents.some((r) => r.event.kind === 'done'));
});

test('release control pauses; cancel ends the task', async () => {
  assert.equal((await call('PUT', `/agents/${agentId}/task`, sampleTask('t3'))).status, 200);
  assert.equal((await call('POST', `/agents/${agentId}/task/release-control`)).status, 204);
  await until(() => events.some((e) => e.id === 't3' && e.kind === 'paused'));
  await until(() => events.some((e) => e.id === 't3' && e.kind === 'resumed'));
  assert.equal((await call('DELETE', `/agents/${agentId}/task`)).status, 204);
  await until(() => events.some((e) => e.id === 't3' && e.kind === 'cancelled'));
  await until(() => hub.get(agentId)?.status?.task?.state === 'CANCELLED');
});

test('rejects a bad task and unknown agents', async () => {
  const bad = await call('PUT', `/agents/${agentId}/task`, { ...sampleTask(), blueprint: '' });
  assert.equal(bad.status, 400);
  assert.equal((await call('PUT', '/agents/999/task', sampleTask())).status, 404);
  assert.equal((await call('DELETE', '/agents/999/task')).status, 404);
  assert.equal((await call('POST', '/agents/999/task/release-control')).status, 404);
});

test('the dispatcher sends queued maps to an idle agent with a home platform and follows them to done', async () => {
  assert.equal((await call('PUT', `/agents/${agentId}/cell`, { a: 3, b: 4, groundY: -61, xpBath: false })).status, 200);
  const map = Buffer.alloc(16384, 28 * 4 + 2).toString('base64');
  const created = await call('POST', '/projects', { name: 'red', gridW: 2, gridH: 1, palette: { '28': 'minecraft:red_concrete' }, maps: [map, map] });
  assert.equal(created.status, 201);
  assert.equal((await call('PUT', '/queue/dispatching', { enabled: true })).status, 204);
  app.dispatcher.start();
  const sent: string[] = [];
  await until(() => {
    const id = hub.get(agentId)?.status?.task?.id;
    if (id && !sent.includes(id)) sent.push(id);
    const tasks = app.store.allTasks();
    return tasks.length === 2 && tasks.every((t) => t.state === 'done');
  }, 30_000);
  assert.equal(sent.filter((id) => id.startsWith('ma-t')).length, 2);
  const status = hub.get(agentId)!.status!;
  assert.equal(status.task!.state, 'DONE');
  // the mock walks the platform of cell (3, 4): x near 384, z near 512
  assert.ok(Math.abs(status.player!.x - 384) < 80 && Math.abs(status.player!.z - 512) < 200, JSON.stringify(status.player));
  const mapRes = await app.hub.getTaskMap(agentId);
  assert.equal(mapRes!.colors, map);
});

function call(method: string, p: string, body?: unknown): Promise<Response> {
  return admin.call(method, p, body);
}

async function until(check: () => boolean, timeoutMs = 10_000): Promise<void> {
  const end = Date.now() + timeoutMs;
  while (!check()) {
    if (Date.now() > end) throw new Error('timed out');
    await new Promise((r) => setTimeout(r, 20));
  }
}
