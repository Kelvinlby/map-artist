/** The website's HTTP API for the browser UI. */

import { Hono, type Context } from 'hono';
import type { AgentSettings } from '../shared/agent-protocol.ts';
import type { ApiError, NewAgent } from '../shared/website-api.ts';
import { AgentHttpError } from './agents/agent-client.ts';
import type { AgentHub } from './agents/agent-hub.ts';

export function createApi(hub: AgentHub): Hono {
  const api = new Hono();

  api.get('/agents', (c) => c.json(hub.list()));

  api.post('/agents', async (c) => {
    const body = await readJson(c);
    const agent = parseNewAgent(body);
    if (typeof agent === 'string') return fail(c, 400, agent);
    try {
      return c.json(hub.add(agent), 201);
    } catch (e) {
      if (String(e).includes('UNIQUE')) return fail(c, 409, 'An agent with this URL already exists');
      throw e;
    }
  });

  api.delete('/agents/:id', (c) => {
    const id = Number(c.req.param('id'));
    return hub.remove(id) ? c.body(null, 204) : fail(c, 404, 'No such agent');
  });

  api.put('/agents/:id/settings', async (c) => {
    const body = await readJson(c);
    if (!isSettings(body)) return fail(c, 400, 'Expected {"enabled": boolean}');
    try {
      const saved = await hub.putSettings(Number(c.req.param('id')), body);
      return saved ? c.json(saved) : fail(c, 404, 'No such agent');
    } catch (e) {
      const status = e instanceof AgentHttpError && e.status === 400 ? 400 : 502;
      return fail(c, status, e instanceof Error ? e.message : String(e));
    }
  });

  return api;
}

async function readJson(c: Context): Promise<unknown> {
  try {
    return await c.req.json();
  } catch {
    return undefined;
  }
}

function fail(c: Context, status: 400 | 404 | 409 | 502, error: string) {
  return c.json({ error } satisfies ApiError, status);
}

function parseNewAgent(body: unknown): NewAgent | string {
  if (typeof body !== 'object' || body === null) return 'Expected a JSON object';
  const { name, url, token } = body as Record<string, unknown>;
  if (typeof name !== 'string' || !name.trim()) return 'name is required';
  if (typeof token !== 'string' || !token.trim()) return 'token is required';
  if (typeof url !== 'string') return 'url is required';
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    return 'url is not a valid URL';
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return 'url must be http or https';
  // the agent API lives under /v1 of the base URL; store the base without a trailing slash
  return { name: name.trim(), url: parsed.origin + parsed.pathname.replace(/\/+$/, ''), token: token.trim() };
}

function isSettings(body: unknown): body is AgentSettings {
  return typeof body === 'object' && body !== null && typeof (body as AgentSettings).enabled === 'boolean';
}
