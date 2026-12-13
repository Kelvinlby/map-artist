/**
 * A fake agent that speaks the agent API (protocol/agent-api.md) without Minecraft.
 * Use it to develop the website and scheduler against several agents at once:
 *
 *   npm run mock-agent -- --port 8701 --token dev
 *   npm run mock-agent -- --port 8702 --token dev
 *
 * Then add http://127.0.0.1:8701 (token "dev") etc. in the website. `--no-platform` fakes an agent whose config has no
 * platform yet: it reports `platform: false` and refuses tasks with 503.
 *
 * It accepts a task (PUT /v2/task) and fakes its progress through the machine's states, one step per
 * `--step-ms` (default 1000): prepare, then per trip its loads (restock, edit, audit) and hold rows, then lock and
 * deliver. It emits `task` events (a warning midway, done at the end), supports DELETE /v2/task (cancelled) and
 * POST /v2/task/release-control (paused for 10 steps, then resumed). The player walks a platform like a real build
 * (doc/platform.md: yard, band, lane), relative to a cell it never reports; status shows `player.platformPos` (relative
 * to that cell) and `task.metersWalked`.
 * GET /v2/task/map returns a map that fills in from north to south.
 *
 * Account swaps (POST/DELETE /v2/account/swap, POST /v2/account/logout) go through HANDOVER (the task pauses),
 * RECONNECT and LOGIN. With `{"refreshToken"}` in the body the sign-in completes after `--login-steps` steps (default
 * 8) as the player in a fake token `rt-<uuid>-...` (else a random one); without a body it shows a fake device code
 * first. Then the task resumes.
 */

import { randomUUID, timingSafeEqual } from 'node:crypto';
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { parseArgs } from 'node:util';
import {
  BLUEPRINT_BYTES,
  PROTOCOL_VERSION,
  type AgentAccount,
  type AgentSettings,
  type AgentStatus,
  type BuildTask,
  type InventoryStatus,
  type TaskEvent,
  type TaskStatus,
} from '../src/shared/agent-protocol.ts';
import { validateBuildTask } from '../src/server/agents/build-task.ts';

const { values } = parseArgs({
  options: {
    port: { type: 'string', default: '8701' },
    token: { type: 'string', default: 'dev' },
    host: { type: 'string', default: '127.0.0.1' },
    'step-ms': { type: 'string', default: '1000' },
    'status-ms': { type: 'string', default: '1000' },
    trips: { type: 'string', default: '4' },
    'no-platform': { type: 'boolean', default: false },
    'login-steps': { type: 'string', default: '8' },
  },
});
const stepMs = Number(values['step-ms']);
/** The protocol sends status every second; tests shorten it. */
const statusMs = Number(values['status-ms']);
const tripCount = Math.max(1, Number(values.trips));
const port = Number(values.port);
const token = values.token!;
const agentId = randomUUID();
let settings: AgentSettings = { enabled: false, dropDespawnSeconds: 180 };
const hasPlatform = !values['no-platform'];
const loginSteps = Math.max(1, Number(values['login-steps']));

// ---- fake account ----

const account: AgentAccount = { uuid: randomUUID(), name: `mock_${port}`, signedIn: true, swap: null, error: null };
let swapSteps = 0;
/** The fake token of the swap under way, or null (device code). */
let swapToken: string | null = null;

function startSwap(logout: boolean): void {
  account.swap = { state: 'HANDOVER', logout, login: null };
  account.error = null;
  swapSteps = 0;
  if (task && !TERMINAL.has(task.status.state) && task.status.state !== 'PAUSED') {
    task.before = task.status.state;
    task.status.state = 'HANDOVER';
  }
}

