/** Test harness: the whole API on an in-memory database, with helpers to sign in and call it like the browser does. */

import { createApi } from './api.ts';
import { McAccounts } from './accounts/accounts.ts';
import { AuthError, type MicrosoftApi } from './accounts/microsoft.ts';
import { Vault } from './accounts/vault.ts';
import { AgentAccounts } from './agents/agent-accounts.ts';
import { AgentHub } from './agents/agent-hub.ts';
import { Auth, newWebauthnId } from './auth/auth.ts';
import { hashPassword } from './auth/password.ts';
import { LiveTracker } from './live.ts';
import { Dispatcher } from './queue/dispatcher.ts';
import { loadSettings } from './settings.ts';
import { Store } from './store.ts';
import type { Role } from '../shared/website-api.ts';

export const ORIGIN = 'http://localhost:8787';

/**
 * A fake Microsoft: every device code is signed in at once, as the player queued with `next` or a new one. Tokens
 * carry the profile's UUID; `revoke` makes that profile's refreshes fail as revoked.
 */
export function fakeMicrosoft() {
  let n = 0;
  const revoked = new Set<string>();
  const names = new Map<string, string>();
  const queue: { uuid: string; name: string }[] = [];
  const ms: MicrosoftApi & { next(uuid: string, name: string): void; revoke(uuid: string): void } = {
    next: (uuid, name) => void queue.push({ uuid, name }),
    revoke: (uuid) => void revoked.add(uuid),
    deviceCode: async () => ({ deviceCode: `dc-${++n}`, userCode: `CODE${n}`, verificationUri: 'https://www.microsoft.com/link', interval: 0.01, expiresAt: Date.now() + 60_000 }),
    pollDeviceCode: async () => {
      const p = queue.shift() ?? { uuid: `00000000-0000-0000-0000-${String(++n).padStart(12, '0')}`, name: `player${n}` };
      names.set(p.uuid, p.name);
      return { accessToken: `at-${p.uuid}`, refreshToken: `rt-${p.uuid}-${++n}` };
    },
    refresh: async (rt) => {
      const uuid = rt.slice(3, 39);
      if (revoked.has(uuid)) throw new AuthError('Microsoft refresh failed (invalid_grant)', true);
      return { accessToken: `at-${uuid}`, refreshToken: `rt-${uuid}-${++n}` };
    },
    profile: async (at) => {
      const uuid = at.slice(3, 39);
      return { uuid, name: names.get(uuid) ?? 'unknown' };
    },
  };
  return ms;
}

export function testApp() {
  const settings = { ...loadSettings({ ORIGIN, INSECURE_COOKIES: '1' }), dataDir: ':memory:' };
  const vault = Vault.load(':memory:', {});
  const store = new Store(':memory:', vault);
  const hub = new AgentHub(store);
  const auth = new Auth(store, settings);
  const dispatcher = new Dispatcher(store, hub);
  const live = new LiveTracker(hub, store, dispatcher);
  const microsoft = fakeMicrosoft();
  const mcAccounts = new McAccounts(store, vault, microsoft);
  mcAccounts.agentName = (id) => hub.get(id)?.name ?? null;
  const accounts = new AgentAccounts(store, hub, mcAccounts);
  const api = createApi({ settings, store, hub, auth, dispatcher, live, accounts, mcAccounts });

  async function addUser(username: string, password: string, role: Role = 'user') {
    return store.addUser({ username, passwordHash: await hashPassword(password), role, disabled: false, webauthnId: newWebauthnId(), createdAt: Date.now() });
  }

  /** A client with its own cookie jar. */
  function client() {
    let cookie = '';
    async function call(method: string, path: string, body?: unknown, headers: Record<string, string> = {}): Promise<Response> {
      const res = await api.request(path, {
        method,
        headers: {
          Origin: ORIGIN,
          ...(cookie ? { Cookie: cookie } : {}),
          ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
          ...headers,
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
      const set = res.headers.get('set-cookie');
      if (set) {
        const m = /^(ma_session)=([^;]*)/.exec(set);
        if (m) cookie = m[2] ? `${m[1]}=${m[2]}` : '';
      }
      return res;
    }
    return {
      call,
      async login(username: string, password: string) {
        const res = await call('POST', '/auth/login', { username, password });
        if (res.status !== 200) throw new Error(`login failed: ${res.status} ${await res.text()}`);
      },
      get cookie() {
        return cookie;
      },
    };
  }

  function close() {
    mcAccounts.stop();
    dispatcher.stop();
    live.stop();
    auth.stop();
    hub.stop();
    store.close();
  }

  return { settings, store, hub, auth, dispatcher, live, accounts, mcAccounts, microsoft, api, addUser, client, close };
}
