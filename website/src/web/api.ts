/** Browser-side client for the website API. Sends JSON with the session cookie; the server checks the Origin. */

import type { PublicKeyCredentialCreationOptionsJSON, PublicKeyCredentialRequestOptionsJSON } from '@simplewebauthn/browser';
import type { AgentSettings } from '../shared/agent-protocol.ts';
import type {
  AgentView,
  ApiError,
  AuditEntry,
  McAccountView,
  McLoginView,
  Me,
  NewAgent,
  NewProject,
  PasskeyView,
  QueueView,
  Role,
  SessionView,
  UserView,
} from '../shared/website-api.ts';

export class HttpError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

/** Called when a request finds the session gone, so the app can show the sign-in page. */
let onSignedOut: () => void = () => {};
export function setSignedOutHandler(f: () => void): void {
  onSignedOut = f;
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch(`/api${path}`, {
    method,
    credentials: 'same-origin',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (res.status === 204 || res.status === 201 && res.headers.get('content-length') === '0') return undefined as T;
  const text = await res.text();
  const data = text ? (JSON.parse(text) as T | ApiError) : undefined;
  if (!res.ok) {
    if (res.status === 401 && path !== '/auth/login' && !path.startsWith('/auth/passkey')) onSignedOut();
    throw new HttpError(res.status, (data as ApiError | undefined)?.error ?? `HTTP ${res.status}`);
  }
  return data as T;
}

type Ceremony<O> = { ceremony: string; options: O };

export const api = {
  me: () => call<Me>('GET', '/auth/me'),
  login: (username: string, password: string) => call<Me>('POST', '/auth/login', { username, password }),
  passkeyLoginOptions: () => call<Ceremony<PublicKeyCredentialRequestOptionsJSON>>('POST', '/auth/passkey/options', {}),
  passkeyLogin: (ceremony: string, response: unknown) => call<Me>('POST', '/auth/passkey/verify', { ceremony, response }),
  logout: () => call<void>('POST', '/auth/logout', {}),

  changePassword: (current: string, next: string) => call<void>('POST', '/account/password', { current, next }),
  passkeys: () => call<PasskeyView[]>('GET', '/account/passkeys'),
  passkeyOptions: (password: string) => call<Ceremony<PublicKeyCredentialCreationOptionsJSON>>('POST', '/account/passkeys/options', { password }),
  addPasskey: (ceremony: string, response: unknown, name: string) => call<void>('POST', '/account/passkeys', { ceremony, response, name }),
  removePasskey: (id: string, password: string) => call<void>('DELETE', `/account/passkeys/${encodeURIComponent(id)}`, { password }),
  sessions: () => call<SessionView[]>('GET', '/account/sessions'),
  revokeSession: (id: string) => call<void>('DELETE', `/account/sessions/${encodeURIComponent(id)}`),

  agents: () => call<AgentView[]>('GET', '/agents'),
  addAgent: (agent: NewAgent) => call<AgentView>('POST', '/agents', agent),
  removeAgent: (id: number) => call<void>('DELETE', `/agents/${id}`),
  putSettings: (id: number, settings: AgentSettings) => call<AgentSettings>('PUT', `/agents/${id}/settings`, settings),
  cancelTask: (id: number) => call<void>('DELETE', `/agents/${id}/task`),
  releaseControl: (id: number) => call<void>('POST', `/agents/${id}/task/release-control`),
  swapAccount: (id: number, accountId: number) => call<void>('POST', `/agents/${id}/account/swap`, { accountId }),
  mcAccounts: () => call<McAccountView[]>('GET', '/mc-accounts'),
  beginMcLogin: () => call<McLoginView>('POST', '/mc-accounts/login', {}),
  mcLogin: (id: string) => call<McLoginView>('GET', `/mc-accounts/login/${encodeURIComponent(id)}`),
  cancelMcLogin: (id: string) => call<void>('DELETE', `/mc-accounts/login/${encodeURIComponent(id)}`),
  deleteMcAccount: (id: number) => call<void>('DELETE', `/mc-accounts/${id}`),
  cancelAccountSwap: (id: number) => call<void>('DELETE', `/agents/${id}/account/swap`),
  logoutAccount: (id: number) => call<void>('POST', `/agents/${id}/account/logout`, {}),

  queue: () => call<QueueView>('GET', '/queue'),
  addProject: (p: NewProject) => call<{ id: number }>('POST', '/projects', p),
  blueprints: (id: number) => call<{ maps: string[] }>('GET', `/projects/${id}/blueprints`),
  deleteProject: (id: number) => call<void>('DELETE', `/projects/${id}`),
  reorder: (ids: number[]) => call<void>('POST', '/queue/order', { ids }),
  setDispatching: (enabled: boolean) => call<void>('PUT', '/queue/dispatching', { enabled }),
  retryTask: (id: number) => call<void>('POST', `/tasks/${id}/retry`),

  users: () => call<UserView[]>('GET', '/users'),
  addUser: (username: string, role: Role) => call<{ user: UserView; password: string }>('POST', '/users', { username, role }),
  updateUser: (id: number, change: { role?: Role; disabled?: boolean }) => call<UserView>('PATCH', `/users/${id}`, change),
  resetPassword: (id: number) => call<{ password: string }>('POST', `/users/${id}/reset-password`, {}),
  revokeSessions: (id: number) => call<void>('POST', `/users/${id}/revoke-sessions`, {}),
  deleteUser: (id: number) => call<void>('DELETE', `/users/${id}`),
  audit: () => call<AuditEntry[]>('GET', '/audit'),
};

export function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

/** Decodes base64 to bytes. */
export function fromBase64(s: string): Uint8Array {
  const bin = atob(s);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function toBase64(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(bin);
}
