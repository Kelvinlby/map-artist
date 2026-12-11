/** Website settings, from environment variables. */

import path from 'node:path';

export interface Settings {
  /** Bind address. Keep on localhost: the UI has no login yet. */
  host: string;
  port: number;
  /** Where the SQLite database lives. */
  dataDir: string;
  /** Built browser UI (output of `npm run build`). */
  webDir: string;
}

const root = path.resolve(import.meta.dirname, '../..');

export function loadSettings(env: NodeJS.ProcessEnv = process.env): Settings {
  const port = Number(env.PORT ?? 8787);
  if (!Number.isInteger(port) || port <= 0 || port > 65535) throw new Error(`Bad PORT: ${env.PORT}`);
  return {
    host: env.HOST ?? '127.0.0.1',
    port,
    dataDir: path.resolve(env.DATA_DIR ?? path.join(root, 'data')),
    webDir: path.join(root, 'dist/web'),
  };
}
