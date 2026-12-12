/**
 * Account swaps through the website (protocol/agent-api.md "Account").
 *
 * The website keeps saved sign-ins (accounts/accounts.ts) and, for a swap, hands the agent one freshly refreshed
 * Microsoft refresh token; it never returns a token to any browser. It also:
 * - remembers whose account each agent plays as, so that a member can sign their own account out again (admins can
 *   sign out any);
 * - shows the sign-in link and code of an agent-side device-code login (a swap started on the agent itself) only to
 *   the user who started it.
 *
 * Every member may swap any agent to one of their saved accounts (accounts/accounts.ts; admins: any saved account),
 * running or not: the website hands the agent a freshly refreshed Microsoft token, the agent hands the running task
 * back, signs the old account out (its auth cache cleared) and signs in from the token with ZenithProxy's own
 * MinecraftAuth; the new account carries the task on.
 */

import type { AgentView, Role } from '../../shared/website-api.ts';
import type { McAccounts } from '../accounts/accounts.ts';
import type { Store } from '../store.ts';
import type { AgentHub } from './agent-hub.ts';

const TICK_MS = 1_000;
/**
 * A swap not seen under way counts as over after this long: the agent sends its status every second, so a status this
 * old reflects the request (a quick swap, or one refused).
 */
const SWAP_GRACE_MS = 3_000;
const HEAD_TTL_MS = 30 * 60_000;
const HEAD_CACHE_MAX = 200;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export interface Viewer {
  id: number;
  role: Role;
}

/** A refusal with the HTTP status for it. */
export class AccountError extends Error {
  readonly status: 403 | 404 | 409;
  constructor(status: 403 | 404 | 409, message: string) {
    super(message);
    this.status = status;
  }
}

export class AgentAccounts {
  private readonly store: Store;
  private readonly hub: AgentHub;
  private readonly accounts: McAccounts;
  private readonly fetch: typeof fetch;
  /** Agents whose status has shown a swap under way since the last one ended. */
  private readonly swapping = new Set<number>();
  private readonly heads = new Map<string, { at: number; png: Buffer | null }>();
  private timer: NodeJS.Timeout | null = null;

  private readonly allowPlainLinks: boolean;

  constructor(store: Store, hub: AgentHub, accounts: McAccounts, opts: { allowPlainLinks?: boolean; fetch?: typeof fetch } = {}) {
    this.store = store;
    this.hub = hub;
    this.accounts = accounts;
    this.allowPlainLinks = opts.allowPlainLinks ?? false;
    const fetchFn = opts.fetch ?? fetch;
    this.fetch = fetchFn;
  }

  start(): void {
    this.timer = setInterval(() => {
      try {
        this.track();
      } catch (e) {
        console.error('Account tracking failed:', e);
      }
    }, TICK_MS);
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
  }

  /** Adds `account` to the views; the sign-in link stays only in the view of the user who started the swap. */
  decorate<T extends AgentView>(views: T[], viewer: Viewer): T[] {
    const rows = new Map(this.store.agentAccounts().map((r) => [r.agentId, r]));
    return views.map((v) => {
      const r = rows.get(v.id);
      const account = {
        ownerId: r?.ownerId ?? null, ownerName: r?.ownerName ?? null, swapBy: r?.swapBy ?? null, swapByName: r?.swapByName ?? null,
        accountId: r?.accountId ?? null,
      };
      const acc = v.status?.account;
      if (!acc?.swap?.login || account.swapBy === viewer.id) return { ...v, account };
      return { ...v, account, status: { ...v.status!, account: { ...acc, swap: { ...acc.swap, login: null } } } };
    });
  }

