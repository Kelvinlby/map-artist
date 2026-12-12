/**
 * Microsoft sign-in for Minecraft Java accounts, with the same application ZenithProxy's device-code login uses
 * (MinecraftAuth's default Java application: client 00000000402b5328 on login.live.com, scope MBI_SSL). So a refresh
 * token from here is exactly what the agent's ZenithProxy signs in from (`JavaAuthManager...login(refreshToken)`).
 *
 * The website only runs the device code, keeps the refresh token alive and reads the profile (Xbox Live -> XSTS ->
 * Minecraft services) to show which player it is and that the sign-in still works.
 */

const CLIENT_ID = '00000000402b5328';
const SCOPE = 'service::user.auth.xboxlive.com::MBI_SSL';
const LIVE = 'https://login.live.com';
const XBL = 'https://user.auth.xboxlive.com/user/authenticate';
const XSTS = 'https://xsts.auth.xboxlive.com/xsts/authorize';
const MC = 'https://api.minecraftservices.com';
const TIMEOUT_MS = 15_000;

export interface DeviceCode {
  deviceCode: string;
  userCode: string;
  verificationUri: string;
  /** Seconds between polls. */
  interval: number;
  /** Epoch millis. */
  expiresAt: number;
}

export interface MsaTokens {
  accessToken: string;
  refreshToken: string;
}

export interface Profile {
  uuid: string;
  name: string;
}

/** A failure the user should see. `revoked`: the sign-in is no longer valid; the account has to be added again. */
export class AuthError extends Error {
  readonly revoked: boolean;
  constructor(message: string, revoked = false) {
    super(message);
    this.revoked = revoked;
  }
}

/** What the account manager needs from Microsoft; tests pass a fake. */
export interface MicrosoftApi {
  deviceCode(): Promise<DeviceCode>;
  pollDeviceCode(deviceCode: string): Promise<MsaTokens | 'pending' | 'slow_down'>;
  refresh(refreshToken: string): Promise<MsaTokens>;
  profile(msaAccessToken: string): Promise<Profile>;
}

export class Microsoft implements MicrosoftApi {
  private readonly fetch: typeof fetch;

  constructor(fetchFn: typeof fetch = fetch) {
    this.fetch = fetchFn;
  }

  async deviceCode(): Promise<DeviceCode> {
    const r = await this.form(`${LIVE}/oauth20_connect.srf`, { client_id: CLIENT_ID, scope: SCOPE, response_type: 'device_code' });
    if (!r.ok) throw new AuthError(`Microsoft refused the sign-in request (${errorOf(r.body)})`);
    return {
      deviceCode: str(r.body.device_code),
      userCode: str(r.body.user_code),
      verificationUri: str(r.body.verification_uri) || 'https://www.microsoft.com/link',
      interval: Math.max(1, Number(r.body.interval) || 5),
      expiresAt: Date.now() + (Number(r.body.expires_in) || 900) * 1000,
    };
  }

  async pollDeviceCode(deviceCode: string): Promise<MsaTokens | 'pending' | 'slow_down'> {
    const r = await this.form(`${LIVE}/oauth20_token.srf`, {
      client_id: CLIENT_ID, device_code: deviceCode, grant_type: 'urn:ietf:params:oauth:grant-type:device_code',
    });
    if (r.ok) return tokens(r.body);
    const err = str(r.body.error);
    if (err === 'authorization_pending') return 'pending';
    if (err === 'slow_down') return 'slow_down';
    if (err === 'expired_token') throw new AuthError('The code expired before the sign-in finished');
    if (err === 'access_denied' || err === 'authorization_declined') throw new AuthError('The sign-in was declined');
    throw new AuthError(`Microsoft sign-in failed (${errorOf(r.body)})`);
  }

  async refresh(refreshToken: string): Promise<MsaTokens> {
    const r = await this.form(`${LIVE}/oauth20_token.srf`, {
      client_id: CLIENT_ID, scope: SCOPE, grant_type: 'refresh_token', refresh_token: refreshToken,
    });
    if (r.ok) return tokens(r.body);
    const err = str(r.body.error);
    throw new AuthError(`Microsoft refresh failed (${errorOf(r.body)})`, err === 'invalid_grant' || err === 'unauthorized_client');
  }

