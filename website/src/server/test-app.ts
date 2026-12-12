/** Test harness: the whole API on an in-memory database, with helpers to sign in and call it like the browser does. */

import { createApi } from './api.ts';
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

export function testApp() {
  const settings = { ...loadSettings({ ORIGIN, INSECURE_COOKIES: '1' }), dataDir: ':memory:' };
  const store = new Store(':memory:');
  const hub = new AgentHub(store);
  const auth = new Auth(store, settings);
  const dispatcher = new Dispatcher(store, hub);
  const live = new LiveTracker(hub, store, dispatcher);
  const accounts = new AgentAccounts(store, hub);
  const api = createApi({ settings, store, hub, auth, dispatcher, live, accounts });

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
    dispatcher.stop();
    live.stop();
    auth.stop();
    hub.stop();
    store.close();
  }

  return { settings, store, hub, auth, dispatcher, live, accounts, api, addUser, client, close };
}
