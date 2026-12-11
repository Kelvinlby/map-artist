package plugin.kelvinlby.mapartist.build.io;

import java.util.ArrayDeque;
import java.util.function.LongConsumer;

/**
 * Server ticks (build-state-machine.md §2): TPS estimated from {@code ClientboundSetTimePacket} game time against wall
 * time. Subscribes to the packet itself; {@link #tick()} is called once per client tick.
 * <p>
 * The server sends the time once a second (every 20 of its ticks). TPS is the game time gained over the wall time of a
 * sliding window of the last {@value #WINDOW_MS} ms of samples, measured once the window spans at least
 * {@value #MIN_SPAN_MS} ms. A game time that goes backwards (another world, a rollback) restarts the window.
 * Thread-safe: samples arrive on the network thread.
 */
public final class TickClock {
	static final long WINDOW_MS = 30_000, MIN_SPAN_MS = 2_500;
	/** Extrapolation past the last sample stops after this long (a stalled server does not count ticks). */
	static final long MAX_EXTRAPOLATE_MS = 5_000;

	private record Sample(long wallNanos, long gameTime) {}

	private final ArrayDeque<Sample> samples = new ArrayDeque<>();
	private final LongConsumer listener = this::onTime;
	private final Runnable onDisconnect = this::reset;
	private double tps = 20;

	public TickClock() {
		IoPackets.ensure();
		IoPackets.TIME.add(listener);
		IoPackets.DISCONNECT.add(onDisconnect);
	}

	/** Stops listening (when the task's clock is dropped). */
	public void close() {
		IoPackets.TIME.remove(listener);
		IoPackets.DISCONNECT.remove(onDisconnect);
	}

	private synchronized void onTime(long gameTime) {
		long now = System.nanoTime();
		Sample last = samples.peekLast();
		if (last != null && gameTime < last.gameTime) samples.clear();
		samples.addLast(new Sample(now, gameTime));
		while (samples.size() > 2 && (now - samples.peekFirst().wallNanos) / 1_000_000 > WINDOW_MS) samples.removeFirst();
		recompute();
	}

	private void recompute() {
		Sample first = samples.peekFirst(), last = samples.peekLast();
		if (first == null || first == last) return;
		double spanS = (last.wallNanos - first.wallNanos) / 1e9;
		if (spanS * 1000 < MIN_SPAN_MS) return;
		double measured = (last.gameTime - first.gameTime) / spanS;
		tps = Math.max(1, Math.min(20, measured));
	}

	public synchronized void tick() {
		// a server that stopped sending times for longer than the window is no longer measured: start over
		Sample last = samples.peekLast();
		if (last != null && (System.nanoTime() - last.wallNanos) / 1_000_000 > 2 * WINDOW_MS) {
			samples.clear();
			samples.addLast(last);
		}
	}

	/** Estimated server TPS (20 until measured, clamped to 1..20). */
	public synchronized double tps() {
		return tps;
	}

	/** Estimated server game time now (last packet's game time extrapolated with {@link #tps()}); 0 before any packet. */
	public synchronized double serverTime() {
		Sample last = samples.peekLast();
		if (last == null) return 0;
		long ms = Math.min(MAX_EXTRAPOLATE_MS, Math.max(0, (System.nanoTime() - last.wallNanos) / 1_000_000));
		return last.gameTime + tps * ms / 1000.0;
	}

	/** True once at least one time packet arrived since the last reset. */
	public synchronized boolean synced() {
		return !samples.isEmpty();
	}

	/** Forget the measurements (after a disconnect). */
	public synchronized void reset() {
		samples.clear();
		tps = 20;
	}
}