  /**
   * Swaps the agent to a saved account: any member, any agent, with an account of their own (admins: any account).
   * The agent gets a freshly refreshed token for it and nothing else.
   */
  async swap(viewer: Viewer, agentId: number, accountId: number): Promise<void> {
    const account = this.accounts.usable(viewer, accountId);
    this.usable(agentId);
    const url = this.hub.get(agentId)?.url ?? '';
    if (!this.allowPlainLinks && !privateLink(url)) {
      throw new AccountError(409, 'This agent\'s link is plain http to another host: a sign-in is only sent over https, to a loopback address (an SSH tunnel), or with AGENT_PLAIN_HTTP=1 on a private network');
    }
    const token = await this.accounts.tokenForAgent(account.id);
    await this.hub.accountSwap(agentId, token);
    // the swap counts as over once the agent has reported it under way and then not (or after the grace time):
    // the status cached right now may still be from before the request
    this.swapping.delete(agentId);
    this.store.setAgentAccount(agentId, { swapBy: viewer.id, swapAt: Date.now(), swapAccount: account.id });
  }

  /** Signs out every agent playing as a deleted account (best effort). */
  async forget(agentIds: number[]): Promise<void> {
    for (const id of agentIds) {
      try {
        await this.hub.accountLogout(id);
        this.swapping.delete(id);
        this.store.setAgentAccount(id, { swapBy: null, swapAt: Date.now(), swapAccount: null, accountId: null, ownerId: null });
      } catch (e) {
        console.warn(`Could not sign agent ${id} out of a deleted account: ${String(e)}`);
      }
    }
  }

  /** Signs the agent's account out: the account's owner, or an admin. */
  async logout(viewer: Viewer, agentId: number): Promise<void> {
    this.usable(agentId);
    const row = this.store.agentAccount(agentId);
    if (viewer.role !== 'admin' && (row?.ownerId == null || row.ownerId !== viewer.id)) {
      throw new AccountError(403, 'Only the account\'s owner or an admin can sign it out');
    }
    await this.hub.accountLogout(agentId);
    this.store.setAgentAccount(agentId, { swapAccount: null });
    // the swap counts as over once the agent has reported it under way and then not (or after the grace time):
    // the status cached right now may still be from before the request
    this.swapping.delete(agentId);
    this.store.setAgentAccount(agentId, { swapBy: viewer.id, swapAt: Date.now() });
  }

  /** Cancels a swap under way: the user who started it, or an admin. */
  async cancel(viewer: Viewer, agentId: number): Promise<void> {
    const v = this.hub.get(agentId);
    if (!v) throw new AccountError(404, 'No such agent');
    const row = this.store.agentAccount(agentId);
    if (viewer.role !== 'admin' && row?.swapBy !== viewer.id) throw new AccountError(403, 'Only who started the swap or an admin can cancel it');
    await this.hub.cancelAccountSwap(agentId);
  }

  private usable(agentId: number): void {
    const v = this.hub.get(agentId);
    if (!v) throw new AccountError(404, 'No such agent');
    if (v.link !== 'online' || !v.status) throw new AccountError(409, 'The agent is not reachable');
    const acc = v.status.account;
    if (!acc) throw new AccountError(409, 'This agent cannot swap accounts (update its plugin)');
    if (acc.swap) throw new AccountError(409, 'An account swap is already under way');
  }

