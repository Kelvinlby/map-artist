#!/usr/bin/env python3
"""delay.py <listen port> <target port> <rtt ms> [jitter ms]: a TCP proxy on 127.0.0.1 that adds a round trip (half
each way) between ZenithProxy and a lab server, so the bot sees a real network's ping. Without jitter the round trip is
fixed. With jitter it floats within rtt +- jitter: a new target in that range every 2 s, approached a little every
50 ms, so it drifts the way a real link's ping does instead of jumping per packet. Chunks keep their order and
boundaries (a chunk never leaves before the one read before it)."""
import asyncio
import random
import socket
import sys
import time


class Latency:
    """The current one-way delay in seconds: fixed, or floating within [rtt - jitter, rtt + jitter] / 2."""

    def __init__(self, rtt, jitter):
        self.low, self.high = (rtt - jitter) / 2000.0, (rtt + jitter) / 2000.0
        self.value = rtt / 2000.0
        self.target = self.value

    async def drift(self):
        if self.high <= self.low:
            return
        tick = 0
        while True:
            if tick % 40 == 0:
                self.target = random.uniform(self.low, self.high)
            self.value += (self.target - self.value) * 0.1
            tick += 1
            await asyncio.sleep(0.05)


async def pipe(reader, writer, latency):
    queue = asyncio.Queue()

    async def read():
        last = 0.0
        try:
            while data := await reader.read(65536):
                last = max(last, time.monotonic() + latency.value)  # never ahead of an earlier chunk
                queue.put_nowait((last, data))
        finally:
            queue.put_nowait(None)

    async def write():
        while (item := await queue.get()) is not None:
            due, data = item
            wait = due - time.monotonic()
            if wait > 0:
                await asyncio.sleep(wait)
            writer.write(data)
            await writer.drain()
        writer.close()

    await asyncio.gather(read(), write(), return_exceptions=True)


async def main(listen, target, rtt, jitter):
    latency = Latency(rtt, jitter)
    asyncio.get_running_loop().create_task(latency.drift())

    async def handle(client_reader, client_writer):
        try:
            server_reader, server_writer = await asyncio.open_connection("127.0.0.1", target)
        except OSError:
            client_writer.close()
            return
        for sock in (client_writer, server_writer):
            s = sock.get_extra_info("socket")
            if s is not None:
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        await asyncio.gather(pipe(client_reader, server_writer, latency), pipe(server_reader, client_writer, latency))

    server = await asyncio.start_server(handle, "127.0.0.1", listen)
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main(int(sys.argv[1]), int(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4]) if len(sys.argv) > 4 else 0.0))
