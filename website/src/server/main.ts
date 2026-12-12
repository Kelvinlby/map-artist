/** Website entry point: opens the database, connects to every agent, serves the API and the UI. */

import { existsSync } from 'node:fs';
import path from 'node:path';
import { serve } from '@hono/node-server';
import { serveStatic } from '@hono/node-server/serve-static';
import { Hono } from 'hono';
import { createApi } from './api.ts';
import { McAccounts } from './accounts/accounts.ts';
import { Microsoft } from './accounts/microsoft.ts';
import { Vault } from './accounts/vault.ts';
import { AgentAccounts } from './agents/agent-accounts.ts';
import { AgentHub } from './agents/agent-hub.ts';
import { Auth } from './auth/auth.ts';
import { securityHeaders } from './http.ts';
import { LiveTracker } from './live.ts';
import { Dispatcher } from './queue/dispatcher.ts';
import { loadSettings } from './settings.ts';
import { Store } from './store.ts';
import { themeCss } from './theme.ts';

// everything this process writes (database, WAL, account key, logs it opens) is private to this user
process.umask(0o077);
const settings = loadSettings();
const vault = Vault.load(settings.dataDir);
const store = new Store(path.join(settings.dataDir, 'website.db'), vault);
const hub = new AgentHub(store);
const auth = new Auth(store, settings);
const dispatcher = new Dispatcher(store, hub);
const live = new LiveTracker(hub, store, dispatcher);
const mcAccounts = new McAccounts(store, vault, new Microsoft());
mcAccounts.agentName = (id) => hub.get(id)?.name ?? null;
const accounts = new AgentAccounts(store, hub, mcAccounts, { allowPlainLinks: settings.allowPlainAgentLinks });
hub.start();
accounts.start();
mcAccounts.start();
dispatcher.start();
live.start();

const app = new Hono();
app.use('*', securityHeaders(settings));
app.route('/api', createApi({ settings, store, hub, auth, dispatcher, live, accounts, mcAccounts }));
app.get('/theme.css', (c) => c.body(themeCss(settings.accent), 200, { 'Content-Type': 'text/css; charset=utf-8', 'Cache-Control': 'no-cache' }));
if (existsSync(settings.webDir)) {
  const root = path.relative(process.cwd(), settings.webDir);
  app.use('/*', serveStatic({ root }));
  // single-page app: unknown paths get the UI
  app.get('*', serveStatic({ root, path: 'index.html' }));
} else {
  app.get('/', (c) => c.text('UI not built. Run `npm run build`, or use `npm run dev:web` during development.', 503));
}

const server = serve({ fetch: app.fetch, hostname: settings.host, port: settings.port }, (addr) => {
  console.log(`MapArtist website on http://${addr.address}:${addr.port}/ (open it at ${settings.origin}; data: ${settings.dataDir})`);
  if (store.countUsers() === 0) console.log('No users yet. Create the first admin with: npm run user -- add <name> --admin');
});

function shutdown(): void {
  dispatcher.stop();
  live.stop();
  accounts.stop();
  mcAccounts.stop();
  auth.stop();
  hub.stop();
  server.close(() => {
    store.close();
    process.exit(0);
  });
  // open event streams keep the server from closing
  setTimeout(() => {
    store.close();
    process.exit(0);
  }, 2_000).unref();
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
