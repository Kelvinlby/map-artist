/**
 * Manage website users from the server's shell (for the first admin, or when every admin is locked out).
 *
 *   npm run user -- add <name> [--admin]     create a user; prints a generated password
 *   npm run user -- reset <name>             new generated password, signs the user out everywhere
 *   npm run user -- role <name> admin|user   change the role, signs the user out everywhere
 *   npm run user -- enable|disable <name>
 *   npm run user -- list
 *
 * Uses DATA_DIR like the server. Safe to run while the server runs (SQLite WAL).
 */

import path from 'node:path';
import { parseArgs } from 'node:util';
import { LIMITS } from '../src/shared/website-api.ts';
import { newWebauthnId } from '../src/server/auth/auth.ts';
import { generatePassword, hashPassword } from '../src/server/auth/password.ts';
import { loadSettings } from '../src/server/settings.ts';
import { Store } from '../src/server/store.ts';

const { positionals, values } = parseArgs({ allowPositionals: true, options: { admin: { type: 'boolean', default: false } } });
const [command, nameRaw, arg] = positionals;
const name = nameRaw?.trim().toLowerCase();
process.umask(0o077);
const store = new Store(path.join(loadSettings().dataDir, 'website.db'));

function need(): NonNullable<ReturnType<Store['userByName']>> {
  const u = name ? store.userByName(name) : null;
  if (!u) {
    console.error(`No user "${name ?? ''}"`);
    process.exit(1);
  }
  return u;
}

switch (command) {
  case 'add': {
    if (!name || !new RegExp(LIMITS.usernamePattern).test(name)) {
      console.error('Username: 3-32 characters, a-z 0-9 _ . -, starting with a letter or digit');
      process.exit(1);
    }
    if (store.userByName(name)) {
      console.error(`User "${name}" exists`);
      process.exit(1);
    }
    const password = generatePassword();
    const role = values.admin ? 'admin' : 'user';
    store.addUser({ username: name, passwordHash: await hashPassword(password), role, disabled: false, webauthnId: newWebauthnId(), createdAt: Date.now() });
    store.audit({ userId: null, username: name, event: 'user.created', detail: `${role} (command line)` });
    console.log(`Created ${role} "${name}". Password (shown once): ${password}`);
    break;
  }
  case 'reset': {
    const u = need();
    const password = generatePassword();
    store.updateUser(u.id, { passwordHash: await hashPassword(password) });
    store.deleteSessionsOf(u.id);
    store.audit({ userId: u.id, username: u.username, event: 'user.password.reset', detail: 'command line' });
    console.log(`New password for "${u.username}" (shown once): ${password}`);
    break;
  }
  case 'role': {
    const u = need();
    if (arg !== 'admin' && arg !== 'user') {
      console.error('Role must be admin or user');
      process.exit(1);
    }
    store.updateUser(u.id, { role: arg });
    store.deleteSessionsOf(u.id);
    store.audit({ userId: u.id, username: u.username, event: 'user.updated', detail: `role ${arg} (command line)` });
    console.log(`"${u.username}" is now ${arg}`);
    break;
  }
  case 'enable':
  case 'disable': {
    const u = need();
    store.updateUser(u.id, { disabled: command === 'disable' });
    store.deleteSessionsOf(u.id);
    store.audit({ userId: u.id, username: u.username, event: 'user.updated', detail: `${command}d (command line)` });
    console.log(`"${u.username}" ${command}d`);
    break;
  }
  case 'list':
    for (const u of store.listUsers()) console.log(`${u.username}\t${u.role}${u.disabled ? '\tdisabled' : ''}`);
    break;
  default:
    console.error('Usage: npm run user -- add <name> [--admin] | reset <name> | role <name> admin|user | enable <name> | disable <name> | list');
    process.exit(1);
}
store.close();
