/** Website settings, from environment variables. */

import path from 'node:path';

export interface Settings {
  /** Bind address. */
  host: string;
  port: number;
  /** Where the SQLite database lives. */
  dataDir: string;
  /** Built browser UI (output of `npm run build`). */
  webDir: string;
  /**
   * The URL users open the website at, e.g. https://maps.example.org. State-changing requests must come from it
   * (CSRF check) and passkeys are bound to its host name.
   */
  origin: string;
  /** WebAuthn relying party id: the origin's host name. */
  rpId: string;
  /** Name shown by the passkey prompt. */
  rpName: string;
  /** Mark the session cookie Secure (and use the __Host- prefix). On by default; browsers accept Secure cookies on http://localhost. */
  secureCookies: boolean;
  /** Take the client address from X-Forwarded-For (only behind a reverse proxy that sets it). */
  trustProxy: boolean;
  /** UI accent color, #rrggbb. Configured here only, never from the web UI. */
  accent: string;
  /**
   * Send saved Microsoft sign-ins to agents over plain http on another host (env AGENT_PLAIN_HTTP=1): only when the
   * network itself is private and encrypted (VPN). By default a sign-in goes only to an https or loopback agent URL
   * (an SSH tunnel ends on loopback).
   */
  allowPlainAgentLinks: boolean;
}

const root = path.resolve(import.meta.dirname, '../..');
const HEX = /^#[0-9a-fA-F]{6}$/;

export function loadSettings(env: NodeJS.ProcessEnv = process.env): Settings {
  const port = Number(env.PORT ?? 8787);
  if (!Number.isInteger(port) || port <= 0 || port > 65535) throw new Error(`Bad PORT: ${env.PORT}`);
  const origin = new URL(env.ORIGIN ?? `http://localhost:${port}`);
  if (origin.protocol !== 'http:' && origin.protocol !== 'https:') throw new Error(`Bad ORIGIN: ${env.ORIGIN}`);
  const accent = env.ACCENT_COLOR ?? '#4f6df5';
  if (!HEX.test(accent)) throw new Error(`Bad ACCENT_COLOR (expected #rrggbb): ${accent}`);
  return {
    host: env.HOST ?? '127.0.0.1',
    port,
    dataDir: path.resolve(env.DATA_DIR ?? path.join(root, 'data')),
    webDir: path.join(root, 'dist/web'),
    origin: origin.origin,
    rpId: origin.hostname,
    rpName: env.RP_NAME ?? 'MapArtist',
    secureCookies: env.INSECURE_COOKIES !== '1',
    trustProxy: env.TRUST_PROXY === '1',
    accent: accent.toLowerCase(),
    allowPlainAgentLinks: env.AGENT_PLAIN_HTTP === '1',
  };
}