  /** Follows the agents' account state: who owns the account once a swap is over, and changes made outside the website. */
  track(): void {
    const now = Date.now();
    const rows = new Map(this.store.agentAccounts().map((r) => [r.agentId, r]));
    for (const v of this.hub.list()) {
      const acc = v.status?.account;
      if (v.link !== 'online' || !acc) continue;
      const row = rows.get(v.id);
      if (acc.swap) {
        this.swapping.add(v.id);
        continue;
      }
      const ended = this.swapping.has(v.id) || (row?.swapBy != null && now - (row.swapAt ?? 0) > SWAP_GRACE_MS);
      if (ended) {
        this.swapping.delete(v.id);
        if (row?.swapBy != null) {
          // signed in after the swap: the account is the starter's; a logout or a failed login leaves none
          const ok = acc.signedIn && !acc.error;
          const saved = row.swapAccount === null ? null : this.store.mcAccount(row.swapAccount);
          this.store.setAgentAccount(v.id, ok
            ? { ownerId: saved?.ownerId ?? row.swapBy, accountId: saved?.id ?? null, uuid: acc.uuid, name: acc.name, swapBy: null, swapAt: null, swapAccount: null }
            : { ownerId: null, accountId: null, uuid: null, name: null, swapBy: null, swapAt: null, swapAccount: null });
        }
        continue;
      }
      if (!row) {
        if (acc.uuid) this.store.setAgentAccount(v.id, { uuid: acc.uuid, name: acc.name });
        continue;
      }
      if (!acc.signedIn && (row.ownerId !== null || row.uuid !== null)) {
        this.store.setAgentAccount(v.id, { ownerId: null, accountId: null, uuid: null, name: null });
      } else if (acc.uuid && row.uuid !== acc.uuid) {
        // first sight of the profile after a swap, or the account was changed on the agent itself
        this.store.setAgentAccount(v.id, row.uuid === null && row.ownerId !== null
          ? { uuid: acc.uuid, name: acc.name }
          : { ownerId: null, accountId: null, uuid: acc.uuid, name: acc.name });
      }
    }
  }

  /**
   * The skin (64 x 64 PNG) of a player one of the agents plays as, or of a saved account the viewer may see, for the
   * avatar (the browser crops the face). Null for any other UUID: no open proxy, and no way to learn who saved what. Fetched from Mojang's session server, cached.
   */
  async skin(uuid: string, viewer: Viewer): Promise<Buffer | null> {
    if (!UUID.test(uuid)) return null;
    const saved = this.store.mcAccountByUuid(uuid);
    const shown = this.hub.list().some((v) => v.status?.account?.uuid === uuid || v.status?.player?.uuid === uuid)
      || (saved !== null && (viewer.role === 'admin' || saved.ownerId === viewer.id));
    if (!shown) return null;
    const hit = this.heads.get(uuid);
    if (hit && Date.now() - hit.at < HEAD_TTL_MS) return hit.png;
    let png: Buffer | null = null;
    try {
      const res = await this.fetch(`https://sessionserver.mojang.com/session/minecraft/profile/${uuid.replace(/-/g, '')}`, { signal: AbortSignal.timeout(5_000) });
      if (res.ok) {
        const profile = (await res.json()) as { properties?: { name?: string; value?: string }[] };
        const textures = profile.properties?.find((p) => p.name === 'textures')?.value;
        const url = textures ? (JSON.parse(Buffer.from(textures, 'base64').toString('utf8')) as { textures?: { SKIN?: { url?: string } } }).textures?.SKIN?.url : undefined;
        if (url && /^https?:\/\/textures\.minecraft\.net\/texture\/[0-9a-f]+$/.test(url)) {
          const img = await this.fetch(url.replace(/^http:/, 'https:'), { signal: AbortSignal.timeout(5_000) });
          const bytes = img.ok ? Buffer.from(await img.arrayBuffer()) : null;
          if (bytes && bytes.length < 64 * 1024 && bytes.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) png = bytes;
        }
      }
    } catch {
      // no skin: the avatar falls back to the default
    }
    if (this.heads.size >= HEAD_CACHE_MAX) this.heads.delete(this.heads.keys().next().value!);
    this.heads.set(uuid, { at: Date.now(), png });
    return png;
  }
}

/** An agent URL a sign-in may travel over: https, or plain http to this machine (loopback, e.g. an SSH tunnel). */
export function privateLink(url: string): boolean {
  try {
    const u = new URL(url);
    if (u.protocol === 'https:') return true;
    const h = u.hostname.replace(/^\[|\]$/g, '');
    return u.protocol === 'http:' && (h === 'localhost' || h === '::1' || /^127\.\d+\.\d+\.\d+$/.test(h));
  } catch {
    return false;
  }
}
