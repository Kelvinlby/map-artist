/**
 * Persistent website state in one SQLite file (node:sqlite, no native dependency).
 * Every write is a single statement or transaction, so the file is always consistent.
 * Schema changes go in MIGRATIONS; never edit a migration that has shipped.
 */

import { mkdirSync } from 'node:fs';
import path from 'node:path';
import { DatabaseSync } from 'node:sqlite';

export interface AgentRecord {
  id: number;
  name: string;
  url: string;
  token: string;
}

const MIGRATIONS: string[] = [
  `CREATE TABLE agents (
     id INTEGER PRIMARY KEY,
     name TEXT NOT NULL,
     url TEXT NOT NULL UNIQUE,
     token TEXT NOT NULL,
     created_at TEXT NOT NULL DEFAULT (datetime('now'))
   )`,
];

export class Store {
  private readonly db: DatabaseSync;

  constructor(file: string) {
    if (file !== ':memory:') mkdirSync(path.dirname(file), { recursive: true });
    this.db = new DatabaseSync(file);
    this.db.exec('PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;');
    this.migrate();
  }

  private migrate(): void {
    const row = this.db.prepare('PRAGMA user_version').get() as { user_version: number };
    for (let v = row.user_version; v < MIGRATIONS.length; v++) {
      this.db.exec('BEGIN');
      try {
        this.db.exec(MIGRATIONS[v]!);
        this.db.exec(`PRAGMA user_version = ${v + 1}`);
        this.db.exec('COMMIT');
      } catch (e) {
        this.db.exec('ROLLBACK');
        throw e;
      }
    }
  }

  listAgents(): AgentRecord[] {
    return this.db.prepare('SELECT id, name, url, token FROM agents ORDER BY id').all() as unknown as AgentRecord[];
  }

  addAgent(a: Omit<AgentRecord, 'id'>): AgentRecord {
    const r = this.db.prepare('INSERT INTO agents (name, url, token) VALUES (?, ?, ?)').run(a.name, a.url, a.token);
    return { id: Number(r.lastInsertRowid), ...a };
  }

  removeAgent(id: number): boolean {
    return this.db.prepare('DELETE FROM agents WHERE id = ?').run(id).changes > 0;
  }

  close(): void {
    this.db.close();
  }
}
