/** Request plumbing shared by the routes: client address, JSON bodies, errors, security headers and the CSRF check. */

import { getConnInfo } from '@hono/node-server/conninfo';
import type { Context, MiddlewareHandler } from 'hono';
import type { ApiError } from '../shared/website-api.ts';
import type { Settings } from './settings.ts';

export type Status = 400 | 401 | 403 | 404 | 409 | 413 | 415 | 429 | 502 | 503;

export function fail(c: Context, status: Status, error: string) {
  return c.json({ error } satisfies ApiError, status);
}

/** The client's address: the socket peer, or the proxy's X-Forwarded-For entry when TRUST_PROXY is set. */
export function clientIp(c: Context, settings: Settings): string {
  if (settings.trustProxy) {
    const xff = c.req.header('x-forwarded-for');
    const last = xff?.split(',').at(-1)?.trim();
    if (last) return last.slice(0, 64);
  }
  try {
    return getConnInfo(c).remote.address ?? 'unknown';
  } catch {
    return 'unknown';
  }
}

/** Parses a JSON body; undefined when it is missing, not JSON, or not sent as application/json. */
export async function readJson(c: Context): Promise<unknown> {
  const type = c.req.header('content-type') ?? '';
  if (!type.toLowerCase().startsWith('application/json')) return undefined;
  try {
    return await c.req.json();
  } catch {
    return undefined;
  }
}

export function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

/** Security headers on every response. The UI is a static bundle: no inline scripts, no framing, no third parties. */
export function securityHeaders(settings: Settings): MiddlewareHandler {
  const csp = [
    "default-src 'self'",
    "script-src 'self'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "font-src 'self'",
    "connect-src 'self'",
    "worker-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'none'",
    "form-action 'self'",
    "frame-ancestors 'none'",
  ].join('; ');
  const https = settings.origin.startsWith('https:');
  return async (c, next) => {
    await next();
    const h = c.res.headers;
    h.set('Content-Security-Policy', csp);
    h.set('X-Content-Type-Options', 'nosniff');
    h.set('X-Frame-Options', 'DENY');
    h.set('Referrer-Policy', 'no-referrer');
    h.set('Cross-Origin-Opener-Policy', 'same-origin');
    h.set('Cross-Origin-Resource-Policy', 'same-origin');
    h.set('Permissions-Policy', 'camera=(), microphone=(), geolocation=(), payment=(), usb=()');
    if (https) h.set('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
    if (c.req.path.startsWith('/api/')) h.set('Cache-Control', 'no-store');
  };
}

/**
 * CSRF: a state-changing request must come from the website's own origin (Origin header, or Sec-Fetch-Site:
 * same-origin when a browser leaves Origin out). The session cookie is also SameSite=Strict.
 */
export function sameOrigin(settings: Settings): MiddlewareHandler {
  return async (c, next) => {
    const method = c.req.method;
    if (method !== 'GET' && method !== 'HEAD' && method !== 'OPTIONS') {
      const origin = c.req.header('origin');
      const site = c.req.header('sec-fetch-site');
      const ok = origin ? origin === settings.origin : site === 'same-origin';
      if (!ok) return fail(c, 403, 'Cross-origin request refused');
    }
    await next();
  };
}
