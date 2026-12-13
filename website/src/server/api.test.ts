/** Authentication, authorization and queue rules of the website API. */

import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { BLUEPRINT_BYTES } from '../shared/agent-protocol.ts';
import type { AgentView, QueueView, UserView } from '../shared/website-api.ts';
import { testApp } from './test-app.ts';

const PW = 'correct horse battery staple';
let app: ReturnType<typeof testApp>;

before(async () => {
  app = testApp();
  await app.addUser('root', PW, 'admin');
  await app.addUser('alice', PW, 'user');
  await app.addUser('bob', PW, 'user');
});
after(() => app.close());

/** A project body: n maps of one color (SNOW, NORMAL shade). */
function project(name = 'art', maps = 1, pixel = 8 * 4 + 1) {
  const map = Buffer.alloc(BLUEPRINT_BYTES, pixel).toString('base64');
  return { name, gridW: maps, gridH: 1, maps: Array(maps).fill(map) };
}

test('wrong passwords and unknown users get the same answer', async () => {
  const c = app.client();
  const a = await c.call('POST', '/auth/login', { username: 'alice', password: 'nope nope nope' });
  const b = await c.call('POST', '/auth/login', { username: 'nobody', password: 'nope nope nope' });
  assert.equal(a.status, 401);
  assert.equal(b.status, 401);
  assert.deepEqual(await a.json(), await b.json());
});

test('repeated failures for one username are throttled', async () => {
  await app.addUser('victim', PW);
  const c = app.client();
  for (let i = 0; i < 5; i++) assert.equal((await c.call('POST', '/auth/login', { username: 'victim', password: `wrong ${i}` })).status, 401);
  // even the right password waits now
  assert.equal((await c.call('POST', '/auth/login', { username: 'victim', password: PW })).status, 429);
});

test('requests need a session and the site origin', async () => {
  const anon = app.client();
  assert.equal((await anon.call('GET', '/queue')).status, 401);
  const c = app.client();
  await c.login('alice', PW);
  assert.equal((await c.call('GET', '/queue')).status, 200);
  assert.equal((await c.call('POST', '/auth/logout', {}, { Origin: 'https://evil.example' })).status, 403);
  const bogus = await app.api.request('/queue', { headers: { Cookie: 'ma_session=forged' } });
  assert.equal(bogus.status, 401);
});

test('members cannot use admin routes or see agent URLs', async () => {
  const admin = app.client();
  await admin.login('root', PW);
  assert.equal((await admin.call('POST', '/agents', { name: 'a1', url: 'http://127.0.0.1:1', token: 't' })).status, 201);
  const c = app.client();
  await c.login('alice', PW);
  assert.equal((await c.call('POST', '/users', { username: 'mallory', role: 'admin' })).status, 403);
  assert.equal((await c.call('GET', '/users')).status, 403);
  assert.equal((await c.call('GET', '/audit')).status, 403);
  assert.equal((await c.call('POST', '/agents', { name: 'x', url: 'http://127.0.0.1:2', token: 't' })).status, 403);
  assert.equal((await c.call('PUT', '/queue/dispatching', { enabled: true })).status, 403);
  assert.equal((await c.call('POST', '/queue/order', { ids: [] })).status, 403);
  const agents = (await (await c.call('GET', '/agents')).json()) as AgentView[];
  assert.ok(agents.length > 0 && agents.every((a) => a.url === null));
  const adminAgents = (await (await admin.call('GET', '/agents')).json()) as AgentView[];
  assert.ok(adminAgents.every((a) => a.url !== null && !('token' in a)));
});

