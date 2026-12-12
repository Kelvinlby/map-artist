/**
 * Saved Microsoft sign-ins ("Minecraft accounts"): each member adds, deletes and uses their own; admins manage all.
 *
 * - Adding runs a Microsoft device code (accounts/microsoft.ts, the same application ZenithProxy signs in with): the
 *   member signs in on Microsoft's site, the website keeps the refresh token sealed (accounts/vault.ts) and reads the
 *   profile to show the player.
 * - The sign-in is kept alive: refreshed every few days (Microsoft drops refresh tokens unused for about 90 days).
 * - Using one on an agent hands the agent a freshly refreshed token (agents/agent-accounts.ts); the agent's
 *   ZenithProxy signs in from it and clears it again when the account is swapped out.
 * - No route returns a token, to anyone: views carry the player, owner, dates and errors only.
 */

import { randomBytes } from 'node:crypto';
import type { McAccountView, McLoginView, Role } from '../../shared/website-api.ts';
import type { McAccountRecord, Store } from '../store.ts';
import { AuthError, type DeviceCode, type MicrosoftApi } from './microsoft.ts';
import type { Vault } from './vault.ts';

const REFRESH_EVERY_MS = 3 * 24 * 3600_000;
const REFRESH_CHECK_MS = 3600_000;
/** Finished sign-ins stay readable this long, for the page that waits on them. */
const LOGIN_KEEP_MS = 10 * 60_000;
const MAX_LOGINS = 50;

export interface Viewer {
  id: number;
  role: Role;
}

export class AccountsError extends Error {
  readonly status: 400 | 403 | 404 | 409 | 429 | 502;
  constructor(status: 400 | 403 | 404 | 409 | 429 | 502, message: string) {
    super(message);
    this.status = status;
  }
}

interface Login {
  id: string;
  userId: number;
  device: DeviceCode;
  state: 'waiting' | 'done' | 'failed';
  error: string | null;
  accountId: number | null;
  finishedAt: number | null;
  timer: NodeJS.Timeout | null;
}

const aad = (uuid: string) => `mc:${uuid}:refresh`;

export class McAccounts {
  private readonly store: Store;
  private readonly vault: Vault;
  private readonly ms: MicrosoftApi;
  private readonly logins = new Map<string, Login>();
  /** One refresh at a time per account: Microsoft rotates the refresh token on every use. */
  private readonly refreshing = new Map<number, Promise<string>>();
  private timer: NodeJS.Timeout | null = null;
  /** Agent names for the views; set by the server. */
  agentName: (id: number) => string | null = () => null;

  constructor(store: Store, vault: Vault, ms: MicrosoftApi) {
    this.store = store;
    this.vault = vault;
    this.ms = ms;
  }

  start(): void {
    this.timer = setInterval(() => void this.refreshDue(), REFRESH_CHECK_MS);
    void this.refreshDue();
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    for (const l of this.logins.values()) if (l.timer) clearTimeout(l.timer);
    this.logins.clear();
  }

  // ---- views ----

  /** The viewer's accounts; admins see everyone's. */
  list(viewer: Viewer): McAccountView[] {
    const rows = viewer.role === 'admin' ? this.store.mcAccounts() : this.store.mcAccounts(viewer.id);
    return rows.map((a) => this.view(a));
  }

  private view(a: McAccountRecord): McAccountView {
    const agents = this.store.agentAccounts().filter((r) => r.accountId === a.id)
      .map((r) => ({ id: r.agentId, name: this.agentName(r.agentId) ?? `agent ${r.agentId}` }));
    return {
      id: a.id, uuid: a.uuid, name: a.name, ownerId: a.ownerId, ownerName: a.ownerName, addedAt: a.addedAt,
      refreshedAt: a.refreshedAt, error: a.error, agents,
    };
  }

  /** The account, if the viewer may use or manage it (its owner, or an admin). */
  usable(viewer: Viewer, id: number): McAccountRecord {
    const a = this.store.mcAccount(id);
    if (!a || (viewer.role !== 'admin' && a.ownerId !== viewer.id)) throw new AccountsError(404, 'No such account');
    return a;
  }

  // ---- adding (device code) ----

  async beginLogin(viewer: Viewer): Promise<McLoginView> {
    this.prune();
    for (const l of this.logins.values()) if (l.userId === viewer.id && l.state === 'waiting') this.endLogin(l, 'failed', 'Replaced by a new sign-in');
    if ([...this.logins.values()].filter((l) => l.state === 'waiting').length >= MAX_LOGINS) throw new AccountsError(429, 'Too many sign-ins under way; try again shortly');
    let device: DeviceCode;
    try {
      device = await this.ms.deviceCode();
    } catch (e) {
      throw new AccountsError(502, e instanceof AuthError ? e.message : 'Microsoft could not be reached');
    }
    const login: Login = { id: randomBytes(16).toString('hex'), userId: viewer.id, device, state: 'waiting', error: null, accountId: null, finishedAt: null, timer: null };
    this.logins.set(login.id, login);
    this.schedule(login, device.interval);
    return this.loginView(login, viewer);
  }

  /** A sign-in of the viewer's, or null. */
  login(viewer: Viewer, id: string): McLoginView | null {
    const l = this.logins.get(id);
    return l && l.userId === viewer.id ? this.loginView(l, viewer) : null;
  }

  cancelLogin(viewer: Viewer, id: string): boolean {
    const l = this.logins.get(id);
    if (!l || l.userId !== viewer.id) return false;
    if (l.state === 'waiting') this.endLogin(l, 'failed', 'Cancelled');
    return true;
  }

