/**
 * Accounts, sessions and passkeys.
 *
 * - Sessions: a random 256-bit token in an HttpOnly, SameSite=Strict cookie. Only its SHA-256 is stored, so a copy of
 *   the database does not hold usable sessions. Sessions end after SESSION_IDLE_MS without use or SESSION_MAX_MS after
 *   login, and all of a user's sessions end when their password, role or status changes.
 * - Passwords: scrypt (password.ts). Failed logins are throttled per username and per client address.
 * - Passkeys: WebAuthn via @simplewebauthn/server, discoverable credentials, user verification required. Challenges are
 *   single use and expire after CHALLENGE_TTL_MS.
 */

import { createHash, randomBytes } from 'node:crypto';
import {
  generateAuthenticationOptions,
  generateRegistrationOptions,
  verifyAuthenticationResponse,
  verifyRegistrationResponse,
  type AuthenticationResponseJSON,
  type PublicKeyCredentialCreationOptionsJSON,
  type PublicKeyCredentialRequestOptionsJSON,
  type RegistrationResponseJSON,
} from '@simplewebauthn/server';
import type { Settings } from '../settings.ts';
import type { SessionRecord, Store, UserRecord } from '../store.ts';
import { dummyHash, hashPassword, needsRehash, verifyPassword } from './password.ts';
import { Throttle } from './throttle.ts';

export const SESSION_IDLE_MS = 3 * 24 * 3600_000;
export const SESSION_MAX_MS = 30 * 24 * 3600_000;
const TOUCH_EVERY_MS = 60_000;
const CHALLENGE_TTL_MS = 2 * 60_000;
const MAX_PASSKEYS = 10;

export interface Authenticated {
  user: UserRecord;
  session: SessionRecord;
}

interface Challenge {
  challenge: string;
  expires: number;
  /** Registration: the user and session it belongs to. */
  userId?: number;
  sessionHash?: string;
}

export type LoginResult = { ok: true; token: string; user: UserRecord } | { ok: false; error: string; status: 401 | 429 };

export function hashToken(token: string): string {
  return createHash('sha256').update(token).digest('hex');
}

export class Auth {
  private readonly store: Store;
  private readonly settings: Settings;
  /** Failed logins per username: 5 in 15 minutes, then wait. */
  private readonly userThrottle = new Throttle(5, 15 * 60_000);
  /** Failed logins (password or passkey) per client address. */
  private readonly ipThrottle = new Throttle(20, 15 * 60_000);
  private readonly challenges = new Map<string, Challenge>();
  private readonly sweeper: NodeJS.Timeout;

  constructor(store: Store, settings: Settings) {
    this.store = store;
    this.settings = settings;
    this.sweeper = setInterval(() => this.sweep(), 60_000);
    this.sweeper.unref();
  }

  stop(): void {
    clearInterval(this.sweeper);
  }

  private sweep(): void {
    const now = Date.now();
    this.store.deleteExpiredSessions(now, SESSION_IDLE_MS);
    for (const [id, c] of this.challenges) if (c.expires <= now) this.challenges.delete(id);
    this.userThrottle.sweep();
    this.ipThrottle.sweep();
  }

  // ---- password login ----

  async login(usernameRaw: unknown, password: unknown, ip: string, userAgent: string): Promise<LoginResult> {
    const username = typeof usernameRaw === 'string' ? usernameRaw.trim().toLowerCase().slice(0, 64) : '';
    if (this.ipThrottle.blocked(ip) || (username && this.userThrottle.blocked(username))) {
      this.store.audit({ userId: null, username: username || null, event: 'login.throttled', ip });
      return { ok: false, error: 'Too many failed sign-ins. Try again later.', status: 429 };
    }
    const user = username ? this.store.userByName(username) : null;
    const pw = typeof password === 'string' ? password.slice(0, 1024) : '';
    // always run one scrypt so the response time does not tell whether the user exists
    const valid = await verifyPassword(pw, user?.passwordHash ?? (await dummyHash()));
    if (!user || !valid || user.disabled) {
      this.ipThrottle.hit(ip);
      if (username) this.userThrottle.hit(username);
      this.store.audit({ userId: user?.id ?? null, username: username || null, event: 'login.failed', detail: user?.disabled ? 'disabled' : null, ip });
      return { ok: false, error: 'Wrong username or password', status: 401 };
    }
    this.userThrottle.reset(username);
    if (needsRehash(user.passwordHash)) this.store.updateUser(user.id, { passwordHash: await hashPassword(pw) });
    this.store.audit({ userId: user.id, username: user.username, event: 'login', detail: 'password', ip });
    return { ok: true, token: this.createSession(user.id, ip, userAgent), user };
  }

