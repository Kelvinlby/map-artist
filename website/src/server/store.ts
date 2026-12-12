/**
 * Persistent website state in one SQLite file (node:sqlite, no native dependency).
 * Every write is a single statement or transaction, so the file is always consistent.
 * Schema changes go in MIGRATIONS; never edit a migration that has shipped.
 */

import { chmodSync, existsSync, mkdirSync } from 'node:fs';
import path from 'node:path';
import { DatabaseSync, type SQLInputValue } from 'node:sqlite';
import type { Role, TaskState } from '../shared/website-api.ts';

export interface AgentRecord {
  id: number;
  name: string;
  url: string;
  token: string;
}

export interface UserRecord {
  id: number;
  username: string;
  passwordHash: string;
  role: Role;
  disabled: boolean;
  webauthnId: string;
  createdAt: number;
}

export interface SessionRecord {
  tokenHash: string;
  userId: number;
  createdAt: number;
  lastSeenAt: number;
  expiresAt: number;
  ip: string;
  userAgent: string;
}

export interface PasskeyRecord {
  id: string;
  userId: number;
  publicKey: Uint8Array;
  counter: number;
  transports: string[];
  name: string;
  createdAt: number;
  lastUsedAt: number | null;
}

export interface ProjectRecord {
  id: number;
  ownerId: number | null;
  ownerName: string;
  name: string;
  gridW: number;
  gridH: number;
  /** Color id -> item id (with minecraft: prefix). */
  palette: Record<string, string>;
  position: number;
  createdAt: number;
}

export interface TaskRecord {
  id: number;
  projectId: number;
  idx: number;
  col: number;
  row: number;
  state: TaskState;
  agentId: number | null;
  attempt: number;
  /** The taskId sent to the agent for the current attempt. */
  agentTaskId: string | null;
  startedAt: number | null;
  finishedAt: number | null;
  error: string | null;
  mapId: number | null;
  colors: number;
}

/**
 * A Microsoft sign-in a user saved. `refreshToken` is sealed by the Vault: never plain text here, never sent to a
 * browser; only accounts/accounts.ts opens it.
 */
export interface McAccountRecord {
  id: number;
  ownerId: number;
  ownerName: string;
  uuid: string;
  name: string;
  refreshToken: string;
  addedAt: number;
  refreshedAt: number;
  error: string | null;
}

/** Who the account on an agent belongs to (account swaps through the website), and a swap a user started. */
export interface AgentAccountRecord {
  agentId: number;
  /** The user whose account the agent plays as; null when unknown (the agent's own account, or its owner was deleted). */
  ownerId: number | null;
  ownerName: string | null;
  uuid: string | null;
  name: string | null;
  /** The user who started the swap under way, or null. Only they see the sign-in link. */
  swapBy: number | null;
  swapByName: string | null;
  swapAt: number | null;
  /** The saved account the agent plays as, or null (signed in some other way). */
  accountId: number | null;
  /** The saved account the swap under way signs in, or null. */
  swapAccount: number | null;
}

