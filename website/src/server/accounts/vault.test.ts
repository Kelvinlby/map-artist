/** The vault seals sign-ins so only this key, for this row, opens them. */

import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { mkdtempSync, readFileSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { Vault } from './vault.ts';

test('a sealed token opens only with its key and its row', () => {
  const v = new Vault(randomBytes(32));
  const sealed = v.seal('M.R3_BAY.secret-refresh-token', 'mc:a:refresh');
  assert.ok(!sealed.includes('secret'));
  assert.equal(v.open(sealed, 'mc:a:refresh'), 'M.R3_BAY.secret-refresh-token');
  assert.throws(() => v.open(sealed, 'mc:b:refresh'), 'copied into another row');
  assert.throws(() => new Vault(randomBytes(32)).open(sealed, 'mc:a:refresh'), 'another key');
  const parts = sealed.split('.');
  const ct = Buffer.from(parts[3]!, 'base64');
  ct[0]! ^= 1;
  parts[3] = ct.toString('base64');
  assert.throws(() => v.open(parts.join('.'), 'mc:a:refresh'), 'changed');
  assert.notEqual(v.seal('x', 'a'), v.seal('x', 'a'), 'a fresh IV every time');
});

test('the key file is created once, private, and reused', () => {
  const dir = mkdtempSync(path.join(tmpdir(), 'vault-'));
  const a = Vault.load(dir, {});
  const sealed = a.seal('token', 'aad');
  assert.equal(Vault.load(dir, {}).open(sealed, 'aad'), 'token');
  assert.equal(statSync(path.join(dir, 'account.key')).mode & 0o777, 0o600);
  assert.equal(Buffer.from(readFileSync(path.join(dir, 'account.key'), 'utf8').trim(), 'base64').length, 32);
  const env = { ACCOUNT_KEY: randomBytes(32).toString('base64') };
  assert.throws(() => Vault.load(dir, env).open(sealed, 'aad'), 'ACCOUNT_KEY wins over the file');
  assert.throws(() => Vault.load(dir, { ACCOUNT_KEY: 'c2hvcnQ=' }));
});
