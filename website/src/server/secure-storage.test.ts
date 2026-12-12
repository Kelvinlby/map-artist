/** Secrets at rest: private files, sealed agent tokens, and sign-ins sent only over private links. */

import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { test } from 'node:test';
import { Vault } from './accounts/vault.ts';
import { privateLink } from './agents/agent-accounts.ts';
import { Store } from './store.ts';

test('the data directory and database are private; agent tokens are sealed at rest', () => {
  const dir = path.join(mkdtempSync(path.join(tmpdir(), 'store-')), 'data');
  const file = path.join(dir, 'website.db');
  const vault = new Vault(randomBytes(32));
  // an agent added before sealing existed: its token is plain in the database
  const old = new Store(file);
  old.addAgent({ name: 'old', url: 'http://127.0.0.1:1', token: 'plain-old-token' });
  old.close();

  const store = new Store(file, vault);
  const added = store.addAgent({ name: 'new', url: 'http://127.0.0.1:2', token: 'new-agent-token' });
  assert.deepEqual(store.listAgents().map((a) => a.token), ['plain-old-token', 'new-agent-token']);
  store.close();

  assert.equal(statSync(dir).mode & 0o777, 0o700);
  assert.equal(statSync(file).mode & 0o777, 0o600);
  const raw = new DatabaseSync(file);
  const rows = raw.prepare('SELECT id, token FROM agents ORDER BY id').all() as { id: number; token: string }[];
  raw.close();
  assert.ok(rows.every((r) => r.token.startsWith('v1.') && !r.token.includes('token')), 'no token in plain text');
  // bound to its row: the sealed token of one agent does not open as another's
  assert.throws(() => vault.open(rows[1]!.token, `agent:${rows[0]!.id}:token`));
  assert.equal(vault.open(rows[1]!.token, `agent:${added.id}:token`), 'new-agent-token');
  // another key cannot open them, and the website still starts (the agent shows as unauthorized)
  const other = new Store(file, new Vault(randomBytes(32)));
  assert.deepEqual(other.listAgents().map((a) => a.token), ['', '']);
  other.close();
});

test('a sign-in travels only over https or to this machine', () => {
  for (const url of ['https://agent.example', 'http://127.0.0.1:8686', 'http://127.4.5.6:1', 'http://localhost:8686', 'http://[::1]:8686']) {
    assert.ok(privateLink(url), url);
  }
  for (const url of ['http://10.0.0.5:8686', 'http://100.64.1.2:8686', 'http://agent.example', 'http://127.0.0.1.evil.example', 'ftp://127.0.0.1', 'nonsense']) {
    assert.ok(!privateLink(url), url);
  }
});