const MIGRATIONS: string[] = [
  `CREATE TABLE agents (
     id INTEGER PRIMARY KEY,
     name TEXT NOT NULL,
     url TEXT NOT NULL UNIQUE,
     token TEXT NOT NULL,
     created_at TEXT NOT NULL DEFAULT (datetime('now'))
   )`,
  `CREATE TABLE users (
     id INTEGER PRIMARY KEY,
     username TEXT NOT NULL UNIQUE,
     password_hash TEXT NOT NULL,
     role TEXT NOT NULL CHECK (role IN ('admin', 'user')),
     disabled INTEGER NOT NULL DEFAULT 0,
     webauthn_id TEXT NOT NULL UNIQUE,
     created_at INTEGER NOT NULL
   );
   CREATE TABLE sessions (
     token_hash TEXT PRIMARY KEY,
     user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
     created_at INTEGER NOT NULL,
     last_seen_at INTEGER NOT NULL,
     expires_at INTEGER NOT NULL,
     ip TEXT NOT NULL,
     user_agent TEXT NOT NULL
   );
   CREATE INDEX sessions_user ON sessions(user_id);
   CREATE TABLE passkeys (
     id TEXT PRIMARY KEY,
     user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
     public_key BLOB NOT NULL,
     counter INTEGER NOT NULL,
     transports TEXT NOT NULL,
     name TEXT NOT NULL,
     created_at INTEGER NOT NULL,
     last_used_at INTEGER
   );
   CREATE INDEX passkeys_user ON passkeys(user_id);
   CREATE TABLE audit_log (
     id INTEGER PRIMARY KEY,
     at INTEGER NOT NULL,
     user_id INTEGER,
     username TEXT,
     event TEXT NOT NULL,
     detail TEXT,
     ip TEXT
   );`,
  `ALTER TABLE agents ADD COLUMN cell_a INTEGER;
   ALTER TABLE agents ADD COLUMN cell_b INTEGER;
   ALTER TABLE agents ADD COLUMN ground_y INTEGER;
   ALTER TABLE agents ADD COLUMN xp_bath INTEGER NOT NULL DEFAULT 0;
   CREATE TABLE projects (
     id INTEGER PRIMARY KEY,
     owner_id INTEGER REFERENCES users(id) ON DELETE SET NULL,
     owner_name TEXT NOT NULL,
     name TEXT NOT NULL,
     grid_w INTEGER NOT NULL,
     grid_h INTEGER NOT NULL,
     palette TEXT NOT NULL,
     position INTEGER NOT NULL,
     created_at INTEGER NOT NULL
   );
   CREATE TABLE tasks (
     id INTEGER PRIMARY KEY,
     project_id INTEGER NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
     idx INTEGER NOT NULL,
     col INTEGER NOT NULL,
     row INTEGER NOT NULL,
     blueprint BLOB NOT NULL,
     state TEXT NOT NULL CHECK (state IN ('queued', 'running', 'done', 'failed')),
     agent_id INTEGER,
     attempt INTEGER NOT NULL DEFAULT 0,
     agent_task_id TEXT,
     started_at INTEGER,
     finished_at INTEGER,
     error TEXT,
     map_id INTEGER,
     colors INTEGER NOT NULL,
     UNIQUE (project_id, idx)
   );
   CREATE INDEX tasks_state ON tasks(state);
   CREATE TABLE kv (key TEXT PRIMARY KEY, value TEXT NOT NULL);`,
  // platforms moved into each agent's own config: the website keeps no coordinates
  `ALTER TABLE agents DROP COLUMN cell_a;
   ALTER TABLE agents DROP COLUMN cell_b;
   ALTER TABLE agents DROP COLUMN ground_y;
   ALTER TABLE agents DROP COLUMN xp_bath;`,
  // account swaps: whose Minecraft account each agent plays as (no tokens: the agent's ZenithProxy keeps those)
  `CREATE TABLE agent_accounts (
     agent_id INTEGER PRIMARY KEY REFERENCES agents(id) ON DELETE CASCADE,
     owner_id INTEGER REFERENCES users(id) ON DELETE SET NULL,
     uuid TEXT,
     name TEXT,
     swap_by INTEGER REFERENCES users(id) ON DELETE SET NULL,
     swap_at INTEGER
   );`,
  // saved Microsoft sign-ins: refresh tokens sealed by accounts/vault.ts, its key outside the database
  `CREATE TABLE mc_accounts (
     id INTEGER PRIMARY KEY,
     owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
     uuid TEXT NOT NULL UNIQUE,
     name TEXT NOT NULL,
     refresh_token TEXT NOT NULL,
     added_at INTEGER NOT NULL,
     refreshed_at INTEGER NOT NULL,
     error TEXT
   );
   CREATE INDEX mc_accounts_owner ON mc_accounts(owner_id);
   ALTER TABLE agent_accounts ADD COLUMN account_id INTEGER REFERENCES mc_accounts(id) ON DELETE SET NULL;
   ALTER TABLE agent_accounts ADD COLUMN swap_account INTEGER REFERENCES mc_accounts(id) ON DELETE SET NULL;`,
];

type Row = Record<string, SQLInputValue>;

/** Seals secrets at rest (accounts/vault.ts). Without one (the user script) agent tokens are read as stored. */
export interface Secrets {
  seal(plain: string, aad: string): string;
  open(sealed: string, aad: string): string;
}

const SEALED = /^v1\./;
const agentAad = (id: number) => `agent:${id}:token`;

/** Task columns without the blueprint. */
const TASK_COLS = 't.id, t.project_id, t.idx, t.col, t.row, t.state, t.agent_id, t.attempt, t.agent_task_id, t.started_at, t.finished_at, t.error, t.map_id, t.colors';

