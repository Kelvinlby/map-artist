/**
 * A fake agent that speaks the agent API (protocol/agent-api.md) without Minecraft.
 * Use it to develop the website and scheduler against several agents at once:
 *
 *   npm run mock-agent -- --port 8701 --token dev
 *   npm run mock-agent -- --port 8702 --token dev
 *
 * Then add http://127.0.0.1:8701 (token "dev") etc. in the website.
 */

import { randomUUID, timingSafeEqual } from 'node:crypto';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { parseArgs } from 'node:util';
import { PROTOCOL_VERSION, type AgentSettings, type AgentStatus } from '../src/shared/agent-protocol.ts';

const { values } = parseArgs({
  options: {
    port: { type: 'string', default: '8701' },
    token: { type: 'string', default: 'dev' },
    host: { type: 'string', default: '127.0.0.1' },
  },
});
const port = Number(values.port);
const token = values.token!;
const agentId = randomUUID();
let settings: AgentSettings = { enabled: false };
const started = Date.now();

function status(): AgentStatus {
  const t = (Date.now() - started) / 10_000;
  return {
    agentId,
    moduleEnabled: settings.enabled,
    connection: { online: true, server: 'mock.local:25565', inQueue: false, queuePosition: 0 },
    player: {
      username: `mock_${port}`,
      dimension: 'minecraft:overworld',
      x: port * 10 + Math.cos(t) * 20,
      y: 64,
      z: Math.sin(t) * 20,
      health: 20,
      food: 20,
    },
    task: null,
  };
}

function authorized(req: IncomingMessage): boolean {
  const given = Buffer.from(req.headers.authorization ?? '');
  const expected = Buffer.from(`Bearer ${token}`);
  return given.length === expected.length && timingSafeEqual(given, expected);
}

function json(res: ServerResponse, code: number, body: unknown): void {
  res.writeHead(code, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(body));
}

createServer(async (req, res) => {
  if (!authorized(req)) return json(res, 401, { error: 'Missing or wrong bearer token' });
  const route = `${req.method} ${req.url}`;
  switch (route) {
    case 'GET /v1/info':
      return json(res, 200, { protocol: PROTOCOL_VERSION, agentId, pluginVersion: 'mock', mcVersion: '26.3.0' });
    case 'GET /v1/status':
      return json(res, 200, status());
    case 'GET /v1/settings':
      return json(res, 200, settings);
    case 'PUT /v1/settings': {
      let body = '';
      for await (const chunk of req) body += chunk;
      try {
        const parsed = JSON.parse(body) as AgentSettings;
        if (typeof parsed?.enabled !== 'boolean') throw new Error('enabled must be a boolean');
        settings = parsed;
        return json(res, 200, settings);
      } catch (e) {
        return json(res, 400, { error: String(e) });
      }
    }
    case 'GET /v1/events': {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
      let last = '';
      const tick = () => {
        const s = JSON.stringify(settings);
        if (s !== last) res.write(`event: settings\ndata: ${s}\n\n`);
        last = s;
        res.write(`event: status\ndata: ${JSON.stringify(status())}\n\n`);
      };
      tick();
      const t = setInterval(tick, 1_000);
      req.on('close', () => clearInterval(t));
      return;
    }
    default:
      return json(res, 404, { error: 'Not found' });
  }
}).listen(port, values.host, () => console.log(`mock agent ${agentId} on http://${values.host}:${port} (token "${token}")`));
