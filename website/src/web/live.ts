/** Follows /api/live (Server-Sent Events): agents every second, map colors when they change, queue change notices. */

import { useEffect, useRef, useState } from 'react';
import type { LiveAgent, LiveMap, LiveQueue } from '../shared/website-api.ts';
import { api, fromBase64 } from './api.ts';

export interface LiveState {
  connected: boolean;
  agents: LiveAgent[];
  /** Map colors by agent id. */
  maps: Map<number, { version: number; mapId: number | null; colors: Uint8Array | null }>;
  queueVersion: number;
}

export function useLive(enabled: boolean): LiveState {
  const [state, setState] = useState<LiveState>({ connected: false, agents: [], maps: new Map(), queueVersion: 0 });
  const maps = useRef(new Map<number, { version: number; mapId: number | null; colors: Uint8Array | null }>());
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    if (!enabled) return;
    const es = new EventSource('/api/live');
    es.onopen = () => setState((s) => ({ ...s, connected: true }));
    let retry: ReturnType<typeof setTimeout> | undefined;
    es.onerror = () => {
      setState((s) => ({ ...s, connected: false }));
      if (es.readyState === EventSource.CLOSED) {
        // the server refused the stream (signed out?): check the session, then reconnect
        void api.me().catch(() => {});
        retry = setTimeout(() => setAttempt((n) => n + 1), 3_000);
      }
    };
    es.addEventListener('agents', (e) => {
      const agents = JSON.parse((e as MessageEvent<string>).data) as LiveAgent[];
      setState((s) => ({ ...s, connected: true, agents }));
    });
    es.addEventListener('map', (e) => {
      const m = JSON.parse((e as MessageEvent<string>).data) as LiveMap;
      maps.current = new Map(maps.current);
      maps.current.set(m.agentId, { version: m.version, mapId: m.mapId, colors: m.colors ? fromBase64(m.colors) : null });
      setState((s) => ({ ...s, maps: maps.current }));
    });
    es.addEventListener('queue', (e) => {
      const q = JSON.parse((e as MessageEvent<string>).data) as LiveQueue;
      setState((s) => ({ ...s, queueVersion: q.version }));
    });
    return () => {
      clearTimeout(retry);
      es.close();
    };
  }, [enabled, attempt]);

  return state;
}