function stepSwap(): void {
  const sw = account.swap;
  if (!sw) return;
  swapSteps++;
  if (sw.state === 'HANDOVER' && swapSteps >= 3) {
    if (task && task.status.state === 'HANDOVER') {
      task.status.state = 'PAUSED';
      task.status.paused = { reason: 'account swap', item: null };
      emit('paused', 'account swap');
    }
    sw.state = 'RECONNECT';
    account.signedIn = false;
    account.uuid = null;
    account.name = null;
  } else if (sw.state === 'RECONNECT') {
    if (sw.logout) {
      account.swap = null;
      return;
    }
    sw.state = 'LOGIN';
    swapSteps = 0;
    if (!swapToken) sw.login = { url: 'https://www.microsoft.com/link?otc=MOCK1234', verificationUri: 'https://www.microsoft.com/link', code: 'MOCK1234', expiresAt: Date.now() + 15 * 60_000 };
  } else if (sw.state === 'LOGIN' && swapSteps >= loginSteps) {
    account.swap = null;
    account.signedIn = true;
    const fromToken = /^rt-([0-9a-f-]{36})-/.exec(swapToken ?? '')?.[1];
    account.uuid = fromToken ?? randomUUID();
    account.name = `mock_${Math.floor(Math.random() * 10000)}`;
    swapToken = null;
    resumeAfterSwap();
  }
}

function resumeAfterSwap(): void {
  if (task && task.status.state === 'PAUSED' && task.status.paused?.reason === 'account swap') {
    task.status.paused = null;
    task.status.state = task.before || 'VALIDATE';
    emit('resumed', 'account swap');
  }
}

/** The fake walk, relative to the cell's center, rounded as the agent does; the yard's safe spot without a task. */
function platformPos(): { x: number; z: number } | null {
  if (!hasPlatform) return null;
  const [x, z] = task && !TERMINAL.has(task.status.state) ? position(task) : [0.5, 84.5];
  return { x: Math.round(x * 10) / 10, z: Math.round(z * 10) / 10 };
}

function inGame(): boolean {
  return account.signedIn && (account.swap === null || account.swap.state === 'HANDOVER');
}

function status(): AgentStatus {
  return {
    agentId,
    moduleEnabled: settings.enabled,
    platform: hasPlatform,
    connection: { online: inGame(), server: 'mock.local:25565', inQueue: false, queuePosition: 0 },
    player: inGame() ? { username: account.name, uuid: account.uuid, dimension: 'minecraft:overworld', health: 20, food: 20, platformPos: platformPos() } : null,
    task: task ? { ...task.status } : null,
    inventory: inventory(),
    account: { ...account, swap: account.swap ? { ...account.swap } : null },
  };
}

// ---- fake task ----

const TERMINAL = new Set(['DONE', 'FAILED', 'CANCELLED']);
const LOADS_PER_TRIP = 2;
const HOLD_ROWS = 4;
const RELEASE_STEPS = 10;

interface MockTask {
  input: BuildTask;
  status: TaskStatus;
  steps: Generator<void, void, void>;
  /** Steps left in a control release; 0 when not released. */
  released: number;
  /** The state to go back to after a release. */
  before: string;
  /** The held map's colors (x + 128 y); 0 = not drawn yet. */
  colors: Uint8Array;
  blueprint: Uint8Array;
  /** When the current step started, for smooth movement within a step. */
  stepAt: number;
  /** Map rows that are final after the current trip. */
  bandRows: [number, number];
}

/** Where the player is during a task, relative to the cell's center: it walks the platform of doc/platform.md. */
function position(task: MockTask): [number, number] {
  const cx = 0;
  const cz = 0;
  const f = Math.min(1, (Date.now() - task.stepAt) / stepMs);
  const lerp = (a: [number, number], b: [number, number]): [number, number] => [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f];
  const row = (r: number) => cz - 64 + r;
  const safe: [number, number] = [cx + 0.5, cz + 84.5];
  const [b0, b1] = task.bandRows;
  const s = task.status;
  switch (s.state) {
    case 'BUILD.RESTOCK':
      return lerp(safe, [cx + 1.5, cz + 66.5 + 2 * (s.load % 10)]);
    case 'BUILD.TO_BAND':
      return lerp([cx + 1.5, cz + 70.5], [cx - 63.5, row(b0) + 0.5]);
    case 'BUILD.EDIT':
      return [cx - 63.5 + 127 * f, row(b0 + (b1 - b0) * (0.5 + 0.5 * Math.sin(f * 40))) + 0.5];
    case 'BUILD.COLLECT':
      return lerp([cx + 63.5, row(b1) + 0.5], [cx + 0.5, row(b1) + 1.5]);
    case 'BUILD.AUDIT':
      return lerp([cx + 0.5, row(b1) + 1.5], safe);
    case 'BUILD.TO_LANE':
      return lerp(safe, [cx + 0.5, Math.min(cz + 191, row(b0) + 108) + 0.5]);
    case 'BUILD.HOLD':
    case 'BUILD.VERIFY':
      return [cx + 0.5, Math.min(cz + 191, row(s.holdRow) + 108) + 0.5];
    case 'PREPARE.DUMP_INVENTORY':
      return lerp(safe, [cx - 1.5, cz + 66.5]);
    case 'PREPARE.EQUIP':
    case 'PREPARE.SURVEY':
    case 'PREPARE.FETCH_MAP':
      return [cx - 1.5, cz + 68.5];
    case 'LOCK_MAP':
      return lerp(safe, [cx - 1.5, cz + 72.5]);
    case 'RENAME':
      return [cx - 1.5, cz + 74.5];
    case 'DELIVER':
      return [cx - 1.5, cz + 70.5];
    default:
      return safe;
  }
}

