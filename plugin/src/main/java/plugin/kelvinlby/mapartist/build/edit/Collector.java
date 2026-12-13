package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Drops;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static com.zenith.Globals.BOT;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * COLLECT (§5.3): picks up every item entity in the box that the entity cache shows, nearest first ({@code wanted}
 * null = all; a set limits it, e.g. to the map for death recovery). Filled maps first.
 *
 * <p>The pickup box is the player's hitbox grown by 1 / 0.5 / 1, so a drop is taken from a standing cell within one
 * block of it whose feet are at most 2.3 below and 0.5 above the drop: on a built band a drop often rests on a column
 * too tall to climb, and is reached from a neighbouring column instead. Each drop gets up to {@link #SPOTS} standing
 * cells, nearest first (never the top of a lone column it cannot climb), then one digging walk to its own block; one
 * still lying there is reported by {@link #blockedColumns()}, whose columns BuildPhase clears to bring it into reach. Ends when no drop is left
 * that it can still try, the inventory has no room, or after {@link #TOTAL_TICKS}.
 */
public final class Collector implements Activity {
	/** The last blocks of a walk to a drop are always walked: far away an elytra bounce may carry the bot, never up to the drop. */
	public static final double ON_FOOT = 8;
	private static final int WALK_TICKS = 300, LINGER_TICKS = 15, TOTAL_TICKS = 20 * 240, SPOTS = 4;
	/** Pickup reach of the feet below / above the drop's own Y. */
	private static final double BELOW = 2.3, ABOVE = 0.5;
	/** Half the width of an item entity's box. */
	private static final double ITEM_HALF = 0.125;
	private static final Walker.Options WALK = new Walker.Options(Mode.BALANCED, false, false, false, false, Set.of(), Set.of(), false, 5_000, true);

	private final BuildContext ctx;
	private final BlockPos min, max;
	private final Set<String> wanted;
	/** Drop entity id -> standing cells tried for it. */
	private final Map<Integer, Integer> tries = new HashMap<>();
	private final Map<Integer, List<BlockPos>> tried = new HashMap<>();
	/** Drops already tried with a digging walk to their own block (see {@link #tick}). */
	private final java.util.Set<Integer> dug = new java.util.HashSet<>();
	private WorldView.Drop target;
	private CompletableFuture<Walker.Result> walk;
	private int ticks, total, arrivedTicks, taken;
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
				LOG.info("Collector: time is up");
				return finish();
			}
			if (target != null) {
				follow();
				if (target != null) return Status.RUNNING;
			}
			WorldView.Drop next = next();
			if (next == null) return finish();
			BlockPos spot = tries.getOrDefault(next.entityId(), 0) >= SPOTS ? null : spot(next);
			if (spot == null && !dug.contains(next.entityId()) && Hands.solid((int) Math.floor(next.x()), (int) Math.floor(next.y()) - 1, (int) Math.floor(next.z()))) {
				// nothing in reach by walking (a drop in a gap or a cleared hole): one walk to its own block that may
				// mine and scaffold its way in and out, like the editor's walks; AUDIT rebuilds what it touches
				dug.add(next.entityId());
				target = next;
				tries.put(next.entityId(), SPOTS);
				BlockPos at = BlockPos.containing(next.x(), next.y(), next.z());
				walk = ctx.walker.walkTo(at.getX(), at.getY(), at.getZ(), digWalk(), ON_FOOT); // a bounce only while far
				ticks = 0;
				arrivedTicks = 0;
				return Status.RUNNING;
			}
			if (spot == null) {
				tries.put(next.entityId(), SPOTS); // no cell in reach and no digging walk left: give up on it
				dug.add(next.entityId());
				Drops.abandon(next.entityId());
				return Status.RUNNING;
			}
			target = next;
			tries.merge(next.entityId(), 1, Integer::sum);
			tried.computeIfAbsent(next.entityId(), k -> new ArrayList<>()).add(spot);
			walk = ctx.walker.walkTo(spot.getX(), spot.getY(), spot.getZ(), WALK, ON_FOOT);
			ticks = 0;
			arrivedTicks = 0;
		} catch (Exception e) {
			LOG.error("Collector: tick failed", e);
			return finish();
		}
		return Status.RUNNING;
	}

	/**
	 * The digging walk: it may mine its way in (the blocks it mines drop and are collected too; AUDIT rebuilds the
	 * columns), but never scaffolds: a scaffold block left in the world would be a block lost to the depot.
	 */
	private Walker.Options digWalk() {
		return new Walker.Options(Mode.BALANCED, true, false, false, false, Set.of(), Set.of(), false, 20_000, true);
	}

	/**
	 * The drop to take next, or null: maps first, then drops past a third of the server's despawn time (oldest first),
	 * then the nearest.
	 */
	private WorldView.Drop next() {
		WorldView.Drop best = null, urgent = null;
		long due = Drops.lifetimeMillis() / 3;
		for (WorldView.Drop d : WorldView.drops(min, max)) {
			// SPOTS standing cells, then the digging walk to its own block
			if (tries.getOrDefault(d.entityId(), 0) >= SPOTS && dug.contains(d.entityId())) continue;
			String item = Hands.id(d.item());
			boolean map = "minecraft:filled_map".equals(item);
			if (!map && wanted != null && !wanted.contains(item)) continue;
			if (item != null && !Hands.fits(item)) continue;
			if (map) return d;
			long age = Drops.ageMillis(d.entityId());
			if (age >= due && (urgent == null || age > Drops.ageMillis(urgent.entityId()))) urgent = d;
			if (best == null) best = d; // nearest first
		}
		return urgent != null ? urgent : best;
	}

	/**
	 * The nearest standing cell (feet block) from which the drop is in pickup reach and not tried for it yet: its own
	 * column or one of the 8 around it, feet between {@link #BELOW} below and {@link #ABOVE} above the drop.
	 */
	private BlockPos spot(WorldView.Drop d) {
		int dx0 = (int) Math.floor(d.x()), dz0 = (int) Math.floor(d.z());
		List<BlockPos> done = tried.getOrDefault(d.entityId(), List.of());
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		int top = (int) Math.floor(d.y()) + 1, bottom = (int) Math.floor(d.y() - BELOW) - 1;
		for (int ox = -1; ox <= 1; ox++) {
			for (int oz = -1; oz <= 1; oz++) {
				int x = dx0 + ox, z = dz0 + oz;
				int feet = Hands.feetY(x, z, top, bottom, Integer.MIN_VALUE);
				if (feet == Integer.MIN_VALUE) continue;
				if (feet < d.y() - BELOW || feet > d.y() + ABOVE) continue;
				if (!climbable(x, feet, z)) continue;
				// horizontally the grown box reaches 1.3 from the body's middle
				double hx = Math.max(Math.abs(d.x() - (x + 0.5)), Math.abs(d.z() - (z + 0.5)));
				if (hx > 1.25) continue;
				BlockPos p = new BlockPos(x, feet, z);
				if (done.contains(p)) continue;
				double dist = Math.hypot(x + 0.5 - BOT.getX(), z + 0.5 - BOT.getZ()) + Math.abs(feet - BOT.getY()) * 2;
				if (dist < bestDist) {
					bestDist = dist;
					best = p;
				}
			}
		}
		return best;
	}

	/**
	 * Whether a standing cell can be walked onto: at most one block above the floor's feet, or next to a column one
	 * block lower or level with it to step up from. The top of a lone column two or more blocks high is not (the
	 * walker would spend its whole path search on it and give up).
	 */
	private boolean climbable(int x, int feet, int z) {
		int floor = ctx.cell.standing(0).getY();
		if (feet <= floor + 1) return true;
		int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] o : sides) {
			int f = Hands.feetY(x + o[0], z + o[1], feet, feet - 1, Integer.MIN_VALUE);
			if (f != Integer.MIN_VALUE) return true;
		}
		return false;
	}

	/** Watches the walk to the current target; clears {@link #target} when it is taken or this cell is given up. */
	private void follow() {
		ticks++;
		if (gone(target)) {
			taken++;
			target = null;
			return;
		}
		boolean give = ticks > (dug.contains(target.entityId()) ? 3 * WALK_TICKS : WALK_TICKS);
		if (walk != null && walk.isDone()) {
			Walker.Result r = walk.getNow(null);
			if (r == null || r.outcome() != Walker.Outcome.ARRIVED) give = true;
			else if (++arrivedTicks > LINGER_TICKS) give = true;
		}
		if (give) {
			if (walk != null && !walk.isDone()) ctx.walker.cancel();
			walk = null;
			if (dug.contains(target.entityId())) Drops.abandon(target.entityId());
			target = null; // tries counts this cell; the next pick tries another one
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
		List<String> left = new ArrayList<>();
		for (WorldView.Drop d : WorldView.drops(min, max)) {
			String item = Hands.id(d.item());
			if (wanted != null && !wanted.contains(item)) continue;
			left.add(d.count() + " " + item + " at " + BlockPos.containing(d.x(), d.y(), d.z()).toShortString());
		}
		if (left.isEmpty()) LOG.info("Collector: {} drops taken, none left", taken);
		else LOG.warn("Collector: {} drops taken, {} left behind: {}", taken, left.size(), left);
		return Status.DONE;
	}

	/**
	 * Map columns (keys) to clear so the drops left behind come within reach: no drop is given up (every block goes
	 * back to the depot). For each drop left in the sampled area:
	 * <ul>
	 * <li>under a block of its own column (with airplace a block can float over a drop in a one-high gap): that column;
	 * <li>resting on built blocks (on top of a column too tall to reach from any cell around it): the columns it lies
	 * on (its own, or the next one whose top block's edge it lies on), so the drop falls once they are mined down;
	 * <li>on the floor but walled in by tall columns: the columns around it standing two or more blocks high.
	 * </ul>
	 * BuildPhase clears them down to the floor, collects again, and AUDIT builds them back.
	 */
	public java.util.Set<Integer> blockedColumns() {
		java.util.Set<Integer> out = new java.util.HashSet<>();
		var cell = ctx.cell;
		int floorFeet = cell.standing(0).getY();
		for (WorldView.Drop d : WorldView.drops(min, max)) {
			String item = Hands.id(d.item());
			if (wanted != null && !wanted.contains(item)) continue;
			if (item != null && !Hands.fits(item)) continue;          // no room: the depot first, not a cleared column
			int x = (int) Math.floor(d.x()), y = (int) Math.floor(d.y()), z = (int) Math.floor(d.z());
			boolean covered = false;
			for (int up = 1; up <= 4 && !covered; up++) covered = Hands.solid(x, y + up, z);
			if (covered) {
				if (cell.sampled(x, z)) out.add(plugin.kelvinlby.mapartist.build.plan.MapGeometry.key(cell.pixelX(x), cell.pixelY(z)));
				continue;
			}
			if (y > floorFeet) {
				// resting on built blocks: the columns it lies on, which need not be its own (an item is 0.25 wide and
				// often lies on the edge of the next column's top block, over an empty column of its own)
				int below = y - 1;
				for (int ox = -1; ox <= 1; ox++)
					for (int oz = -1; oz <= 1; oz++) {
						int bx = x + ox, bz = z + oz;
						boolean under = d.x() + ITEM_HALF > bx && d.x() - ITEM_HALF < bx + 1 && d.z() + ITEM_HALF > bz && d.z() - ITEM_HALF < bz + 1;
						if (under && Hands.solid(bx, below, bz) && cell.sampled(bx, bz))
							out.add(plugin.kelvinlby.mapartist.build.plan.MapGeometry.key(cell.pixelX(bx), cell.pixelY(bz)));
					}
				continue;
			}
			for (int ox = -1; ox <= 1; ox++)
				for (int oz = -1; oz <= 1; oz++) {
					if (ox == 0 && oz == 0 || !cell.sampled(x + ox, z + oz)) continue;
					int f = Hands.feetY(x + ox, z + oz, y + 5, y - 2, Integer.MIN_VALUE);
					if (f >= floorFeet + 2)
						out.add(plugin.kelvinlby.mapartist.build.plan.MapGeometry.key(cell.pixelX(x + ox), cell.pixelY(z + oz)));
				}
		}
		return out;
	}

	/** Drops in the box still lying there (after {@link #tick} finished): what COLLECT left behind. */
	public int left() {
		int n = 0;
		for (WorldView.Drop d : WorldView.drops(min, max)) if (wanted == null || wanted.contains(Hands.id(d.item()))) n++;
		return n;
	}

	@Override
	public void abort() {
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		walk = null;
		target = null;
		done = true;
	}

	@Override
	public boolean atSafePoint() {
		return target == null;
	}
}