  /** Xbox Live -> XSTS -> Minecraft services -> the profile. */
  async profile(msaAccessToken: string): Promise<Profile> {
    const xbl = await this.json(XBL, {
      Properties: { AuthMethod: 'RPS', SiteName: 'user.auth.xboxlive.com', RpsTicket: msaAccessToken },
      RelyingParty: 'http://auth.xboxlive.com',
      TokenType: 'JWT',
    }, { 'x-xbl-contract-version': '1' });
    if (!xbl.ok) throw new AuthError(`Xbox Live sign-in failed (HTTP ${xbl.status})`);
    const xsts = await this.json(XSTS, {
      Properties: { SandboxId: 'RETAIL', UserTokens: [str(xbl.body.Token)] },
      RelyingParty: 'rp://api.minecraftservices.com/',
      TokenType: 'JWT',
    }, { 'x-xbl-contract-version': '1' });
    if (!xsts.ok) throw new AuthError(xstsError(xsts.body, xsts.status));
    const uhs = str((xsts.body.DisplayClaims as { xui?: { uhs?: string }[] } | undefined)?.xui?.[0]?.uhs);
    const mc = await this.json(`${MC}/authentication/login_with_xbox`, { identityToken: `XBL3.0 x=${uhs};${str(xsts.body.Token)}` });
    if (!mc.ok) throw new AuthError(`Minecraft services refused the Xbox sign-in (HTTP ${mc.status})`);
    const res = await this.fetch(`${MC}/minecraft/profile`, {
      headers: { Authorization: `Bearer ${str(mc.body.access_token)}` }, signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    if (res.status === 404) throw new AuthError('This Microsoft account does not own Minecraft Java Edition');
    if (!res.ok) throw new AuthError(`Could not read the Minecraft profile (HTTP ${res.status})`);
    const p = (await res.json()) as { id?: string; name?: string };
    if (!p.id || !p.name) throw new AuthError('This account has no Minecraft profile yet (choose a player name first)');
    return { uuid: dashed(p.id), name: p.name };
  }

  private async form(url: string, fields: Record<string, string>) {
    const res = await this.fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
      body: new URLSearchParams(fields).toString(),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    return { ok: res.ok, status: res.status, body: await body(res) };
  }

  private async json(url: string, payload: unknown, headers: Record<string, string> = {}) {
    const res = await this.fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json', ...headers },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    return { ok: res.ok, status: res.status, body: await body(res) };
  }
}

/** 32 hex digits -> the dashed UUID form. */
export function dashed(id: string): string {
  const h = id.replace(/-/g, '').toLowerCase();
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

function tokens(b: Record<string, unknown>): MsaTokens {
  const accessToken = str(b.access_token);
  const refreshToken = str(b.refresh_token);
  if (!accessToken || !refreshToken) throw new AuthError('Microsoft sent no refresh token');
  return { accessToken, refreshToken };
}

async function body(res: Response): Promise<Record<string, unknown>> {
  try {
    const v = (await res.json()) as unknown;
    return typeof v === 'object' && v !== null ? (v as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : '';
}

/** Only the error code: descriptions can echo request data. */
function errorOf(b: Record<string, unknown>): string {
  return str(b.error) || 'unknown error';
}

function xstsError(b: Record<string, unknown>, status: number): string {
  switch (Number(b.XErr)) {
    case 2148916233: return 'This Microsoft account has no Xbox profile: sign in once at minecraft.net';
    case 2148916235: return 'Xbox Live is not available in this account\'s country';
    case 2148916236:
    case 2148916237: return 'This account needs adult verification on xbox.com';
    case 2148916238: return 'This is a child account: an adult has to add it to a Microsoft family';
    default: return `Xbox sign-in for Minecraft failed (HTTP ${status})`;
  }
}
