/** Website entry point: opens the database, connects to every agent, serves the API and the UI. */

import { existsSync } from 'node:fs';
import path from 'node:path';
import { serve } from '@hono/node-server';
import { serveStatic } from '@hono/node-server/serve-static';
import { Hono } from 'hono';
import { createApi } from './api.ts';
import { AgentHub } from './agents/agent-hub.ts';
import { loadSettings } from './settings.ts';
import { Store } from './store.ts';

const settings = loadSettings();
const store = new Store(path.join(settings.dataDir, 'website.db'));
const hub = new AgentHub(store);
hub.start();

const app = new Hono();
app.route('/api', createApi(hub));
if (existsSync(settings.webDir)) {
  app.use('/*', serveStatic({ root: path.relative(process.cwd(), settings.webDir) }));
} else {
  app.get('/', (c) => c.text('UI not built. Run `npm run build`, or use `npm run dev:web` during development.', 503));
}

const server = serve({ fetch: app.fetch, hostname: settings.host, port: settings.port }, (addr) => {
  console.log(`MapArtist website on http://${addr.address}:${addr.port}/ (data: ${settings.dataDir})`);
});

function shutdown(): void {
  hub.stop();
  server.close(() => {
    store.close();
    process.exit(0);
  });
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
