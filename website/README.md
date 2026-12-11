# MapArtist website (coordinator)

One web app that connects to every MapArtist agent (ZenithProxy + plugin), shows their state and, as it grows, plans map-art builds and shares the work out across them.

Run every command below from this `website/` folder. Needs Node 24 or newer.

## Run

```bash
npm install
npm run build   # builds the browser UI into dist/web
npm start       # serves UI + API on http://127.0.0.1:8787
```

Environment variables: `HOST` (default `127.0.0.1`), `PORT` (default `8787`), `DATA_DIR` (default `./data`, holds `website.db`).

The UI has no login yet. Keep it on localhost, or put it behind something that authenticates.

## Develop

Two terminals:

```bash
npm run dev:server   # API server, restarts on change (port 8787)
```

```bash
npm run dev:web      # UI with hot reload on http://localhost:5173, forwards /api to the server
```

No Minecraft needed: start fake agents and add them in the UI (URL `http://127.0.0.1:8701`, token `dev`):

```bash
npm run mock-agent -- --port 8701 --token dev
```

A mock agent accepts tasks (`PUT /api/agents/:id/task` with a `BuildTask`, see `protocol/agent-api.md`) and fakes their progress, one state per `--step-ms` (default 1000) over `--trips` trips (default 4). It supports cancel (`DELETE /api/agents/:id/task`) and release control (`POST /api/agents/:id/task/release-control`, paused for 10 steps).

Checks: `npm run typecheck`, `npm test`.

## Layout

```
src/
  shared/       types used by both the server and the browser
    agent-protocol.ts   agent API wire types (mirror of protocol/agent-api.md)
    website-api.ts      this website's own /api types
  server/       Node server (Hono), run by tsx
    main.ts             entry point
    settings.ts         env settings
    store.ts            SQLite (node:sqlite), schema migrations
    api.ts              /api routes for the UI
    agents/             links to agents: agent-client.ts (one agent), agent-hub.ts (all), sse.ts
  web/          browser UI (React, bundled by Vite)
scripts/
  mock-agent.ts fake agent for development
```
