package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * COLLECT (§5.3): walk over every item entity in the box that the entity cache shows, nearest first, skipping item
 * types not in {@code wanted} (null = all). Pickup box is the hitbox grown by 1 / 0.5 / 1, so walk to the drop's block.
 * Stops early when the inventory is full. Also used by death recovery (map first: put the map id's item first).
 *
 * <p>Filled maps are always taken first. A drop that is still there 1 s after arriving, or after a failed or
 * 15 s walk, is skipped. The whole collection ends DONE after 2 minutes; leftovers are not an error.
 */
public final class Collector implements Activity {
	private static final int DROP_TICKS = 300, LINGER_TICKS = 20, TOTAL_TICKS = 2400;
	private static final Walker.Options WALK = new Walker.Options(Mode.BALANCED, false, false, false, false, Set.of(), Set.of(), false, 5_000, true);

	private final BuildContext ctx;
	private final BlockPos min, max;
	private final Set<String> wanted;
	private final Set<Integer> skipped = new HashSet<>();
	private WorldView.Drop target;
	private CompletableFuture<Walker.Result> walk;
	private int ticks, total, arrivedTicks;
	private boolean done;

	public Collector(BuildContext ctx, BlockPos min, BlockPos max, Set<String> wanted) {
		this.ctx = ctx;
		this.min = new BlockPos(Math.min(min.getX(), max.getX()), Math.min(min.getY(), max.getY()), Math.min(min.getZ(), max.getZ()));
		this.max = new BlockPos(Math.max(min.getX(), max.getX()), Math.max(min.getY(), max.getY()), Math.max(min.getZ(), max.getZ()));
		this.wanted = wanted == null ? null : wanted.stream().map(Hands::id).collect(Collectors.toUnmodifiableSet());
	}

	@Override
	public Status tick() {
		if (done) return Status.DONE;
		try {
			Hands.deselectMap(this);
			if (++total > TOTAL_TICKS) {
				LOG.info("Collector: time is up, leaving the rest");
				return finish();
			}
			if (target != null) {
				follow();
				if (target != null) return Status.RUNNING;
			}
			target = next();
			if (target == null) return finish();
			BlockPos block = BlockPos.containing(target.x(), target.y(), target.z());
			walk = ctx.walker.walkTo(block.getX(), null, block.getZ(), WALK);
			ticks = 0;
			arrivedTicks = 0;
		} catch (Exception e) {
			LOG.error("Collector: tick failed", e);
			return finish();
		}
		return Status.RUNNING;
	}

	/** The nearest drop still worth taking (maps first), or null. */
	private WorldView.Drop next() {
		List<WorldView.Drop> drops = WorldView.drops(min, max);
		WorldView.Drop best = null;
		for (WorldView.Drop d : drops) {
			if (skipped.contains(d.entityId())) continue;
			String item = Hands.id(d.item());
			boolean map = "minecraft:filled_map".equals(item);
			if (!map && wanted != null && !wanted.contains(item)) continue;
			if (!Hands.fits(item)) continue;
			if (map) return d;
			if (best == null) best = d; // Nearest first: keep looking only for a map
		}
		return best;
	}

	/** Watches the walk to the current target; clears {@link #target} when it is taken or given up. */
	private void follow() {
		ticks++;
		if (gone(target)) {
			target = null;
			return;
		}
		boolean give = ticks > DROP_TICKS;
		if (walk != null && walk.isDone()) {
			Walker.Result r = walk.getNow(null);
			if (r == null || r.outcome() != Walker.Outcome.ARRIVED) give = true;
			else if (++arrivedTicks > LINGER_TICKS) give = true;
		}
		if (give) {
			skipped.add(target.entityId());
			target = null;
		}
	}

	/** Whether the drop has left the entity cache (picked up, merged or despawned). */
	private static boolean gone(WorldView.Drop d) {
		BlockPos at = BlockPos.containing(d.x(), d.y(), d.z());
		for (WorldView.Drop o : WorldView.drops(at.offset(-2, -2, -2), at.offset(2, 2, 2))) {
			if (o.entityId() == d.entityId()) return false;
		}
		return true;
	}

	private Status finish() {
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		walk = null;
		target = null;
		done = true;
		return Status.DONE;
	}

	@Override
	public void abort() {
		finish();
	}

	@Override
	public boolean atSafePoint() {
		return target == null;
	}
}