export class Store {
  private readonly db: DatabaseSync;
  private readonly secrets: Secrets | null;

  /**
   * The data directory and the database files are made private to this user (0700 / 0600): they hold sealed sign-ins,
   * session hashes and the account key. With `secrets`, agent API tokens are sealed at rest too.
   */
  constructor(file: string, secrets: Secrets | null = null) {
    this.secrets = secrets;
    if (file !== ':memory:') {
      const dir = path.dirname(file);
      mkdirSync(dir, { recursive: true, mode: 0o700 });
      chmodSync(dir, 0o700);
    }
    this.db = new DatabaseSync(file);
    this.db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;');
    if (file !== ':memory:') for (const f of [file, `${file}-wal`, `${file}-shm`]) if (existsSync(f)) chmodSync(f, 0o600);
    this.migrate();
    if (secrets) this.sealAgentTokens();
  }

  /** Agent tokens stored before sealing existed are sealed in place. */
  private sealAgentTokens(): void {
    for (const r of this.all('SELECT id, token FROM agents')) {
      const token = String(r.token);
      if (!SEALED.test(token)) this.run('UPDATE agents SET token = ? WHERE id = ?', this.secrets!.seal(token, agentAad(Number(r.id))), Number(r.id));
    }
  }

  private agentToken(id: number, stored: string): string {
    if (!this.secrets || !SEALED.test(stored)) return stored;
    try {
      return this.secrets.open(stored, agentAad(id));
    } catch {
      // another key (account.key lost or ACCOUNT_KEY changed): the agent shows as unauthorized until it is added again
      console.error(`Agent ${id}: its token cannot be opened with this account key; remove and add the agent again`);
      return '';
    }
  }

  /** After a secret is erased: copy the WAL into the database (whose freed pages secure_delete zeroes) and empty it. */
  private scrubWal(): void {
    try {
      this.db.exec('PRAGMA wal_checkpoint(TRUNCATE)');
    } catch {
      // busy: the next checkpoint does it
    }
  }

  private migrate(): void {
    const row = this.db.prepare('PRAGMA user_version').get() as { user_version: number };
    for (let v = row.user_version; v < MIGRATIONS.length; v++) {
      this.transaction(() => {
        this.db.exec(MIGRATIONS[v]!);
        this.db.exec(`PRAGMA user_version = ${v + 1}`);
      });
    }
  }

