/**
 * Encryption at rest for saved Microsoft sign-ins (refresh tokens).
 *
 * AES-256-GCM with a key that never sits in the database: env `ACCOUNT_KEY` (base64 of 32 bytes) or, without it, the
 * file `account.key` in the data directory, created once with mode 0600. A copy of the database alone (a backup, a
 * leaked file) holds no usable token. Every value is bound to its owner row (associated data `mc:<uuid>:refresh`), so a
 * sealed value copied into another row does not open.
 *
 * Sealed values never leave the server process through the website API: only the account manager opens them, to
 * refresh a sign-in or to hand it to an agent the account's owner (or an admin) chose.
 */

import { createCipheriv, createDecipheriv, randomBytes } from 'node:crypto';
import { chmodSync, existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';

const VERSION = 'v1';
const KEY_BYTES = 32;
const IV_BYTES = 12;

export class Vault {
  private readonly key: Buffer;

  constructor(key: Buffer) {
    if (key.length !== KEY_BYTES) throw new Error(`Account key must be ${KEY_BYTES} bytes`);
    this.key = Buffer.from(key);
  }

  /** The key from env ACCOUNT_KEY, else from <dataDir>/account.key (created on first use). `:memory:` gets a random key. */
  static load(dataDir: string, env: NodeJS.ProcessEnv = process.env): Vault {
    if (env.ACCOUNT_KEY) {
      const key = Buffer.from(env.ACCOUNT_KEY, 'base64');
      if (key.length !== KEY_BYTES) throw new Error('ACCOUNT_KEY must be base64 of 32 bytes (openssl rand -base64 32)');
      return new Vault(key);
    }
    if (dataDir === ':memory:') return new Vault(randomBytes(KEY_BYTES));
    const file = path.join(dataDir, 'account.key');
    if (existsSync(file)) {
      const mode = statSync(file).mode & 0o777;
      if (mode & 0o077) {
        console.warn(`${file} was readable by others (mode ${mode.toString(8)}); made private (0600)`);
        chmodSync(file, 0o600);
      }
      const key = Buffer.from(readFileSync(file, 'utf8').trim(), 'base64');
      if (key.length !== KEY_BYTES) throw new Error(`${file} does not hold a 32-byte base64 key`);
      return new Vault(key);
    }
    mkdirSync(dataDir, { recursive: true, mode: 0o700 });
    const key = randomBytes(KEY_BYTES);
    writeFileSync(file, key.toString('base64') + '\n', { mode: 0o600, flag: 'wx' });
    chmodSync(file, 0o600);
    return new Vault(key);
  }

  seal(plain: string, aad: string): string {
    const iv = randomBytes(IV_BYTES);
    const cipher = createCipheriv('aes-256-gcm', this.key, iv);
    cipher.setAAD(Buffer.from(aad, 'utf8'));
    const ct = Buffer.concat([cipher.update(plain, 'utf8'), cipher.final()]);
    return [VERSION, iv.toString('base64'), cipher.getAuthTag().toString('base64'), ct.toString('base64')].join('.');
  }

  /** Throws when the value was not sealed with this key and associated data, or was changed. */
  open(sealed: string, aad: string): string {
    const [v, iv, tag, ct] = sealed.split('.');
    if (v !== VERSION || !iv || !tag || ct === undefined) throw new Error('Not a sealed value');
    const decipher = createDecipheriv('aes-256-gcm', this.key, Buffer.from(iv, 'base64'));
    decipher.setAAD(Buffer.from(aad, 'utf8'));
    decipher.setAuthTag(Buffer.from(tag, 'base64'));
    return Buffer.concat([decipher.update(Buffer.from(ct, 'base64')), decipher.final()]).toString('utf8');
  }
}
