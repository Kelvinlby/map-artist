/// <reference lib="webworker" />
/** Runs the conversion off the main thread. In: {id, rgba, opts}. Out: progress messages, then the result. */

import { convert, type ConvertOptions } from './convert.ts';

export interface WorkerRequest {
  id: number;
  rgba: Uint8ClampedArray;
  opts: ConvertOptions;
}

export type WorkerResponse =
  | { id: number; kind: 'progress'; done: number; total: number }
  | { id: number; kind: 'done'; maps: Uint8Array[]; counts: [number, number][][]; capped: number[] }
  | { id: number; kind: 'error'; message: string };

const scope = self as unknown as DedicatedWorkerGlobalScope;

scope.onmessage = (e: MessageEvent<WorkerRequest>) => {
  const { id, rgba, opts } = e.data;
  try {
    const result = convert(rgba, opts, (done, total) => scope.postMessage({ id, kind: 'progress', done, total } satisfies WorkerResponse));
    const message: WorkerResponse = { id, kind: 'done', maps: result.maps, counts: result.counts.map((m) => [...m.entries()]), capped: result.capped };
    scope.postMessage(message, result.maps.map((m) => m.buffer));
  } catch (err) {
    scope.postMessage({ id, kind: 'error', message: err instanceof Error ? err.message : String(err) } satisfies WorkerResponse);
  }
};
