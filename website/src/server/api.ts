/**
 * The website's HTTP API for the browser UI. Every route except the theme and sign-in needs a session; admin routes
 * check the role on the server for every request. Normal users can read agents and the queue, submit projects and
 * withdraw their own projects before any of their maps started. Admins manage agents, users and the queue order.
 */

import { Hono, type Context, type MiddlewareHandler } from 'hono';
import { bodyLimit } from 'hono/body-limit';
import { deleteCookie, getCookie, setCookie } from 'hono/cookie';
import { streamSSE } from 'hono/streaming';
import { BLUEPRINT_BYTES, type AgentSettings } from '../shared/agent-protocol.ts';
import { COLOR_BY_ID, isBuildablePixel, MAX_COLORS_PER_MAP } from '../shared/map-colors.ts';
import {
  LIMITS,
  type LiveAgent,
  type LiveMap,
  type Me,
  type NewAgent,
  type PasskeyView,
  type Role,
  type SessionView,
  type UserView,
} from '../shared/website-api.ts';
import { AgentHttpError } from './agents/agent-client.ts';
import type { AgentHub } from './agents/agent-hub.ts';
import { AccountError, type AgentAccounts } from './agents/agent-accounts.ts';
import { AccountsError, type McAccounts } from './accounts/accounts.ts';
import { validateBuildTask } from './agents/build-task.ts';
import { Auth, newWebauthnId, SESSION_MAX_MS, UserError, type Authenticated } from './auth/auth.ts';
import { checkPasswordPolicy, generatePassword, hashPassword } from './auth/password.ts';
import { clientIp, fail, isObject, readJson, sameOrigin } from './http.ts';
import type { LiveTracker } from './live.ts';
import { colorsUsed } from './queue/agent-task.ts';
import type { Dispatcher } from './queue/dispatcher.ts';
import type { Settings } from './settings.ts';
import type { Store, UserRecord } from './store.ts';

export interface ApiDeps {
  settings: Settings;
  store: Store;
  hub: AgentHub;
  auth: Auth;
  dispatcher: Dispatcher;
  live: LiveTracker;
  accounts: AgentAccounts;
  mcAccounts: McAccounts;
}

type Env = { Variables: { auth: Authenticated } };

const USERNAME = new RegExp(LIMITS.usernamePattern);
const BASE64 = /^[A-Za-z0-9+/]*={0,2}$/;

export function cookieName(settings: Settings): string {
  return settings.secureCookies ? '__Host-ma_session' : 'ma_session';
}