  private loginView(l: Login, viewer: Viewer): McLoginView {
    const a = l.accountId === null ? null : this.store.mcAccount(l.accountId);
    return {
      id: l.id, state: l.state, userCode: l.device.userCode, verificationUri: l.device.verificationUri,
      url: `${l.device.verificationUri}?otc=${encodeURIComponent(l.device.userCode)}`, expiresAt: l.device.expiresAt,
      error: l.error, account: a && (viewer.role === 'admin' || a.ownerId === viewer.id) ? this.view(a) : null,
    };
  }

  private schedule(l: Login, seconds: number): void {
    l.timer = setTimeout(() => void this.poll(l, seconds), seconds * 1000);
    l.timer.unref?.();
  }

  private async poll(l: Login, interval: number): Promise<void> {
    l.timer = null;
    if (l.state !== 'waiting') return;
    if (Date.now() > l.device.expiresAt) return this.endLogin(l, 'failed', 'The code expired before the sign-in finished');
    try {
      const r = await this.ms.pollDeviceCode(l.device.deviceCode);
      if (l.state !== 'waiting') return;
      if (r === 'pending') return this.schedule(l, interval);
      if (r === 'slow_down') return this.schedule(l, interval + 5);
      const profile = await this.ms.profile(r.accessToken);
      l.accountId = this.save(l.userId, profile.uuid, profile.name, r.refreshToken);
      this.endLogin(l, 'done', null);
    } catch (e) {
      if (l.state !== 'waiting') return;
      if (e instanceof AuthError || e instanceof AccountsError) this.endLogin(l, 'failed', e.message);
      else this.schedule(l, interval); // network trouble: keep polling until the code expires
    }
  }

  /** Stores a sign-in: a new account, or a new token for one the user already has. */
  private save(userId: number, uuid: string, name: string, refreshToken: string): number {
    const now = Date.now();
    const sealed = this.vault.seal(refreshToken, aad(uuid));
    const existing = this.store.mcAccountByUuid(uuid);
    if (existing) {
      if (existing.ownerId !== userId) throw new AccountsError(409, 'This Minecraft account is already saved by another member');
      this.store.updateMcAccount(existing.id, { name, refreshToken: sealed, refreshedAt: now, error: null });
      return existing.id;
    }
    return this.store.addMcAccount({ ownerId: userId, uuid, name, refreshToken: sealed, addedAt: now, refreshedAt: now, error: null });
  }

  private endLogin(l: Login, state: 'done' | 'failed', error: string | null): void {
    if (l.timer) clearTimeout(l.timer);
    l.timer = null;
    l.state = state;
    l.error = error;
    l.finishedAt = Date.now();
  }

  private prune(): void {
    const now = Date.now();
    for (const [id, l] of this.logins) if (l.finishedAt !== null && now - l.finishedAt > LOGIN_KEEP_MS) this.logins.delete(id);
  }

  // ---- tokens ----

  /**
   * A freshly refreshed refresh token for an agent the account is being used on: proves the sign-in still works and
   * gives the agent a token of its own. Throws AccountsError 409 when the sign-in is no longer valid.
   */
  async tokenForAgent(id: number): Promise<string> {
    return this.refresh(id);
  }

  private refresh(id: number): Promise<string> {
    const running = this.refreshing.get(id);
    if (running) return running;
    const p = (async () => {
      const a = this.store.mcAccount(id);
      if (!a) throw new AccountsError(404, 'No such account');
      let token: string;
      try {
        token = this.vault.open(a.refreshToken, aad(a.uuid));
      } catch {
        this.store.updateMcAccount(id, { error: 'The saved sign-in cannot be read (account key changed?): add the account again' });
        throw new AccountsError(409, 'The saved sign-in cannot be read: add the account again');
      }
      try {
        const t = await this.ms.refresh(token);
        const profile = await this.ms.profile(t.accessToken);
        if (profile.uuid !== a.uuid) throw new AuthError('The sign-in now belongs to another Minecraft profile: add the account again', true);
        this.store.updateMcAccount(id, { name: profile.name, refreshToken: this.vault.seal(t.refreshToken, aad(a.uuid)), refreshedAt: Date.now(), error: null });
        return t.refreshToken;
      } catch (e) {
        if (e instanceof AuthError) {
          this.store.updateMcAccount(id, { error: e.revoked ? 'The Microsoft sign-in expired or was revoked: add the account again' : e.message });
          throw new AccountsError(409, e.message);
        }
        throw new AccountsError(502, 'Microsoft could not be reached; try again');
      }
    })();
    this.refreshing.set(id, p);
    p.finally(() => this.refreshing.delete(id)).catch(() => {});
    return p;
  }

  /** Keeps every saved sign-in alive and its player name current. */
  async refreshDue(): Promise<void> {
    const now = Date.now();
    for (const a of this.store.mcAccounts()) {
      if (now - a.refreshedAt < REFRESH_EVERY_MS || a.error?.includes('add the account again')) continue;
      try {
        await this.refresh(a.id);
      } catch {
        // recorded on the account
      }
    }
  }

  // ---- deleting ----

  /** Deletes the account (owner or admin). Agents playing as it are returned so the caller signs them out. */
  remove(viewer: Viewer, id: number): number[] {
    this.usable(viewer, id);
    const agents = this.store.agentAccounts().filter((r) => r.accountId === id).map((r) => r.agentId);
    this.store.deleteMcAccount(id);
    return agents;
  }
}
