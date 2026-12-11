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
import { createApi } from '../api.ts';
import { Store } from '../store.ts';
import { AgentHub } from './agent-hub.ts';
import { sampleTask } from './test-fixtures.ts';

const MOCK = path.resolve(import.meta.dirname, '../../../scripts/mock-agent.ts');

let mock: ChildProcess;
let store: Store;
let hub: AgentHub;
let api: ReturnType<typeof createApi>;
let agentId: number;
const events: TaskEvent[] = [];

before(async () => {
  mock = spawn(process.execPath, ['--import', 'tsx', MOCK, '--port', '0', '--token', 't', '--step-ms', '20', '--status-ms', '10', '--trips', '2'], {
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const [line] = (await once(mock.stdout!, 'data')) as [Buffer];
  const url = /on (http:\/\/\S+)/.exec(line.toString())?.[1];
  assert.ok(url, `mock agent did not print its URL: ${line}`);
  store = new Store(':memory:');
  hub = new AgentHub(store);
  hub.start();
  hub.onTaskEvent((_, e) => events.push(e));
  api = createApi(hub);
  const res = await call('POST', '/agents', { name: 'mock', url, token: 't' });
  agentId = ((await res.json()) as AgentView).id;
  await until(() => hub.get(agentId)?.link === 'online' && hub.get(agentId)?.status != null);
});

after(() => {
  hub.stop();
  store.close();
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

function call(method: string, p: string, body?: unknown): Promise<Response> {
  return Promise.resolve(api.request(p, {
    method,
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  }));
}

async function until(check: () => boolean, timeoutMs = 10_000): Promise<void> {
  const end = Date.now() + timeoutMs;
  while (!check()) {
    if (Date.now() > end) throw new Error('timed out');
    await new Promise((r) => setTimeout(r, 20));
  }
}