  private createSession(userId: number, ip: string, userAgent: string): string {
    const token = randomBytes(32).toString('base64url');
    const now = Date.now();
    this.store.addSession({
      tokenHash: hashToken(token), userId, createdAt: now, lastSeenAt: now, expiresAt: now + SESSION_MAX_MS,
      ip, userAgent: userAgent.slice(0, 200),
    });
    return token;
  }

  /** The user behind a session token, or null when the token is unknown, expired, or the user is disabled. */
  authenticate(token: string | undefined): Authenticated | null {
    if (!token || token.length > 128) return null;
    const tokenHash = hashToken(token);
    const session = this.store.session(tokenHash);
    if (!session) return null;
    const now = Date.now();
    if (session.expiresAt <= now || session.lastSeenAt + SESSION_IDLE_MS <= now) {
      this.store.deleteSession(tokenHash);
      return null;
    }
    const user = this.store.userById(session.userId);
    if (!user || user.disabled) {
      this.store.deleteSession(tokenHash);
      return null;
    }
    if (now - session.lastSeenAt > TOUCH_EVERY_MS) {
      this.store.touchSession(tokenHash, now);
      session.lastSeenAt = now;
    }
    return { user, session };
  }

  /** True when the session still exists (used by long-lived streams to end when a session is revoked). */
  sessionAlive(tokenHash: string): boolean {
    const s = this.store.session(tokenHash);
    if (!s || s.expiresAt <= Date.now()) return false;
    const user = this.store.userById(s.userId);
    return !!user && !user.disabled;
  }

  logout(tokenHash: string): void {
    this.store.deleteSession(tokenHash);
  }

  /** Checks the user's current password (for sensitive changes), throttled like a login. */
  async confirmPassword(user: UserRecord, password: unknown, ip: string): Promise<'ok' | 'wrong' | 'throttled'> {
    if (this.userThrottle.blocked(user.username) || this.ipThrottle.blocked(ip)) return 'throttled';
    const ok = typeof password === 'string' && (await verifyPassword(password.slice(0, 1024), user.passwordHash));
    if (!ok) {
      this.userThrottle.hit(user.username);
      this.ipThrottle.hit(ip);
      this.store.audit({ userId: user.id, username: user.username, event: 'reauth.failed', ip });
      return 'wrong';
    }
    return 'ok';
  }

  // ---- passkeys ----

  private putChallenge(c: Challenge): string {
    if (this.challenges.size > 10_000) this.sweep();
    if (this.challenges.size > 10_000) throw new Error('Too many pending passkey requests');
    const id = randomBytes(16).toString('base64url');
    this.challenges.set(id, c);
    return id;
  }

  /** Takes (and removes) a challenge; null when unknown or expired. */
  private takeChallenge(id: unknown): Challenge | null {
    if (typeof id !== 'string') return null;
    const c = this.challenges.get(id);
    this.challenges.delete(id);
    return c && c.expires > Date.now() ? c : null;
  }

  async beginRegistration(user: UserRecord, sessionHash: string): Promise<{ ceremony: string; options: PublicKeyCredentialCreationOptionsJSON }> {
    const existing = this.store.passkeysOf(user.id);
    if (existing.length >= MAX_PASSKEYS) throw new UserError(`At most ${MAX_PASSKEYS} passkeys per account`);
    const options = await generateRegistrationOptions({
      rpName: this.settings.rpName,
      rpID: this.settings.rpId,
      userName: user.username,
      userID: Buffer.from(user.webauthnId, 'base64url'),
      attestationType: 'none',
      excludeCredentials: existing.map((p) => ({ id: p.id, transports: p.transports })),
      authenticatorSelection: { residentKey: 'required', userVerification: 'required' },
      timeout: CHALLENGE_TTL_MS,
    });
    const ceremony = this.putChallenge({ challenge: options.challenge, expires: Date.now() + CHALLENGE_TTL_MS, userId: user.id, sessionHash });
    return { ceremony, options };
  }

