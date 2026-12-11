import assert from 'node:assert/strict';
import { test } from 'node:test';
import { parseSse, type SseEvent } from './sse.ts';

async function collect(chunks: string[]): Promise<SseEvent[]> {
  const enc = new TextEncoder();
  async function* body() {
    for (const c of chunks) yield enc.encode(c);
  }
  const out: SseEvent[] = [];
  for await (const e of parseSse(body())) out.push(e);
  return out;
}

test('parses events split across chunks', async () => {
  const events = await collect(['event: sta', 'tus\ndata: {"a"', ':1}\n', '\nevent: settings\r\ndata: x\r\n\r\n']);
  assert.deepEqual(events, [
    { event: 'status', data: '{"a":1}' },
    { event: 'settings', data: 'x' },
  ]);
});

test('joins multi-line data and skips comments', async () => {
  const events = await collect([': keep-alive\n\ndata: a\ndata: b\n\n']);
  assert.deepEqual(events, [{ event: 'message', data: 'a\nb' }]);
});

test('drops an unterminated trailing event', async () => {
  assert.deepEqual(await collect(['data: partial']), []);
});