  /** Runs fn in one transaction. */
  transaction<T>(fn: () => T): T {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      this.db.exec('COMMIT');
      return result;
    } catch (e) {
      this.db.exec('ROLLBACK');
      throw e;
    }
  }

  private all(sql: string, ...params: SQLInputValue[]): Row[] {
    return this.db.prepare(sql).all(...params) as Row[];
  }

  private one(sql: string, ...params: SQLInputValue[]): Row | undefined {
    return this.db.prepare(sql).get(...params) as Row | undefined;
  }

  private run(sql: string, ...params: SQLInputValue[]) {
    return this.db.prepare(sql).run(...params);
  }

  // ---- agents ----

  listAgents(): AgentRecord[] {
    return this.all('SELECT * FROM agents ORDER BY id').map(toAgent).map((a) => ({ ...a, token: this.agentToken(a.id, a.token) }));
  }

  addAgent(a: Omit<AgentRecord, 'id'>): AgentRecord {
    return this.transaction(() => {
      const r = this.run('INSERT INTO agents (name, url, token) VALUES (?, ?, ?)', a.name, a.url, '');
      const id = Number(r.lastInsertRowid);
      this.run('UPDATE agents SET token = ? WHERE id = ?', this.secrets ? this.secrets.seal(a.token, agentAad(id)) : a.token, id);
      return { id, ...a };
    });
  }

  removeAgent(id: number): boolean {
    const removed = this.run('DELETE FROM agents WHERE id = ?', id).changes > 0;
    if (removed) this.scrubWal();
    return removed;
  }

  // ---- users ----

  countUsers(): number {
    return Number(this.one('SELECT count(*) AS n FROM users')!.n);
  }

  countActiveAdmins(): number {
    return Number(this.one("SELECT count(*) AS n FROM users WHERE role = 'admin' AND disabled = 0")!.n);
  }

  listUsers(): UserRecord[] {
    return this.all('SELECT * FROM users ORDER BY username').map(toUser);
  }

  userById(id: number): UserRecord | null {
    const r = this.one('SELECT * FROM users WHERE id = ?', id);
    return r ? toUser(r) : null;
  }

  userByName(username: string): UserRecord | null {
    const r = this.one('SELECT * FROM users WHERE username = ?', username);
    return r ? toUser(r) : null;
  }

  userByWebauthnId(webauthnId: string): UserRecord | null {
    const r = this.one('SELECT * FROM users WHERE webauthn_id = ?', webauthnId);
    return r ? toUser(r) : null;
  }

  addUser(u: Omit<UserRecord, 'id'>): UserRecord {
    const r = this.run(
      'INSERT INTO users (username, password_hash, role, disabled, webauthn_id, created_at) VALUES (?, ?, ?, ?, ?, ?)',
      u.username, u.passwordHash, u.role, u.disabled ? 1 : 0, u.webauthnId, u.createdAt,
    );
    return { id: Number(r.lastInsertRowid), ...u };
  }

  updateUser(id: number, change: Partial<Pick<UserRecord, 'passwordHash' | 'role' | 'disabled'>>): void {
    if (change.passwordHash !== undefined) this.run('UPDATE users SET password_hash = ? WHERE id = ?', change.passwordHash, id);
    if (change.role !== undefined) this.run('UPDATE users SET role = ? WHERE id = ?', change.role, id);
    if (change.disabled !== undefined) this.run('UPDATE users SET disabled = ? WHERE id = ?', change.disabled ? 1 : 0, id);
  }

  deleteUser(id: number): boolean {
    const removed = this.run('DELETE FROM users WHERE id = ?', id).changes > 0;
    if (removed) this.scrubWal(); // their saved sign-ins went with them
    return removed;
  }

  // ---- sessions ----

  addSession(s: SessionRecord): void {
    this.run(
      'INSERT INTO sessions (token_hash, user_id, created_at, last_seen_at, expires_at, ip, user_agent) VALUES (?, ?, ?, ?, ?, ?, ?)',
      s.tokenHash, s.userId, s.createdAt, s.lastSeenAt, s.expiresAt, s.ip, s.userAgent,
    );
  }

  session(tokenHash: string): SessionRecord | null {
    const r = this.one('SELECT * FROM sessions WHERE token_hash = ?', tokenHash);
    return r ? toSession(r) : null;
  }

  sessionsOf(userId: number): SessionRecord[] {
    return this.all('SELECT * FROM sessions WHERE user_id = ? ORDER BY last_seen_at DESC', userId).map(toSession);
  }

  touchSession(tokenHash: string, at: number): void {
    this.run('UPDATE sessions SET last_seen_at = ? WHERE token_hash = ?', at, tokenHash);
  }

  deleteSession(tokenHash: string): void {
    this.run('DELETE FROM sessions WHERE token_hash = ?', tokenHash);
  }

  /** Deletes the user's sessions, except the one given. Returns how many. */
  deleteSessionsOf(userId: number, except: string | null = null): number {
    return Number(this.run('DELETE FROM sessions WHERE user_id = ? AND token_hash IS NOT ?', userId, except).changes);
  }

  deleteExpiredSessions(now: number, idleMs: number): void {
    this.run('DELETE FROM sessions WHERE expires_at <= ? OR last_seen_at <= ?', now, now - idleMs);
  }

  // ---- passkeys ----

  passkeysOf(userId: number): PasskeyRecord[] {
    return this.all('SELECT * FROM passkeys WHERE user_id = ? ORDER BY created_at', userId).map(toPasskey);
  }

  passkey(id: string): PasskeyRecord | null {
    const r = this.one('SELECT * FROM passkeys WHERE id = ?', id);
    return r ? toPasskey(r) : null;
  }

  addPasskey(p: PasskeyRecord): void {
    this.run(
      'INSERT INTO passkeys (id, user_id, public_key, counter, transports, name, created_at, last_used_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
      p.id, p.userId, p.publicKey, p.counter, JSON.stringify(p.transports), p.name, p.createdAt, p.lastUsedAt,
    );
  }

  usePasskey(id: string, counter: number, at: number): void {
    this.run('UPDATE passkeys SET counter = ?, last_used_at = ? WHERE id = ?', counter, at, id);
  }

  deletePasskey(userId: number, id: string): boolean {
    return this.run('DELETE FROM passkeys WHERE user_id = ? AND id = ?', userId, id).changes > 0;
  }

  // ---- audit ----

  audit(e: { userId: number | null; username: string | null; event: string; detail?: string | null; ip?: string | null }): void {
    this.run(
      'INSERT INTO audit_log (at, user_id, username, event, detail, ip) VALUES (?, ?, ?, ?, ?, ?)',
      Date.now(), e.userId, e.username, e.event, e.detail ?? null, e.ip ?? null,
    );
  }

  auditLog(limit: number): { id: number; at: number; username: string | null; event: string; detail: string | null; ip: string | null }[] {
    return this.all('SELECT id, at, username, event, detail, ip FROM audit_log ORDER BY id DESC LIMIT ?', limit) as never;
  }

  // ---- key/value ----

  getValue(key: string): string | null {
    const r = this.one('SELECT value FROM kv WHERE key = ?', key);
    return r ? String(r.value) : null;
  }

  setValue(key: string, value: string): void {
    this.run('INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value', key, value);
  }

  // ---- projects and tasks ----

  addProject(p: Omit<ProjectRecord, 'id' | 'position'>, maps: { col: number; row: number; blueprint: Uint8Array; colors: number }[]): ProjectRecord {
    return this.transaction(() => {
      const position = Number(this.one('SELECT coalesce(max(position), 0) + 1 AS p FROM projects')!.p);
      const r = this.run(
        'INSERT INTO projects (owner_id, owner_name, name, grid_w, grid_h, palette, position, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
        p.ownerId, p.ownerName, p.name, p.gridW, p.gridH, JSON.stringify(p.palette), position, p.createdAt,
      );
      const id = Number(r.lastInsertRowid);
      const insert = this.db.prepare(
        "INSERT INTO tasks (project_id, idx, col, row, blueprint, state, colors) VALUES (?, ?, ?, ?, ?, 'queued', ?)",
      );
      maps.forEach((m, idx) => insert.run(id, idx, m.col, m.row, m.blueprint, m.colors));
      return { ...p, id, position };
    });
  }

  listProjects(): ProjectRecord[] {
    return this.all('SELECT * FROM projects ORDER BY position').map(toProject);
  }

  project(id: number): ProjectRecord | null {
    const r = this.one('SELECT * FROM projects WHERE id = ?', id);
    return r ? toProject(r) : null;
  }

  countQueuedProjectsOf(ownerId: number): number {
    return Number(this.one(
      "SELECT count(DISTINCT p.id) AS n FROM projects p JOIN tasks t ON t.project_id = p.id WHERE p.owner_id = ? AND t.state IN ('queued', 'running')",
      ownerId,
    )!.n);
  }

  deleteProject(id: number): boolean {
    return this.run('DELETE FROM projects WHERE id = ?', id).changes > 0;
  }

  /** Writes the project order: ids first to last. Projects not listed keep their relative order after them. */
  reorderProjects(ids: number[]): void {
    this.transaction(() => {
      const rest = this.listProjects().map((p) => p.id).filter((id) => !ids.includes(id));
      [...ids, ...rest].forEach((id, i) => this.run('UPDATE projects SET position = ? WHERE id = ?', i + 1, id));
    });
  }

  tasksOf(projectId: number): TaskRecord[] {
    return this.all(`SELECT ${TASK_COLS} FROM tasks t WHERE t.project_id = ? ORDER BY t.idx`, projectId).map(toTask);
  }

  runningTasks(): TaskRecord[] {
    return this.all(`SELECT ${TASK_COLS} FROM tasks t WHERE t.state = 'running'`).map(toTask);
  }

  allTasks(): TaskRecord[] {
    return this.all(`SELECT ${TASK_COLS} FROM tasks t JOIN projects p ON p.id = t.project_id ORDER BY p.position, t.idx`).map(toTask);
  }

  task(id: number): TaskRecord | null {
    const r = this.one(`SELECT ${TASK_COLS} FROM tasks t WHERE t.id = ?`, id);
    return r ? toTask(r) : null;
  }

  blueprint(taskId: number): Uint8Array | null {
    const r = this.one('SELECT blueprint FROM tasks WHERE id = ?', taskId);
    return r ? (r.blueprint as Uint8Array) : null;
  }

  blueprintsOf(projectId: number): { idx: number; blueprint: Uint8Array }[] {
    return this.all('SELECT idx, blueprint FROM tasks WHERE project_id = ? ORDER BY idx', projectId) as never;
  }

  /** The first queued task in queue order, or null. */
  nextQueuedTask(): TaskRecord | null {
    const r = this.one(
      `SELECT ${TASK_COLS} FROM tasks t JOIN projects p ON p.id = t.project_id WHERE t.state = 'queued' ORDER BY p.position, t.idx LIMIT 1`,
    );
    return r ? toTask(r) : null;
  }

  updateTask(id: number, change: Partial<Omit<TaskRecord, 'id' | 'projectId' | 'idx' | 'col' | 'row' | 'colors'>>): void {
    const cols: Record<string, string> = {
      state: 'state', agentId: 'agent_id', attempt: 'attempt', agentTaskId: 'agent_task_id', startedAt: 'started_at',
      finishedAt: 'finished_at', error: 'error', mapId: 'map_id',
    };
    const sets: string[] = [];
    const values: SQLInputValue[] = [];
    for (const [key, value] of Object.entries(change)) {
      const col = cols[key];
      if (!col) continue;
      sets.push(`${col} = ?`);
      values.push(value as SQLInputValue);
    }
    if (sets.length) this.run(`UPDATE tasks SET ${sets.join(', ')} WHERE id = ?`, ...values, id);
  }

  // ---- agent accounts ----

  agentAccounts(): AgentAccountRecord[] {
    return this.all(
      `SELECT a.*, o.username AS owner_name, s.username AS swap_by_name FROM agent_accounts a
       LEFT JOIN users o ON o.id = a.owner_id LEFT JOIN users s ON s.id = a.swap_by`,
    ).map(toAgentAccount);
  }

  agentAccount(agentId: number): AgentAccountRecord | null {
    return this.agentAccounts().find((a) => a.agentId === agentId) ?? null;
  }

  /** Writes the given fields of the agent's row (creating it). */
  setAgentAccount(agentId: number, change: Partial<Pick<AgentAccountRecord, 'ownerId' | 'uuid' | 'name' | 'swapBy' | 'swapAt' | 'accountId' | 'swapAccount'>>): void {
    const cur = this.agentAccount(agentId);
    const v = {
      ownerId: cur?.ownerId ?? null, uuid: cur?.uuid ?? null, name: cur?.name ?? null, swapBy: cur?.swapBy ?? null, swapAt: cur?.swapAt ?? null,
      accountId: cur?.accountId ?? null, swapAccount: cur?.swapAccount ?? null, ...change,
    };
    this.run(
      `INSERT INTO agent_accounts (agent_id, owner_id, uuid, name, swap_by, swap_at, account_id, swap_account) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(agent_id) DO UPDATE SET owner_id = excluded.owner_id, uuid = excluded.uuid, name = excluded.name,
       swap_by = excluded.swap_by, swap_at = excluded.swap_at, account_id = excluded.account_id, swap_account = excluded.swap_account`,
      agentId, v.ownerId, v.uuid, v.name, v.swapBy, v.swapAt, v.accountId, v.swapAccount,
    );
  }

  // ---- saved Microsoft sign-ins ----

  /** Every saved account, or one owner's. */
  mcAccounts(ownerId?: number): McAccountRecord[] {
    const sql = 'SELECT m.*, u.username AS owner_name FROM mc_accounts m JOIN users u ON u.id = m.owner_id';
    const rows = ownerId === undefined ? this.all(`${sql} ORDER BY u.username, m.name`) : this.all(`${sql} WHERE m.owner_id = ? ORDER BY m.name`, ownerId);
    return rows.map(toMcAccount);
  }

  mcAccount(id: number): McAccountRecord | null {
    const r = this.one('SELECT m.*, u.username AS owner_name FROM mc_accounts m JOIN users u ON u.id = m.owner_id WHERE m.id = ?', id);
    return r ? toMcAccount(r) : null;
  }

  mcAccountByUuid(uuid: string): McAccountRecord | null {
    const r = this.one('SELECT m.*, u.username AS owner_name FROM mc_accounts m JOIN users u ON u.id = m.owner_id WHERE m.uuid = ?', uuid);
    return r ? toMcAccount(r) : null;
  }

  addMcAccount(a: Omit<McAccountRecord, 'id' | 'ownerName'>): number {
    const r = this.run(
      'INSERT INTO mc_accounts (owner_id, uuid, name, refresh_token, added_at, refreshed_at, error) VALUES (?, ?, ?, ?, ?, ?, ?)',
      a.ownerId, a.uuid, a.name, a.refreshToken, a.addedAt, a.refreshedAt, a.error,
    );
    return Number(r.lastInsertRowid);
  }

  updateMcAccount(id: number, change: Partial<Pick<McAccountRecord, 'name' | 'refreshToken' | 'refreshedAt' | 'error'>>): void {
    const cols: Record<string, string> = { name: 'name', refreshToken: 'refresh_token', refreshedAt: 'refreshed_at', error: 'error' };
    const sets: string[] = [];
    const values: SQLInputValue[] = [];
    for (const [key, value] of Object.entries(change)) {
      const col = cols[key];
      if (!col) continue;
      sets.push(`${col} = ?`);
      values.push(value as SQLInputValue);
    }
    if (sets.length) this.run(`UPDATE mc_accounts SET ${sets.join(', ')} WHERE id = ?`, ...values, id);
  }

  deleteMcAccount(id: number): boolean {
    const removed = this.run('DELETE FROM mc_accounts WHERE id = ?', id).changes > 0;
    if (removed) this.scrubWal();
    return removed;
  }

  close(): void {
    this.db.close();
  }
}