/** Draws the map as the hold of a trip would: rows before `final` get their blueprint color, the next ones junk. */
function drawMap(t: MockTask, final: number): void {
  for (let y = 0; y < 128; y++) {
    if (y >= final + 24) break;
    for (let x = 0; x < 128; x++) {
      const i = x + 128 * y;
      const want = t.blueprint[i]!;
      t.colors[i] = y < final ? want : (want & ~3) | ((want + x + y) % 3);
    }
  }
}

let task: MockTask | null = null;
const streams = new Set<ServerResponse>();

function inventory(): InventoryStatus {
  const block = task && !TERMINAL.has(task.status.state) ? Object.values(task.input.palette)[0] : undefined;
  return {
    items: block ? { [block]: 64 * (1 + (task!.status.load % 3)) } : {},
    tools: [
      { item: 'minecraft:diamond_pickaxe', durability: 1500, maxDurability: 1561, mending: true },
      { item: 'minecraft:diamond_shovel', durability: 380, maxDurability: 1561, mending: true },
      { item: 'minecraft:netherite_axe', durability: 140, maxDurability: 2031, mending: false },
    ],
    food: 32,
    totem: true,
    ...(block ? mockStock(task!) : {}),
  };
}

/** Fake restock chest contents and remaining demand: each palette block shrinks as the map is verified. */
function mockStock(t: MockTask): { chests: Record<string, number>; needed: Record<string, number> } {
  const left = 1 - t.status.pixelsVerified / BLUEPRINT_BYTES;
  const chests: Record<string, number> = { 'minecraft:map': 4 };
  const needed: Record<string, number> = {};
  Object.values(t.input.palette).forEach((item, i) => {
    needed[item] = Math.round(((i % 3) + 1) * 900 * left);
    chests[item] = Math.max(0, needed[item]! + (i % 4 === 3 ? -200 : 400) - 64 * (t.status.load % 3));
  });
  return { chests, needed };
}

function emit(kind: TaskEvent['kind'], reason: string | null, detail: unknown = null): void {
  if (!task) return;
  const event: TaskEvent = { id: task.status.id, kind, reason, detail };
  for (const res of streams) res.write(`event: task\ndata: ${JSON.stringify(event)}\n\n`);
}