export function createApi(deps: ApiDeps): Hono<Env> {
  const { settings, store, hub, auth, dispatcher, live, accounts, mcAccounts } = deps;
  const api = new Hono<Env>();
  const COOKIE = cookieName(settings);
  const ip = (c: Context) => clientIp(c, settings);

  api.use('*', sameOrigin(settings));
  // projects carry up to 64 maps (~1.4 MB as base64); everything else is small
  api.use('*', async (c, next) => {
    const max = c.req.path === '/api/projects' || c.req.path === '/projects' ? 4 * 1024 * 1024 : 64 * 1024;
    return bodyLimit({ maxSize: max, onError: (cc) => fail(cc, 413, 'Request too large') })(c, next);
  });

  const setSession = (c: Context, token: string) =>
    setCookie(c, COOKIE, token, {
      httpOnly: true, secure: settings.secureCookies, sameSite: 'Strict', path: '/', maxAge: Math.floor(SESSION_MAX_MS / 1000),
    });

  const requireUser: MiddlewareHandler<Env> = async (c, next) => {
    const a = auth.authenticate(getCookie(c, COOKIE));
    if (!a) return fail(c, 401, 'Not signed in');
    c.set('auth', a);
    await next();
  };
  const requireAdmin: MiddlewareHandler<Env> = async (c, next) => {
    if (c.var.auth.user.role !== 'admin') return fail(c, 403, 'Admins only');
    await next();
  };
  const me = (u: UserRecord): Me => ({ id: u.id, username: u.username, role: u.role });
  const audit = (c: Context<Env>, event: string, detail?: string) =>
    store.audit({ userId: c.var.auth.user.id, username: c.var.auth.user.username, event, detail, ip: ip(c) });

  // ---- public ----

  api.get('/theme', (c) => c.json({ accent: settings.accent }));

  api.post('/auth/login', async (c) => {
    const body = await readJson(c);
    if (!isObject(body)) return fail(c, 400, 'Expected {username, password}');
    const r = await auth.login(body.username, body.password, ip(c), c.req.header('user-agent') ?? '');
    if (!r.ok) return fail(c, r.status, r.error);
    setSession(c, r.token);
    return c.json(me(r.user));
  });

  api.post('/auth/passkey/options', async (c) => c.json(await auth.beginLogin()));

  api.post('/auth/passkey/verify', async (c) => {
    const body = await readJson(c);
    if (!isObject(body)) return fail(c, 400, 'Expected {ceremony, response}');
    const r = await auth.finishLogin(body.ceremony, body.response, ip(c), c.req.header('user-agent') ?? '');
    if (!r.ok) return fail(c, r.status, r.error);
    setSession(c, r.token);
    return c.json(me(r.user));
  });

  // everything below needs a session
  api.use('*', requireUser);

  api.get('/auth/me', (c) => c.json(me(c.var.auth.user)));

  api.post('/auth/logout', (c) => {
    auth.logout(c.var.auth.session.tokenHash);
    deleteCookie(c, COOKIE, { path: '/', secure: settings.secureCookies });
    return c.body(null, 204);
  });

  // ---- own account ----

  api.post('/account/password', async (c) => {
    const body = await readJson(c);
    if (!isObject(body)) return fail(c, 400, 'Expected {current, next}');
    const user = c.var.auth.user;
    const check = await auth.confirmPassword(user, body.current, ip(c));
    if (check === 'throttled') return fail(c, 429, 'Too many attempts. Try again later.');
    if (check === 'wrong') return fail(c, 403, 'Current password is wrong');
    const problem = checkPasswordPolicy(body.next, user.username, LIMITS.passwordMin, LIMITS.passwordMax);
    if (problem) return fail(c, 400, problem);
    store.updateUser(user.id, { passwordHash: await hashPassword(body.next as string) });
    const ended = store.deleteSessionsOf(user.id, c.var.auth.session.tokenHash);
    audit(c, 'password.changed', `${ended} other sessions ended`);
    return c.body(null, 204);
  });

  api.get('/account/passkeys', (c) =>
    c.json(store.passkeysOf(c.var.auth.user.id).map((p): PasskeyView => ({ id: p.id, name: p.name, createdAt: p.createdAt, lastUsedAt: p.lastUsedAt }))),
  );

  api.post('/account/passkeys/options', async (c) => {
    const body = await readJson(c);
    const user = c.var.auth.user;
    const check = await auth.confirmPassword(user, isObject(body) ? body.password : undefined, ip(c));
    if (check === 'throttled') return fail(c, 429, 'Too many attempts. Try again later.');
    if (check === 'wrong') return fail(c, 403, 'Password is wrong');
    try {
      return c.json(await auth.beginRegistration(user, c.var.auth.session.tokenHash));
    } catch (e) {
      if (e instanceof UserError) return fail(c, 400, e.message);
      throw e;
    }
  });

  api.post('/account/passkeys', async (c) => {
    const body = await readJson(c);
    if (!isObject(body)) return fail(c, 400, 'Expected {ceremony, response, name}');
    try {
      await auth.finishRegistration(c.var.auth.user, c.var.auth.session.tokenHash, body.ceremony, body.response, body.name, ip(c));
      return c.body(null, 201);
    } catch (e) {
      if (e instanceof UserError) return fail(c, 400, e.message);
      throw e;
    }
  });

  api.delete('/account/passkeys/:id', async (c) => {
    const body = await readJson(c);
    const user = c.var.auth.user;
    const check = await auth.confirmPassword(user, isObject(body) ? body.password : undefined, ip(c));
    if (check === 'throttled') return fail(c, 429, 'Too many attempts. Try again later.');
    if (check === 'wrong') return fail(c, 403, 'Password is wrong');
    if (!store.deletePasskey(user.id, c.req.param('id'))) return fail(c, 404, 'No such passkey');
    audit(c, 'passkey.removed');
    return c.body(null, 204);
  });

  api.get('/account/sessions', (c) => {
    const current = c.var.auth.session.tokenHash;
    return c.json(store.sessionsOf(c.var.auth.user.id).map((s): SessionView => ({
      id: s.tokenHash.slice(0, 16), current: s.tokenHash === current, createdAt: s.createdAt, lastSeenAt: s.lastSeenAt,
      ip: s.ip, userAgent: s.userAgent,
    })));
  });

  api.delete('/account/sessions/:id', (c) => {
    const id = c.req.param('id');
    const s = store.sessionsOf(c.var.auth.user.id).find((x) => x.tokenHash.slice(0, 16) === id);
    if (!s || id.length !== 16) return fail(c, 404, 'No such session');
    store.deleteSession(s.tokenHash);
    audit(c, 'session.revoked');
    return c.body(null, 204);
  });

  // ---- live view ----

  api.get('/live', (c) => {
    const admin = c.var.auth.user.role === 'admin';
    const viewer = { id: c.var.auth.user.id, role: c.var.auth.user.role };
    const tokenHash = c.var.auth.session.tokenHash;
    return streamSSE(c, async (stream) => {
      const queue: { event: string; data: string }[] = [];
      let wake: (() => void) | null = null;
      const push = (event: string, data: unknown) => {
        if (event === 'agents') {
          // keep only the newest agents snapshot in the queue
          const i = queue.findIndex((m) => m.event === 'agents');
          if (i >= 0) queue.splice(i, 1);
        }
        if (queue.length > 200) queue.splice(0, queue.length - 200);
        queue.push({ event, data: JSON.stringify(data) });
        wake?.();
      };
      push('queue', { version: dispatcher.version });
      for (const m of live.maps()) if (m.colors) push('map', m);
      push('agents', accounts.decorate(live.agents(admin), viewer));
      const unsubscribe = live.subscribe({
        agents: (agents: LiveAgent[]) => push('agents', accounts.decorate(admin ? agents : agents.map((a) => ({ ...a, url: null })), viewer)),
        map: (m: LiveMap) => push('map', m),
      });
      const offQueue = dispatcher.onChange((version) => push('queue', { version }));
      let lastCheck = Date.now();
      stream.onAbort(() => wake?.());
      try {
        while (!stream.aborted) {
          if (Date.now() - lastCheck > 10_000) {
            lastCheck = Date.now();
            if (!auth.sessionAlive(tokenHash)) break;
          }
          const next = queue.shift();
          if (next) {
            await stream.writeSSE(next);
            continue;
          }
          await new Promise<void>((resolve) => {
            wake = resolve;
            setTimeout(resolve, 15_000);
          });
          wake = null;
          if (queue.length === 0 && !stream.aborted) await stream.writeSSE({ event: 'ping', data: '{}' });
        }
      } finally {
        unsubscribe();
        offQueue();
      }
    });
  });

  // ---- agents ----

  api.get('/agents', (c) => {
    const u = c.var.auth.user;
    return c.json(accounts.decorate(hub.list(u.role === 'admin'), { id: u.id, role: u.role }));
  });

  // ---- saved Minecraft accounts (Microsoft sign-ins; tokens sealed on the server, never returned) ----

  const viewerOf = (c: Context<Env>) => ({ id: c.var.auth.user.id, role: c.var.auth.user.role });

  api.get('/mc-accounts', (c) => c.json(mcAccounts.list(viewerOf(c))));

  api.post('/mc-accounts/login', async (c) => {
    try {
      const login = await mcAccounts.beginLogin(viewerOf(c));
      audit(c, 'mc-account.login.started');
      return c.json(login, 201);
    } catch (e) {
      if (e instanceof AccountsError) return fail(c, e.status, e.message);
      throw e;
    }
  });

  api.get('/mc-accounts/login/:id', (c) => {
    const login = mcAccounts.login(viewerOf(c), c.req.param('id'));
    return login ? c.json(login) : fail(c, 404, 'No such sign-in');
  });

  api.delete('/mc-accounts/login/:id', (c) => (mcAccounts.cancelLogin(viewerOf(c), c.req.param('id')) ? c.body(null, 204) : fail(c, 404, 'No such sign-in')));

  api.delete('/mc-accounts/:id', async (c) => {
    const id = Number(c.req.param('id'));
    let agents: number[];
    try {
      const a = mcAccounts.usable(viewerOf(c), id);
      agents = mcAccounts.remove(viewerOf(c), id);
      audit(c, 'mc-account.deleted', `${a.name} (${a.ownerName})`);
    } catch (e) {
      if (e instanceof AccountsError) return fail(c, e.status, e.message);
      throw e;
    }
    // agents playing as it are signed out: nothing of a deleted account stays in use
    await accounts.forget(agents);
    return c.body(null, 204);
  });

  // ---- account swap on agents ----

  const accountAction = (event: string, f: (viewer: { id: number; role: Role }, agentId: number, body: unknown) => Promise<void>, status: 202 | 204) =>
    async (c: Context<Env>) => {
      const id = Number(c.req.param('id'));
      const body = c.req.method === 'POST' ? await readJson(c) : undefined;
      try {
        await f(viewerOf(c), id, body);
      } catch (e) {
        if (e instanceof AccountError || e instanceof AccountsError) return fail(c, e.status, e.message);
        return agentFailure(c, e);
      }
      audit(c, event, String(id));
      return c.body(null, status);
    };

  api.post('/agents/:id/account/swap', accountAction('agent.account.swap', (v, id, body) => {
    const accountId = isObject(body) ? body.accountId : undefined;
    if (!Number.isInteger(accountId)) throw new AccountsError(400, 'Expected {accountId: number}');
    return accounts.swap(v, id, accountId as number);
  }, 202));
  api.delete('/agents/:id/account/swap', accountAction('agent.account.swap.cancelled', (v, id) => accounts.cancel(v, id), 204));
  api.post('/agents/:id/account/logout', accountAction('agent.account.logout', (v, id) => accounts.logout(v, id), 202));

  api.get('/heads/:uuid', async (c) => {
    const png = await accounts.skin(c.req.param('uuid').toLowerCase(), viewerOf(c));
    if (!png) return fail(c, 404, 'No skin');
    return c.body(new Uint8Array(png), 200, { 'Content-Type': 'image/png', 'Cache-Control': 'private, max-age=1800' });
  });

  api.post('/agents', requireAdmin, async (c) => {
    const agent = parseNewAgent(await readJson(c));
    if (typeof agent === 'string') return fail(c, 400, agent);
    try {
      const view = hub.add(agent);
      audit(c, 'agent.added', `${agent.name} ${agent.url}`);
      return c.json(view, 201);
    } catch (e) {
      if (String(e).includes('UNIQUE')) return fail(c, 409, 'An agent with this URL already exists');
      throw e;
    }
  });

  api.delete('/agents/:id', requireAdmin, (c) => {
    const id = Number(c.req.param('id'));
    if (!hub.remove(id)) return fail(c, 404, 'No such agent');
    audit(c, 'agent.removed', String(id));
    dispatcher.changed();
    return c.body(null, 204);
  });

  api.put('/agents/:id/settings', requireAdmin, async (c) => {
    const body = await readJson(c);
    if (!isSettings(body)) return fail(c, 400, 'Expected {"enabled": boolean}');
    try {
      const saved = await hub.putSettings(Number(c.req.param('id')), body);
      return saved ? c.json(saved) : fail(c, 404, 'No such agent');
    } catch (e) {
      return agentFailure(c, e);
    }
  });

  api.put('/agents/:id/task', requireAdmin, async (c) => {
    const task = validateBuildTask(await readJson(c));
    if (typeof task === 'string') return fail(c, 400, task);
    try {
      const result = await hub.putTask(Number(c.req.param('id')), task);
      return result ? c.json(result) : fail(c, 404, 'No such agent');
    } catch (e) {
      return agentFailure(c, e);
    }
  });

  api.delete('/agents/:id/task', requireAdmin, async (c) => {
    try {
      const ok = await hub.cancelTask(Number(c.req.param('id')));
      if (ok) audit(c, 'agent.task.cancelled', c.req.param('id'));
      return ok ? c.body(null, 204) : fail(c, 404, 'No such agent');
    } catch (e) {
      return agentFailure(c, e);
    }
  });

  api.post('/agents/:id/task/release-control', requireAdmin, async (c) => {
    try {
      return (await hub.releaseControl(Number(c.req.param('id')))) ? c.body(null, 204) : fail(c, 404, 'No such agent');
    } catch (e) {
      return agentFailure(c, e);
    }
  });

  // ---- queue ----

  api.get('/queue', (c) => c.json(dispatcher.view(c.var.auth.user.id)));

  api.post('/projects', async (c) => {
    const user = c.var.auth.user;
    const parsed = parseProject(await readJson(c));
    if (typeof parsed === 'string') return fail(c, 400, parsed);
    if (user.role !== 'admin' && store.countQueuedProjectsOf(user.id) >= LIMITS.maxQueuedProjectsPerUser) {
      return fail(c, 429, `At most ${LIMITS.maxQueuedProjectsPerUser} unfinished projects per user`);
    }
    const project = store.addProject(
      { ownerId: user.id, ownerName: user.username, name: parsed.name, gridW: parsed.gridW, gridH: parsed.gridH, palette: parsed.palette, createdAt: Date.now() },
      parsed.maps,
    );
    audit(c, 'project.added', `${project.id} ${project.name} (${parsed.gridW}x${parsed.gridH})`);
    dispatcher.changed();
    void dispatcher.tick();
    return c.json({ id: project.id }, 201);
  });

  api.get('/projects/:id/blueprints', (c) => {
    const id = Number(c.req.param('id'));
    if (!store.project(id)) return fail(c, 404, 'No such project');
    return c.json({ maps: store.blueprintsOf(id).map((m) => Buffer.from(m.blueprint).toString('base64')) });
  });

  api.delete('/projects/:id', (c) => {
    const user = c.var.auth.user;
    const id = Number(c.req.param('id'));
    const project = store.project(id);
    if (!project) return fail(c, 404, 'No such project');
    if (user.role !== 'admin') {
      // normal users follow the queue: they may only withdraw their own project before any of it started
      if (project.ownerId !== user.id) return fail(c, 403, 'Only admins can remove other users\' projects');
      if (store.tasksOf(id).some((t) => t.state !== 'queued' || t.attempt > 0)) return fail(c, 409, 'Building has started; ask an admin');
    }
    dispatcher.deleteProject(id);
    audit(c, 'project.deleted', `${id} ${project.name}`);
    return c.body(null, 204);
  });

  api.post('/queue/order', requireAdmin, async (c) => {
    const body = await readJson(c);
    const ids = isObject(body) && Array.isArray(body.ids) ? body.ids : null;
    if (!ids || ids.length > 10_000 || !ids.every((x) => Number.isInteger(x))) return fail(c, 400, 'Expected {ids: number[]}');
    dispatcher.reorder(ids as number[]);
    audit(c, 'queue.reordered');
    return c.body(null, 204);
  });

  api.put('/queue/dispatching', requireAdmin, async (c) => {
    const body = await readJson(c);
    if (!isObject(body) || typeof body.enabled !== 'boolean') return fail(c, 400, 'Expected {enabled: boolean}');
    dispatcher.setDispatching(body.enabled);
    audit(c, 'queue.dispatching', String(body.enabled));
    return c.body(null, 204);
  });

  api.post('/tasks/:id/retry', requireAdmin, (c) => {
    if (!dispatcher.retry(Number(c.req.param('id')))) return fail(c, 409, 'Only failed tasks can be retried');
    audit(c, 'task.retried', c.req.param('id'));
    return c.body(null, 204);
  });

  // ---- users (admin) ----

  const userView = (u: UserRecord): UserView => ({
    id: u.id, username: u.username, role: u.role, disabled: u.disabled, createdAt: u.createdAt,
    passkeys: store.passkeysOf(u.id).length, sessions: store.sessionsOf(u.id).length,
  });

  api.get('/users', requireAdmin, (c) => c.json(store.listUsers().map(userView)));

  api.post('/users', requireAdmin, async (c) => {
    const body = await readJson(c);
    if (!isObject(body)) return fail(c, 400, 'Expected {username, role}');
    const username = typeof body.username === 'string' ? body.username.trim().toLowerCase() : '';
    if (!USERNAME.test(username)) return fail(c, 400, 'Username: 3-32 characters, a-z 0-9 _ . -, starting with a letter or digit');
    if (body.role !== 'admin' && body.role !== 'user') return fail(c, 400, 'role must be admin or user');
    if (store.userByName(username)) return fail(c, 409, 'That username is taken');
    const password = generatePassword();
    const user = store.addUser({
      username, passwordHash: await hashPassword(password), role: body.role, disabled: false, webauthnId: newWebauthnId(), createdAt: Date.now(),
    });
    audit(c, 'user.created', `${username} (${body.role})`);
    return c.json({ user: userView(user), password }, 201);
  });

  api.patch('/users/:id', requireAdmin, async (c) => {
    const id = Number(c.req.param('id'));
    const body = await readJson(c);
    const target = store.userById(id);
    if (!target) return fail(c, 404, 'No such user');
    if (!isObject(body)) return fail(c, 400, 'Expected {role?, disabled?}');
    if (id === c.var.auth.user.id) return fail(c, 409, 'You cannot change your own role or status');
    const role = body.role;
    const disabled = body.disabled;
    if (role !== undefined && role !== 'admin' && role !== 'user') return fail(c, 400, 'role must be admin or user');
    if (disabled !== undefined && typeof disabled !== 'boolean') return fail(c, 400, 'disabled must be a boolean');
    const losesAdmin = target.role === 'admin' && !target.disabled && (role === 'user' || disabled === true);
    if (losesAdmin && store.countActiveAdmins() <= 1) return fail(c, 409, 'There must be at least one active admin');
    store.updateUser(id, { role: role as Role | undefined, disabled: disabled as boolean | undefined });
    // privileges changed: the user signs in again
    store.deleteSessionsOf(id);
    audit(c, 'user.updated', `${target.username}: ${JSON.stringify({ role, disabled })}`);
    return c.json(userView(store.userById(id)!));
  });

  api.post('/users/:id/reset-password', requireAdmin, async (c) => {
    const id = Number(c.req.param('id'));
    const target = store.userById(id);
    if (!target) return fail(c, 404, 'No such user');
    if (id === c.var.auth.user.id) return fail(c, 409, 'Change your own password in Account');
    const password = generatePassword();
    store.updateUser(id, { passwordHash: await hashPassword(password) });
    store.deleteSessionsOf(id);
    audit(c, 'user.password.reset', target.username);
    return c.json({ password });
  });

  api.post('/users/:id/revoke-sessions', requireAdmin, (c) => {
    const id = Number(c.req.param('id'));
    const target = store.userById(id);
    if (!target) return fail(c, 404, 'No such user');
    const n = store.deleteSessionsOf(id, id === c.var.auth.user.id ? c.var.auth.session.tokenHash : null);
    audit(c, 'user.sessions.revoked', `${target.username}: ${n}`);
    return c.body(null, 204);
  });

  api.delete('/users/:id', requireAdmin, async (c) => {
    const id = Number(c.req.param('id'));
    const target = store.userById(id);
    if (!target) return fail(c, 404, 'No such user');
    if (id === c.var.auth.user.id) return fail(c, 409, 'You cannot delete yourself');
    if (target.role === 'admin' && !target.disabled && store.countActiveAdmins() <= 1) return fail(c, 409, 'There must be at least one active admin');
    // their saved accounts go with them: agents playing as one are signed out
    const theirs = new Set(store.mcAccounts(id).map((a) => a.id));
    const playing = store.agentAccounts().filter((r) => r.accountId !== null && theirs.has(r.accountId)).map((r) => r.agentId);
    store.deleteUser(id);
    await accounts.forget(playing);
    audit(c, 'user.deleted', target.username);
    return c.body(null, 204);
  });

  api.get('/audit', requireAdmin, (c) => c.json(store.auditLog(300)));

  return api;
}

