package plugin.kelvinlby.mapartist.navigate.walk;

import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.Path;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.Request;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The walk's background half: a thread that plans whatever the main thread last asked for ({@link #offer}) over the
 * {@link BlockSource}, and leaves the newest answer to be picked up ({@link #poll}). A request asked again before
 * its round started replaces it; neither thread ever waits on the other.
 */
public final class WalkEngine {
	/**
	 * A planned path, for a request made with {@code from}: the step of the walked path it starts from (-1: from the player).
	 */
	public record Result(Path path, int from, long generation, double millis) {}

	private record Pending(Request request, int from) {}

	private final BlockSource world;
	private final Thread planner;
	private final AtomicReference<Pending> latest = new AtomicReference<>();
	private final AtomicReference<Result> result = new AtomicReference<>();
	private volatile boolean running = true;
	private volatile boolean busy;

	public WalkEngine(BlockSource world) {
		this.world = world;
		planner = new Thread(this::loop, "MapArtist-Walk");
		planner.setDaemon(true);
		planner.start();
	}

	public BlockSource world() {
		return world;
	}

	public void offer(Request request, int from) {
		latest.set(new Pending(request, from));
		LockSupport.unpark(planner);
	}

	public Result poll() {
		return result.getAndSet(null);
	}

	/** Whether a request is waiting or being planned. */
	public boolean planning() {
		return busy || latest.get() != null;
	}

	public void shutdown() {
		running = false;
		LockSupport.unpark(planner);
	}

	private void loop() {
		while (running) {
			Pending pending = latest.getAndSet(null);
			if (pending == null) {
				LockSupport.parkNanos(50_000_000L);
				continue;
			}
			busy = true;
			long start = System.nanoTime();
			try {
				Path path = WalkPlanner.plan(world, pending.request());
				if (running) result.set(new Result(path, pending.from(), pending.request().generation(), (System.nanoTime() - start) / 1.0E6));
			} catch (Throwable t) {
				LOG.error("Navigator: walk planning failed", t);
				Path failed = new Path(List.of(), false, "planner error: " + t, pending.request().generation(), 0);
				result.set(new Result(failed, pending.from(), pending.request().generation(), 0));
			} finally {
				busy = false;
			}
		}
	}
}
