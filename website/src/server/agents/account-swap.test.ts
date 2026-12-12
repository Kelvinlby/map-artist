/**
 * Account swaps end to end against scripts/mock-agent.ts: who may swap, cancel and sign out, who sees the sign-in
 * link, whose account the agent plays as afterwards, and the running task pausing for the swap and carrying on.
 */

import assert from 'node:assert/strict';
import { spawn, type ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import path from 'node:path';
import { after, before, test } from 'node:test';
import type { AgentView } from '../../shared/website-api.ts';
import { testApp } from '../test-app.ts';
import { sampleTask } from './test-fixtures.ts';

const MOCK = path.resolve(import.meta.dirname, '../../../scripts/mock-agent.ts');
const PW = 'correct horse battery';

let mock: ChildProcess;
let app: ReturnType<typeof testApp>;
type Client = ReturnType<ReturnType<typeof testApp>['client']>;
let admin: Client;
let alice: Client;
let bob: Client;
let agentId: number;
let aliceId: number;

before(async () => {
  mock = spawn(process.execPath, ['--import', 'tsx', MOCK, '--port', '0', '--token', 't', '--step-ms', '30', '--status-ms', '10', '--trips', '50', '--login-steps', '10'], {
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const [line] = (await once(mock.stdout!, 'data')) as [Buffer];
  const url = /on (http:\/\/\S+)/.exec(line.toString())?.[1];
  assert.ok(url, `mock agent did not print its URL: ${line}`);
  app = testApp();
  app.hub.start();
  app.accounts.start();
  await app.addUser('admin', PW, 'admin');
  aliceId = (await app.addUser('alice', PW)).id;
  await app.addUser('bob', PW);
  admin = app.client();
  await admin.login('admin', PW);
  alice = app.client();
  await alice.login('alice', PW);
  bob = app.client();
  await bob.login('bob', PW);
  const res = await admin.call('POST', '/agents', { name: 'mock', url, token: 't' });
  agentId = ((await res.json()) as AgentView).id;
  await until(async () => (await view(admin))?.status?.account != null);
});

after(() => {
  app.accounts.stop();
  app.close();
  mock.kill();
});

async function view(c: Client): Promise<AgentView | undefined> {
  const list = (await (await c.call('GET', '/agents')).json()) as AgentView[];
  return list.find((a) => a.id === agentId);
}

async function until(f: () => Promise<boolean>, ms = 10_000): Promise<void> {
  const end = Date.now() + ms;
  while (!(await f())) {
    if (Date.now() > end) throw new Error('timed out');
    await new Promise((r) => setTimeout(r, 20));
  }
}

test('a member swaps a running agent to their account; only they see the sign-in link', async () => {
  assert.equal((await admin.call('PUT', `/agents/${agentId}/task`, sampleTask('swap-task'))).status, 200);
  await until(async () => (await view(admin))?.status?.task?.state.startsWith('BUILD.') ?? false);

  assert.equal((await alice.call('POST', `/agents/${agentId}/account/swap`, {})).status, 202);
  assert.equal((await bob.call('POST', `/agents/${agentId}/account/swap`, {})).status, 409, 'one swap at a time');
  assert.equal((await bob.call('DELETE', `/agents/${agentId}/account/swap`)).status, 403, 'others cannot cancel it');

  await until(async () => (await view(admin))?.status?.task?.paused?.reason === 'account swap');
  await until(async () => (await view(alice))?.status?.account?.swap?.login != null);
  const mine = (await view(alice))!.status!.account!.swap!.login!;
  assert.equal(mine.code, 'MOCK1234');
  // the link is the requester's alone: neither another member nor an admin gets it
  assert.equal((await view(bob))!.status!.account!.swap!.login, null);
  assert.equal((await view(admin))!.status!.account!.swap!.login, null);
  const raw = JSON.stringify(await (await admin.call('GET', '/agents')).json());
  assert.ok(!raw.includes('MOCK1234'));

  // the fake sign-in completes: the account is alice's and the task carries on
  await until(async () => {
    const v = await view(bob);
    return v?.status?.account?.swap === null && v.account?.ownerId === aliceId;
  });
  const v = (await view(bob))!;
  assert.equal(v.account!.ownerName, 'alice');
  assert.ok(v.status!.account!.signedIn && v.status!.account!.uuid);
  await until(async () => (await view(admin))?.status?.task?.paused == null);
});

test('only the owner or an admin signs the account out', async () => {
  assert.equal((await bob.call('POST', `/agents/${agentId}/account/logout`, {})).status, 403);
  assert.equal((await alice.call('POST', `/agents/${agentId}/account/logout`, {})).status, 202);
  await until(async () => {
    const v = await view(admin);
    return v?.status?.account?.swap === null && v.status.account.signedIn === false && v.account?.ownerId === null;
  });
  assert.equal((await alice.call('POST', `/agents/${agentId}/account/logout`, {})).status, 403, 'no longer hers');
});

test('the requester cancels a swap waiting for the sign-in; the skin route is not an open proxy', async () => {
  assert.equal((await bob.call('POST', `/agents/${agentId}/account/swap`, {})).status, 202);
  await until(async () => (await view(bob))?.status?.account?.swap?.state === 'LOGIN');
  assert.equal((await bob.call('DELETE', `/agents/${agentId}/account/swap`)).status, 204);
  await until(async () => (await view(admin))?.status?.account?.swap === null);
  assert.equal((await alice.call('GET', '/heads/00000000-0000-0000-0000-000000000000')).status, 404);
  assert.equal((await alice.call('GET', '/heads/not-a-uuid')).status, 404);
  const anon = app.client();
  assert.equal((await anon.call('GET', `/agents/${agentId}`)).status, 401);
});
