/**
 * Saved Minecraft accounts and account swaps end to end, against scripts/mock-agent.ts and a fake Microsoft: who may
 * add, see, use and delete an account, that no token ever reaches a browser, whose account the agent plays as, and the
 * running task pausing for the swap and carrying on.
 */

import assert from 'node:assert/strict';
import { spawn, type ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import path from 'node:path';
import { after, before, test } from 'node:test';
import type { AgentView, McAccountView, McLoginView } from '../../shared/website-api.ts';
import { testApp } from '../test-app.ts';
import { sampleTask } from './test-fixtures.ts';

const MOCK = path.resolve(import.meta.dirname, '../../../scripts/mock-agent.ts');
const PW = 'correct horse battery';
const ALICE_MC = '11111111-1111-1111-1111-111111111111';
const BOB_MC = '22222222-2222-2222-2222-222222222222';

let mock: ChildProcess;
let app: ReturnType<typeof testApp>;
type Client = ReturnType<ReturnType<typeof testApp>['client']>;
let admin: Client;
let alice: Client;
let bob: Client;
let agentId: number;
let aliceId: number;
let aliceAccount: McAccountView;

before(async () => {
  mock = spawn(process.execPath, ['--import', 'tsx', MOCK, '--port', '0', '--token', 't', '--step-ms', '30', '--status-ms', '10', '--trips', '50', '--login-steps', '5'], {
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

async function accounts(c: Client): Promise<McAccountView[]> {
  return (await (await c.call('GET', '/mc-accounts')).json()) as McAccountView[];
}

async function addAccount(c: Client, uuid: string, name: string): Promise<McAccountView> {
  app.microsoft.next(uuid, name);
  const res = await c.call('POST', '/mc-accounts/login', {});
  assert.equal(res.status, 201);
  const login = (await res.json()) as McLoginView;
  assert.ok(login.userCode && login.url.includes(login.userCode));
  let done: McLoginView | null = null;
  await until(async () => {
    done = (await (await c.call('GET', `/mc-accounts/login/${login.id}`)).json()) as McLoginView;
    return done.state !== 'waiting';
  });
  assert.equal(done!.state, 'done', done!.error ?? '');
  return done!.account!;
}

async function until(f: () => Promise<boolean>, ms = 10_000): Promise<void> {
  const end = Date.now() + ms;
  while (!(await f())) {
    if (Date.now() > end) throw new Error('timed out');
    await new Promise((r) => setTimeout(r, 20));
  }
}

test('members add their own accounts; only they and admins see them; no token reaches a browser', async () => {
  aliceAccount = await addAccount(alice, ALICE_MC, 'AliceMC');
  assert.equal(aliceAccount.name, 'AliceMC');
  assert.equal(aliceAccount.ownerName, 'alice');
  await addAccount(bob, BOB_MC, 'BobMC');
  assert.deepEqual((await accounts(alice)).map((a) => a.name), ['AliceMC']);
  assert.deepEqual((await accounts(bob)).map((a) => a.name), ['BobMC']);
  assert.deepEqual((await accounts(admin)).map((a) => a.name).sort(), ['AliceMC', 'BobMC']);
  for (const c of [admin, alice, bob]) assert.ok(!JSON.stringify(await accounts(c)).includes('rt-'), 'no refresh token in any view');
  // another member's sign-in cannot be read, and the same Minecraft account cannot be saved by two members
  const login = (await (await alice.call('POST', '/mc-accounts/login', {})).json()) as McLoginView;
  assert.equal((await bob.call('GET', `/mc-accounts/login/${login.id}`)).status, 404);
  await alice.call('DELETE', `/mc-accounts/login/${login.id}`);
  app.microsoft.next(ALICE_MC, 'AliceMC');
  const steal = (await (await bob.call('POST', '/mc-accounts/login', {})).json()) as McLoginView;
  await until(async () => ((await (await bob.call('GET', `/mc-accounts/login/${steal.id}`)).json()) as McLoginView).state !== 'waiting');
  assert.equal(((await (await bob.call('GET', `/mc-accounts/login/${steal.id}`)).json()) as McLoginView).state, 'failed');
});

test('a member uses only their own account on an agent; the running task pauses and carries on', async () => {
  assert.equal((await admin.call('PUT', `/agents/${agentId}/task`, sampleTask('swap-task'))).status, 200);
  await until(async () => (await view(admin))?.status?.task?.state.startsWith('BUILD.') ?? false);

  assert.equal((await bob.call('POST', `/agents/${agentId}/account/swap`, { accountId: aliceAccount.id })).status, 404, 'not his account');
  assert.equal((await bob.call('POST', `/agents/${agentId}/account/swap`, {})).status, 400);
  assert.equal((await alice.call('POST', `/agents/${agentId}/account/swap`, { accountId: aliceAccount.id })).status, 202);
  assert.equal((await bob.call('DELETE', `/agents/${agentId}/account/swap`)).status, 403, 'others cannot cancel it');
  await until(async () => (await view(admin))?.status?.task?.paused?.reason === 'account swap');

  await until(async () => {
    const v = await view(bob);
    return v?.status?.account?.swap === null && v.account?.ownerId === aliceId;
  });
  const v = (await view(bob))!;
  assert.equal(v.account!.accountId, aliceAccount.id);
  assert.equal(v.status!.account!.uuid, ALICE_MC, 'the agent signed in from the saved account');
  await until(async () => (await view(admin))?.status?.task?.paused == null);
  assert.deepEqual((await accounts(alice))[0]!.agents.map((a) => a.id), [agentId]);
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

test('admins use and delete any account; deleting one in use signs the agent out', async () => {
  const bobs = (await accounts(bob))[0]!;
  assert.equal((await admin.call('POST', `/agents/${agentId}/account/swap`, { accountId: bobs.id })).status, 202);
  await until(async () => {
    const v = await view(admin);
    return v?.status?.account?.swap === null && v.account?.accountId === bobs.id;
  });
  assert.equal((await alice.call('DELETE', `/mc-accounts/${bobs.id}`)).status, 404, 'not hers to delete');
  assert.equal((await admin.call('DELETE', `/mc-accounts/${bobs.id}`)).status, 204);
  await until(async () => {
    const acc = (await view(admin))?.status?.account;
    return acc?.signedIn === false && acc.swap === null;
  });
  assert.deepEqual(await accounts(bob), []);
});

test('a revoked sign-in is refused before anything happens on the agent', async () => {
  app.microsoft.revoke(ALICE_MC);
  const res = await alice.call('POST', `/agents/${agentId}/account/swap`, { accountId: aliceAccount.id });
  assert.equal(res.status, 409);
  assert.equal((await view(admin))?.status?.account?.swap, null);
  assert.match((await accounts(alice))[0]!.error ?? '', /add the account again/);
  assert.equal((await alice.call('GET', '/heads/00000000-0000-0000-0000-000000000000')).status, 404);
  // another member's saved account is not even confirmed to exist
  assert.equal((await bob.call('GET', `/heads/${ALICE_MC}`)).status, 404);
});