/** Passes the agent's 400, 409 and 503 through; anything else (unreachable, 5xx) is a 502. */
function agentFailure(c: Context, e: unknown) {
  const message = e instanceof Error ? e.message : String(e);
  if (e instanceof AgentHttpError && (e.status === 400 || e.status === 409 || e.status === 503)) return fail(c, e.status, message);
  return fail(c, 502, message);
}

function parseNewAgent(body: unknown): NewAgent | string {
  if (!isObject(body)) return 'Expected a JSON object';
  const { name, url, token } = body;
  if (typeof name !== 'string' || !name.trim() || name.length > 60) return 'name is required (at most 60 characters)';
  if (typeof token !== 'string' || !token.trim() || token.length > 512) return 'token is required';
  if (typeof url !== 'string') return 'url is required';
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    return 'url is not a valid URL';
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return 'url must be http or https';
  if (parsed.username || parsed.password) return 'url must not contain credentials';
  // the agent API lives under /v2 of the base URL; store the base without a trailing slash
  return { name: name.trim(), url: parsed.origin + parsed.pathname.replace(/\/+$/, ''), token: token.trim() };
}

function isSettings(body: unknown): body is AgentSettings {
  if (!isObject(body)) return false;
  const s = body as unknown as AgentSettings;
  const d = s.dropDespawnSeconds;
  return typeof s.enabled === 'boolean' && (d === undefined || (Number.isInteger(d) && d >= 10 && d <= 3600));
}