function toAgentAccount(r: Row): AgentAccountRecord {
  const n = (v: SQLInputValue | undefined) => (v === null || v === undefined ? null : Number(v));
  const s = (v: SQLInputValue | undefined) => (v === null || v === undefined ? null : String(v));
  return {
    agentId: Number(r.agent_id), ownerId: n(r.owner_id), ownerName: s(r.owner_name), uuid: s(r.uuid), name: s(r.name),
    swapBy: n(r.swap_by), swapByName: s(r.swap_by_name), swapAt: n(r.swap_at), accountId: n(r.account_id), swapAccount: n(r.swap_account),
  };
}

function toMcAccount(r: Row): McAccountRecord {
  return {
    id: Number(r.id), ownerId: Number(r.owner_id), ownerName: String(r.owner_name), uuid: String(r.uuid), name: String(r.name),
    refreshToken: String(r.refresh_token), addedAt: Number(r.added_at), refreshedAt: Number(r.refreshed_at),
    error: r.error === null ? null : String(r.error),
  };
}

function toAgent(r: Row): AgentRecord {
  return { id: Number(r.id), name: String(r.name), url: String(r.url), token: String(r.token) };
}

function toUser(r: Row): UserRecord {
  return {
    id: Number(r.id), username: String(r.username), passwordHash: String(r.password_hash), role: r.role as Role,
    disabled: Number(r.disabled) === 1, webauthnId: String(r.webauthn_id), createdAt: Number(r.created_at),
  };
}

