package plugin.kelvinlby.mapartist.build.io;

/**
 * Server ticks (build-state-machine.md §2): TPS estimated from {@code ClientboundSetTimePacket} game time against wall
 * time. Subscribes to the packet itself; {@link #tick()} is called once per client tick.
 */
public final class TickClock {
	public TickClock() { throw new UnsupportedOperationException("TODO io"); }

	public void tick() { throw new UnsupportedOperationException("TODO io"); }

	/** Estimated server TPS (20 until measured, clamped to 1..20). */
	public double tps() { throw new UnsupportedOperationException("TODO io"); }

	/** Estimated server game time now (last packet's game time extrapolated with {@link #tps()}). */
	public double serverTime() { throw new UnsupportedOperationException("TODO io"); }

	/** Forget the measurements (after a disconnect). */
	public void reset() { throw new UnsupportedOperationException("TODO io"); }
}
