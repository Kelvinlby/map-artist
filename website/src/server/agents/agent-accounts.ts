/**
 * Account swaps through the website (protocol/agent-api.md "Account").
 *
 * The Minecraft account lives in the agent's ZenithProxy: the agent signs it in with ZenithProxy's own Microsoft
 * device-code login and keeps the tokens in its auth cache. The website never sees a token. It only:
 * - starts a swap or a logout on the agent, for the user who asks;
 * - shows that user (and nobody else, admins included) the sign-in link and code the agent reports while it waits;
 * - remembers whose account each agent plays as, so that a member can sign their own account out again (admins can
 *   sign out any).
 *
 * Every member may swap any agent to their own account, running or not: the agent hands the running task back first
 * and the new account carries it on.
 */

import type { AgentView, Role } from '../../shared/website-api.ts';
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
  private readonly fetch: typeof fetch;
  /** Agents whose status has shown a swap under way since the last one ended. */
  private readonly swapping = new Set<number>();
  private readonly heads = new Map<string, { at: number; png: Buffer | null }>();
  private timer: NodeJS.Timeout | null = null;

  constructor(store: Store, hub: AgentHub, fetchFn: typeof fetch = fetch) {
    this.store = store;
    this.hub = hub;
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
      const account = { ownerId: r?.ownerId ?? null, ownerName: r?.ownerName ?? null, swapBy: r?.swapBy ?? null, swapByName: r?.swapByName ?? null };
      const acc = v.status?.account;
      if (!acc?.swap?.login || account.swapBy === viewer.id) return { ...v, account };
      return { ...v, account, status: { ...v.status!, account: { ...acc, swap: { ...acc.swap, login: null } } } };
    });
  }

  /** Starts a swap to the viewer's account: any member, any agent. */
  async swap(viewer: Viewer, agentId: number): Promise<void> {
    this.usable(agentId);
    await this.hub.accountSwap(agentId);
    // the swap counts as over once the agent has reported it under way and then not (or after the grace time):
    // the status cached right now may still be from before the request
    this.swapping.delete(agentId);
    this.store.setAgentAccount(agentId, { swapBy: viewer.id, swapAt: Date.now() });
  }

  /** Signs the agent's account out: the account's owner, or an admin. */
  async logout(viewer: Viewer, agentId: number): Promise<void> {
    this.usable(agentId);
    const row = this.store.agentAccount(agentId);
    if (viewer.role !== 'admin' && (row?.ownerId == null || row.ownerId !== viewer.id)) {
      throw new AccountError(403, 'Only the account\'s owner or an admin can sign it out');
    }
    await this.hub.accountLogout(agentId);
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
          this.store.setAgentAccount(v.id, ok
            ? { ownerId: row.swapBy, uuid: acc.uuid, name: acc.name, swapBy: null, swapAt: null }
            : { ownerId: null, uuid: null, name: null, swapBy: null, swapAt: null });
        }
        continue;
      }
      if (!row) {
        if (acc.uuid) this.store.setAgentAccount(v.id, { uuid: acc.uuid, name: acc.name });
        continue;
      }
      if (!acc.signedIn && (row.ownerId !== null || row.uuid !== null)) {
        this.store.setAgentAccount(v.id, { ownerId: null, uuid: null, name: null });
      } else if (acc.uuid && row.uuid !== acc.uuid) {
        // first sight of the profile after a swap, or the account was changed on the agent itself
        this.store.setAgentAccount(v.id, row.uuid === null && row.ownerId !== null
          ? { uuid: acc.uuid, name: acc.name }
          : { ownerId: null, uuid: acc.uuid, name: acc.name });
      }
    }
  }

  /**
   * The skin (64 x 64 PNG) of a player one of the agents plays as, for the avatar (the browser crops the face).
   * Null for any other UUID, so this is no open proxy. Fetched from Mojang's session server, cached.
   */
  async skin(uuid: string): Promise<Buffer | null> {
    if (!UUID.test(uuid)) return null;
    const shown = this.hub.list().some((v) => v.status?.account?.uuid === uuid || v.status?.player?.uuid === uuid);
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