test('members withdraw only their own untouched projects; admins delete any', async () => {
  const alice = app.client();
  await alice.login('alice', PW);
  const bob = app.client();
  await bob.login('bob', PW);
  const r = await alice.call('POST', '/projects', project('alice art', 2));
  assert.equal(r.status, 201);
  const { id } = (await r.json()) as { id: number };
  assert.equal((await bob.call('DELETE', `/projects/${id}`)).status, 403);
  const q = (await (await bob.call('GET', '/queue')).json()) as QueueView;
  const p = q.projects.find((x) => x.id === id)!;
  assert.equal(p.mine, false);
  assert.equal(p.ownerName, 'alice');
  assert.equal((await alice.call('DELETE', `/projects/${id}`)).status, 204);

  const r2 = await bob.call('POST', '/projects', project('bob art'));
  const id2 = ((await r2.json()) as { id: number }).id;
  const admin = app.client();
  await admin.login('root', PW);
  assert.equal((await admin.call('DELETE', `/projects/${id2}`)).status, 204);
});

test('admins reorder the queue', async () => {
  const alice = app.client();
  await alice.login('alice', PW);
  const ids: number[] = [];
  for (const n of ['one', 'two', 'three']) ids.push(((await (await alice.call('POST', '/projects', project(n))).json()) as { id: number }).id);
  const admin = app.client();
  await admin.login('root', PW);
  assert.equal((await admin.call('POST', '/queue/order', { ids: [ids[2], ids[0]] })).status, 204);
  const q = (await (await alice.call('GET', '/queue')).json()) as QueueView;
  assert.deepEqual(q.projects.filter((p) => ids.includes(p.id)).map((p) => p.name), ['three', 'one', 'two']);
  assert.deepEqual(q.projects.filter((p) => ids.includes(p.id)).map((p) => p.place), [1, 2, 3]);
});

test('projects are validated pixel by pixel and keep colors only', async () => {
  const c = app.client();
  await c.login('alice', PW);
  assert.equal((await c.call('POST', '/projects', project('water', 1, 12 * 4 + 1))).status, 400); // WATER has no block
  assert.equal((await c.call('POST', '/projects', project('lowest', 1, 8 * 4 + 3))).status, 400); // LOWEST shade cannot be built
  // a palette in the body is ignored: a project holds color tokens, the agents pick the blocks from their chests
  const tokened = await c.call('POST', '/projects', { ...project('tokens'), palette: { '8': 'minecraft:command_block' } });
  assert.equal(tokened.status, 201);
  const { id } = (await tokened.json()) as { id: number };
  const queue = (await (await c.call('GET', '/queue')).json()) as { projects: { id: number; palette: Record<string, string> }[] };
  assert.deepEqual(queue.projects.find((p) => p.id === id)?.palette, { '8': 'color:8' });
  assert.equal((await c.call('POST', '/projects', { ...project(), gridW: 2 })).status, 400);
  // too many colors for one yard
  const busy = Buffer.alloc(BLUEPRINT_BYTES);
  const colors = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39];
  for (let i = 0; i < BLUEPRINT_BYTES; i++) busy[i] = colors[i % colors.length]! * 4;
  assert.equal((await c.call('POST', '/projects', { name: 'busy', gridW: 1, gridH: 1, maps: [busy.toString('base64')] })).status, 400);
});

test('role and status changes end the user\'s sessions; the last admin stays', async () => {
  await app.addUser('carol', PW, 'user');
  const carol = app.client();
  await carol.login('carol', PW);
  const admin = app.client();
  await admin.login('root', PW);
  const users = (await (await admin.call('GET', '/users')).json()) as UserView[];
  const carolId = users.find((u) => u.username === 'carol')!.id;
  const rootId = users.find((u) => u.username === 'root')!.id;
  assert.equal((await admin.call('PATCH', `/users/${carolId}`, { role: 'admin' })).status, 200);
  assert.equal((await carol.call('GET', '/queue')).status, 401);
  assert.equal((await admin.call('PATCH', `/users/${rootId}`, { role: 'user' })).status, 409); // not yourself
  await carol.login('carol', PW);
  assert.equal((await carol.call('PATCH', `/users/${rootId}`, { disabled: true })).status, 200); // another admin may
  assert.equal((await admin.call('GET', '/queue')).status, 401);
  assert.equal((await admin.call('POST', '/auth/login', { username: 'root', password: PW })).status, 401);
  // carol is now the only active admin and cannot be removed by herself
  assert.equal((await carol.call('DELETE', `/users/${carolId}`)).status, 409);
  assert.equal((await carol.call('PATCH', `/users/${rootId}`, { disabled: false })).status, 200);
});