/** The fake machine: each yield is one step. */
function* run(t: MockTask): Generator<void, void, void> {
  const s = t.status;
  for (const state of ['VALIDATE', 'PREPARE.LOCK_CONTROL', 'PREPARE.GUARD_MODULES', 'PREPARE.DUMP_INVENTORY',
    'PREPARE.EQUIP', 'PREPARE.SURVEY', 'PREPARE.FETCH_MAP', 'PREPARE.PLAN']) {
    s.state = state;
    yield;
  }
  s.trips = tripCount;
  s.loads = tripCount * LOADS_PER_TRIP;
  s.state = 'PREPARE.CREATE_MAP';
  yield;
  s.mapId = 1000 + Math.floor(Math.random() * 9000);
  for (let trip = 1; trip <= tripCount; trip++) {
    s.trip = trip;
    t.bandRows = [Math.round(((trip - 1) * 128) / tripCount), Math.round((trip * 128) / tripCount) - 1];
    for (let l = 0; l < LOADS_PER_TRIP; l++) {
      s.load++;
      for (const state of ['BUILD.SERVICE_STOP', 'BUILD.RESTOCK', 'BUILD.TO_BAND', 'BUILD.EDIT', 'BUILD.COLLECT', 'BUILD.AUDIT']) {
        s.state = state;
        yield;
      }
    }
    s.state = 'BUILD.TO_LANE';
    yield;
    s.state = 'BUILD.HOLD';
    for (let row = 1; row <= HOLD_ROWS; row++) {
      s.holdRow = Math.round(((trip - 1 + row / HOLD_ROWS) * 128) / tripCount);
      drawMap(t, s.holdRow);
      yield;
    }
    s.state = 'BUILD.VERIFY';
    yield;
    s.pixelsVerified = Math.round((trip * BLUEPRINT_BYTES) / tripCount);
    if (trip === Math.ceil(tripCount / 2)) emit('warning', 'restock chest low', { item: Object.values(t.input.palette)[0] ?? null });
  }
  drawMap(t, 128);
  for (const state of ['FINAL_VERIFY', 'LOCK_MAP', 'RENAME', 'DELIVER', 'CLEANUP', 'RESTORE']) {
    s.state = state;
    yield;
  }
  s.state = 'DONE';
  emit('done', null, { mapId: s.mapId });
}

function step(): void {
  stepSwap();
  if (!task || TERMINAL.has(task.status.state)) return;
  if (task.status.state === 'HANDOVER' || task.status.paused?.reason === 'account swap') return;
  if (task.released > 0) {
    if (--task.released === 0) {
      task.status.paused = null;
      task.status.state = task.before;
      emit('resumed', 'control locked again');
    }
    return;
  }
  task.stepAt = Date.now();
  task.steps.next();
}
setInterval(step, stepMs);

/** Adds the fake walk to metersWalked, as the real agent counts it; positions stay in here. */
let lastPos: [number, number] | null = null;
let walked = 0;
setInterval(() => {
  if (!task || TERMINAL.has(task.status.state)) {
    lastPos = null;
    return;
  }
  const p = position(task);
  if (lastPos) walked += Math.hypot(p[0] - lastPos[0], p[1] - lastPos[1]);
  task.status.metersWalked = Math.round(walked);
  lastPos = p;
}, 200);

function startTask(input: BuildTask): TaskStatus {
  const t: MockTask = {
    input,
    status: {
      id: input.taskId, state: 'VALIDATE', trip: 0, trips: 0, load: 0, loads: 0, holdRow: 0,
      pixelsVerified: 0, defects: 0, mapId: null, paused: null, metersWalked: 0,
    },
    steps: undefined as unknown as Generator<void, void, void>,
    released: 0,
    before: '',
    colors: new Uint8Array(BLUEPRINT_BYTES),
    blueprint: new Uint8Array(Buffer.from(input.blueprint, 'base64')),
    stepAt: Date.now(),
    bandRows: [0, 0],
  };
  t.steps = run(t);
  task = t;
  walked = 0;
  lastPos = null;
  t.steps.next(); // enter VALIDATE
  return { ...t.status };
}