function toSession(r: Row): SessionRecord {
  return {
    tokenHash: String(r.token_hash), userId: Number(r.user_id), createdAt: Number(r.created_at), lastSeenAt: Number(r.last_seen_at),
    expiresAt: Number(r.expires_at), ip: String(r.ip), userAgent: String(r.user_agent),
  };
}

function toPasskey(r: Row): PasskeyRecord {
  return {
    id: String(r.id), userId: Number(r.user_id), publicKey: r.public_key as Uint8Array, counter: Number(r.counter),
    transports: JSON.parse(String(r.transports)) as string[], name: String(r.name), createdAt: Number(r.created_at),
    lastUsedAt: r.last_used_at === null ? null : Number(r.last_used_at),
  };
}

function toProject(r: Row): ProjectRecord {
  return {
    id: Number(r.id), ownerId: r.owner_id === null ? null : Number(r.owner_id), ownerName: String(r.owner_name), name: String(r.name),
    gridW: Number(r.grid_w), gridH: Number(r.grid_h), palette: JSON.parse(String(r.palette)) as Record<string, string>,
    position: Number(r.position), createdAt: Number(r.created_at),
  };
}

function toTask(r: Row): TaskRecord {
  const n = (v: SQLInputValue | undefined) => (v === null || v === undefined ? null : Number(v));
  return {
    id: Number(r.id), projectId: Number(r.project_id), idx: Number(r.idx), col: Number(r.col), row: Number(r.row),
    state: r.state as TaskState, agentId: n(r.agent_id), attempt: Number(r.attempt),
    agentTaskId: r.agent_task_id === null ? null : String(r.agent_task_id), startedAt: n(r.started_at), finishedAt: n(r.finished_at),
    error: r.error === null ? null : String(r.error), mapId: n(r.map_id), colors: Number(r.colors),
  };
}