interface ParsedProject {
  name: string;
  gridW: number;
  gridH: number;
  palette: Record<string, string>;
  maps: { col: number; row: number; blueprint: Uint8Array; colors: number }[];
}

/** Validates a submitted project: every pixel a buildable color and shade, every color's block from the allowed list. */
export function parseProject(body: unknown): ParsedProject | string {
  if (!isObject(body)) return 'Expected a JSON object';
  const name = typeof body.name === 'string' ? body.name.replace(/[\u0000-\u001f\u007f]/g, '').trim() : '';
  if (!name || name.length > LIMITS.projectNameMax) return `name: 1-${LIMITS.projectNameMax} characters`;
  const { gridW, gridH } = body;
  const okSize = (v: unknown) => Number.isInteger(v) && (v as number) >= 1 && (v as number) <= LIMITS.maxGrid;
  if (!okSize(gridW) || !okSize(gridH)) return `gridW and gridH must be 1..${LIMITS.maxGrid}`;
  const w = gridW as number;
  const h = gridH as number;
  if (!Array.isArray(body.maps) || body.maps.length !== w * h) return `maps must hold ${w * h} blueprints`;
  if (!isObject(body.palette)) return 'palette must be an object';
  const palette = body.palette;
  const used = new Set<number>();
  const maps: ParsedProject['maps'] = [];
  for (let i = 0; i < body.maps.length; i++) {
    const s = body.maps[i];
    if (typeof s !== 'string' || !BASE64.test(s) || s.length % 4 !== 0) return `maps[${i}] must be base64`;
    const bytes = new Uint8Array(Buffer.from(s, 'base64'));
    if (bytes.length !== BLUEPRINT_BYTES) return `maps[${i}] must be ${BLUEPRINT_BYTES} bytes`;
    for (const b of bytes) if (!isBuildablePixel(b)) return `maps[${i}] has a pixel that cannot be built (${b})`;
    const colors = colorsUsed(bytes);
    if (colors.length > MAX_COLORS_PER_MAP) return `maps[${i}] uses ${colors.length} colors; at most ${MAX_COLORS_PER_MAP} fit one station yard`;
    colors.forEach((c) => used.add(c));
    maps.push({ col: i % w, row: Math.floor(i / w), blueprint: bytes, colors: colors.length });
  }
  const outPalette: Record<string, string> = {};
  for (const c of [...used].sort((a, b) => a - b)) {
    const item = palette[String(c)];
    const color = COLOR_BY_ID.get(c)!;
    if (typeof item !== 'string' || !item.startsWith('minecraft:') || !color.blocks.includes(item.slice('minecraft:'.length))) {
      return `palette: color ${c} (${color.name}) needs one of its blocks`;
    }
    outPalette[String(c)] = item;
  }
  return { name, gridW: w, gridH: h, palette: outPalette, maps };
}