test('changing the password needs the current one and ends other sessions', async () => {
  await app.addUser('dave', PW);
  const one = app.client();
  const two = app.client();
  await one.login('dave', PW);
  await two.login('dave', PW);
  assert.equal((await one.call('POST', '/account/password', { current: 'wrong wrong wrong', next: 'a brand new passphrase' })).status, 403);
  assert.equal((await one.call('POST', '/account/password', { current: PW, next: 'short' })).status, 400);
  assert.equal((await one.call('POST', '/account/password', { current: PW, next: 'a brand new passphrase' })).status, 204);
  assert.equal((await one.call('GET', '/queue')).status, 200);
  assert.equal((await two.call('GET', '/queue')).status, 401);
});

test('a passkey can only be added with the password', async () => {
  const c = app.client();
  await c.login('bob', PW);
  assert.equal((await c.call('POST', '/account/passkeys/options', { password: 'wrong wrong wrong' })).status, 403);
  const ok = await c.call('POST', '/account/passkeys/options', { password: PW });
  assert.equal(ok.status, 200);
  const { ceremony, options } = (await ok.json()) as { ceremony: string; options: { rp: { id: string }; authenticatorSelection: { userVerification: string } } };
  assert.ok(ceremony);
  assert.equal(options.rp.id, 'localhost');
  assert.equal(options.authenticatorSelection.userVerification, 'required');
  // a made-up response is refused, and the ceremony cannot be reused
  assert.equal((await c.call('POST', '/account/passkeys', { ceremony, response: { id: 'x' }, name: 'k' })).status, 400);
  assert.equal((await c.call('POST', '/account/passkeys', { ceremony, response: { id: 'x' }, name: 'k' })).status, 400);
  const login = await app.client().call('POST', '/auth/passkey/verify', { ceremony: 'nope', response: { id: 'x' } });
  assert.equal(login.status, 401);
});

test('account swap routes need a session and a reachable agent that supports them', async () => {
  const anon = app.client();
  assert.equal((await anon.call('POST', '/agents/1/account/swap', {})).status, 401);
  assert.equal((await anon.call('GET', '/heads/00000000-0000-0000-0000-000000000000')).status, 401);
  const c = app.client();
  await c.login('alice', PW);
  assert.equal((await c.call('POST', '/agents/9999/account/swap', {})).status, 400);
  assert.equal((await c.call('POST', '/agents/9999/account/swap', { accountId: 9999 })).status, 404);
  assert.equal((await c.call('DELETE', '/mc-accounts/9999')).status, 404);
  assert.equal((await c.call('GET', '/mc-accounts/login/nope')).status, 404);
  assert.equal((await anon.call('GET', '/mc-accounts')).status, 401);
  assert.equal((await c.call('POST', '/agents/9999/account/logout', {})).status, 404);
  assert.equal((await c.call('DELETE', '/agents/9999/account/swap')).status, 404);
  // an agent that is not reachable (nothing listens on its URL) cannot swap
  const admin = app.client();
  await admin.login('root', PW);
  const r = await admin.call('POST', '/agents', { name: 'dead', url: 'http://127.0.0.1:9', token: 't' });
  const { id } = (await r.json()) as AgentView;
  assert.equal((await c.call('POST', `/agents/${id}/account/logout`, {})).status, 409);
  assert.equal((await c.call('POST', '/agents/1/account/swap', {}, { Origin: 'https://evil.example' })).status, 403);
});