  async finishRegistration(user: UserRecord, sessionHash: string, ceremony: unknown, response: unknown, nameRaw: unknown, ip: string): Promise<void> {
    const c = this.takeChallenge(ceremony);
    if (!c || c.userId !== user.id || c.sessionHash !== sessionHash) throw new UserError('The passkey request expired. Try again.');
    let verified;
    try {
      verified = await verifyRegistrationResponse({
        response: response as RegistrationResponseJSON,
        expectedChallenge: c.challenge,
        expectedOrigin: this.settings.origin,
        expectedRPID: this.settings.rpId,
        requireUserVerification: true,
      });
    } catch (e) {
      throw new UserError(`Passkey not accepted: ${e instanceof Error ? e.message : String(e)}`);
    }
    if (!verified.verified) throw new UserError('Passkey not accepted');
    const cred = verified.registrationInfo.credential;
    if (this.store.passkey(cred.id)) throw new UserError('This passkey is already registered');
    const name = typeof nameRaw === 'string' && nameRaw.trim() ? nameRaw.trim().slice(0, 60) : 'Passkey';
    this.store.addPasskey({
      id: cred.id, userId: user.id, publicKey: cred.publicKey, counter: cred.counter, transports: cred.transports ?? [],
      name, createdAt: Date.now(), lastUsedAt: null,
    });
    this.store.audit({ userId: user.id, username: user.username, event: 'passkey.added', detail: name, ip });
  }

  async beginLogin(): Promise<{ ceremony: string; options: PublicKeyCredentialRequestOptionsJSON }> {
    const options = await generateAuthenticationOptions({ rpID: this.settings.rpId, userVerification: 'required', timeout: CHALLENGE_TTL_MS });
    return { ceremony: this.putChallenge({ challenge: options.challenge, expires: Date.now() + CHALLENGE_TTL_MS }), options };
  }

  async finishLogin(ceremony: unknown, response: unknown, ip: string, userAgent: string): Promise<LoginResult> {
    if (this.ipThrottle.blocked(ip)) return { ok: false, error: 'Too many failed sign-ins. Try again later.', status: 429 };
    const fail = (detail: string): LoginResult => {
      this.ipThrottle.hit(ip);
      this.store.audit({ userId: null, username: null, event: 'login.failed', detail: `passkey: ${detail}`, ip });
      return { ok: false, error: 'Passkey sign-in failed', status: 401 };
    };
    const c = this.takeChallenge(ceremony);
    if (!c || c.userId !== undefined) return fail('expired challenge');
    const r = response as AuthenticationResponseJSON | null;
    if (!r || typeof r.id !== 'string') return fail('bad response');
    const passkey = this.store.passkey(r.id);
    if (!passkey) return fail('unknown credential');
    const user = this.store.userById(passkey.userId);
    if (!user || user.disabled) return fail('user missing or disabled');
    // the authenticator's user handle must name the same account
    if (r.response?.userHandle && r.response.userHandle !== user.webauthnId) return fail('user handle mismatch');
    let verified;
    try {
      verified = await verifyAuthenticationResponse({
        response: r,
        expectedChallenge: c.challenge,
        expectedOrigin: this.settings.origin,
        expectedRPID: this.settings.rpId,
        credential: { id: passkey.id, publicKey: new Uint8Array(passkey.publicKey), counter: passkey.counter, transports: passkey.transports },
        requireUserVerification: true,
      });
    } catch (e) {
      return fail(e instanceof Error ? e.message : String(e));
    }
    if (!verified.verified) return fail('not verified');
    this.store.usePasskey(passkey.id, verified.authenticationInfo.newCounter, Date.now());
    this.store.audit({ userId: user.id, username: user.username, event: 'login', detail: `passkey ${passkey.name}`, ip });
    return { ok: true, token: this.createSession(user.id, ip, userAgent), user };
  }
}

/** An error whose message is safe to show the user. */
export class UserError extends Error {}

/** A fresh WebAuthn user handle. */
export function newWebauthnId(): string {
  return randomBytes(32).toString('base64url');
}