async function readBody(req: IncomingMessage): Promise<string> {
  let body = '';
  for await (const chunk of req) body += chunk;
  return body;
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

const server = createServer(async (req, res) => {
  if (!authorized(req)) return json(res, 401, { error: 'Missing or wrong bearer token' });
  const route = `${req.method} ${req.url}`;
  switch (route) {
    case 'GET /v2/info':
    case 'GET /v1/info': // an older website asks here first
      return json(res, 200, { protocol: PROTOCOL_VERSION, agentId, pluginVersion: 'mock', mcVersion: '26.3.0' });
    case 'GET /v2/status':
      return json(res, 200, status());
    case 'GET /v2/settings':
      return json(res, 200, settings);
    case 'PUT /v2/settings': {
      const body = await readBody(req);
      try {
        const parsed = JSON.parse(body) as AgentSettings;
        if (typeof parsed?.enabled !== 'boolean') throw new Error('enabled must be a boolean');
        const d = parsed.dropDespawnSeconds ?? 180;
        if (!Number.isInteger(d) || d < 10 || d > 3600) throw new Error('dropDespawnSeconds must be 10..3600');
        settings = { enabled: parsed.enabled, dropDespawnSeconds: d };
        return json(res, 200, settings);
      } catch (e) {
        return json(res, 400, { error: String(e) });
      }
    }
    case 'PUT /v2/task': {
      if (!hasPlatform) return json(res, 503, { error: 'No platform configured' });
      if (task && !TERMINAL.has(task.status.state)) return json(res, 409, { error: `Task ${task.status.id} is running` });
      let parsed: unknown;
      try {
        parsed = JSON.parse(await readBody(req));
      } catch (e) {
        return json(res, 400, { error: String(e) });
      }
      const input = validateBuildTask(parsed);
      if (typeof input === 'string') return json(res, 400, { error: input });
      return json(res, 200, startTask(input));
    }
    case 'DELETE /v2/task':
      if (task && !TERMINAL.has(task.status.state)) {
        task.status.state = 'CANCELLED';
        task.status.paused = null;
        emit('cancelled', 'cancelled by the website');
      }
      res.writeHead(204, { 'Cache-Control': 'no-store' });
      return res.end();
    case 'GET /v2/task/map':
      if (!task || task.status.mapId === null) return json(res, 404, { error: 'No map' });
      return json(res, 200, { mapId: task.status.mapId, colors: Buffer.from(task.colors).toString('base64') });
    case 'POST /v2/task/release-control':
      if (task && !TERMINAL.has(task.status.state) && task.released === 0) {
        task.released = RELEASE_STEPS;
        task.before = task.status.state;
        task.status.state = 'PAUSED';
        task.status.paused = { reason: 'control released', item: null };
        emit('paused', 'control released');
      }
      res.writeHead(204, { 'Cache-Control': 'no-store' });
      return res.end();
    case 'POST /v2/account/swap':
    case 'POST /v2/account/logout':
      if (account.swap) return json(res, 409, { error: `An account swap is under way (${account.swap.state})` });
      {
        let token: string | null = null;
        const body = await readBody(req);
        if (body.trim()) {
          try {
            const t = (JSON.parse(body) as { refreshToken?: unknown }).refreshToken;
            token = typeof t === 'string' && t ? t : null;
          } catch {
            return json(res, 400, { error: 'Expected {"refreshToken": string} or no body' });
          }
        }
        startSwap(route.endsWith('logout'));
        swapToken = route.endsWith('logout') ? null : token;
      }
      return json(res, 202, account);
    case 'DELETE /v2/account/swap': {
      const sw = account.swap;
      if (sw?.state === 'RECONNECT') return json(res, 409, { error: 'The account is reconnecting; try again in a moment' });
      if (sw) {
        account.swap = null;
        account.error = sw.state === 'LOGIN' ? 'Login cancelled' : 'Swap cancelled';
        if (sw.state === 'HANDOVER') {
          if (task?.status.state === 'HANDOVER') task.status.state = task.before;
        }
      }
      res.writeHead(204, { 'Cache-Control': 'no-store' });
      return res.end();
    }
    case 'GET /v2/events': {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
      streams.add(res);
      let last = '';
      const tick = () => {
        const s = JSON.stringify(settings);
        if (s !== last) res.write(`event: settings\ndata: ${s}\n\n`);
        last = s;
        res.write(`event: status\ndata: ${JSON.stringify(status())}\n\n`);
      };
      tick();
      const t = setInterval(tick, statusMs);
      req.on('close', () => {
        clearInterval(t);
        streams.delete(res);
      });
      return;
    }
    default:
      return json(res, 404, { error: 'Not found' });
  }
});
server.listen(port, values.host, () => {
  const addr = server.address();
  const actual = typeof addr === 'object' && addr ? addr.port : port;
  console.log(`mock agent ${agentId} on http://${values.host}:${actual} (token "${token}")`);
});
