package plugin.kelvinlby.mapartist.build.edit;

import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.Items;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;
import plugin.kelvinlby.mapartist.build.plan.MapGeometry;
import plugin.kelvinlby.mapartist.build.plan.Surface;
import plugin.kelvinlby.mapartist.interact.BlockBreaker;
import plugin.kelvinlby.mapartist.interact.BreakEngine;
import plugin.kelvinlby.mapartist.interact.Faces;
import plugin.kelvinlby.mapartist.interact.PlaceEngine;
import plugin.kelvinlby.mapartist.interact.Sight;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.interact.BlockPlacer;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;

import static com.zenith.Globals.BOT;
import static com.zenith.feature.player.World.getBlockStateId;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * EDIT of one load (build-state-machine.md §5.3): for each column in order, mine from the top down, place supports
 * bottom-up (filler first: dirt from dug ground, then the filler item, then only colors with a surplus), place the
 * color last, always clicking the UP face of the block below. Never places a NONE-color block. Walks into the band
 * from the south as the north part gets done (Walker with mine/place on). Safe point between columns.
 * Counts placed/mined in {@code record.counters}. FAILED with missingItem when a needed block is not carried
 * (the machine goes back to the depot); "inventory full" when mining has no free slot (finish the column first).
 *
 * <p>Every step is re-derived from the world: the column is read ({@link WorldView#at}), the next block to mine or
 * place is chosen, the bot walks to a standing cell south of it when the click is out of reach or blocked, clicks, and
 * waits for the chunk cache to show the change. A step that keeps failing skips the column; AUDIT catches it.
 *
 * <p><b>Rollbacks.</b> The server may undo a change late (lag, an anticheat setback): every change stays on a watch list
 * for {@link #WATCH_TICKS}. A revert in the column being edited needs nothing (its next step is read from the world);
 * a revert in a column already finished queues that column again. The editor reports DONE only once the watch list
 * is empty.
 *
 * <p><b>Engines.</b> Blocks are broken by {@link BreakEngine} and placed by {@link PlaceEngine}, which follow the
 * agent's engine settings ({@code config.engine}). The editor hands them the op's block plus candidates from the
 * columns ahead: lower blocks of this column and the tops of the next ones to break in the same tick when the tool is
 * instant, the next columns' placements to send in the same tick in printer mode. Every extra change is watched like
 * any other. A falling block that would fall (air placing) gets a support under it first.
 *
 * <p><b>Printer sweep</b> ({@code engine.rotationPlace} off). Placing needs no turn and no stop, so placements are not
 * steps of a column: every tick (walking, planning) the sweep hands the place engine every placement of the load in
 * reach, nearest first, and the engine sends as many as its rate allows. The column loop only moves the bot: a column
 * whose next step is a placement the sweep can send (or has sent) is left to the sweep at once ("trailing") and the
 * loop goes on to the next column, keeping the walk under way when its stand also reaches the next one, so the bot
 * places as it walks. Mining stays a stop-and-mine step. Blocks at the bot's feet or head height are only placed north
 * of it and off the walker's route, so the sweep never walls in its own path. While a trailing placement is about to
 * fall out of reach unsent the walk is held back a tick. Errors are fixed where they are found: a placement not shown
 * in time, one reverted, or one of the wrong color puts its column back in reach of the sweep, or, when the sweep cannot
 * fix it (out of reach, a block to mine, refused 3 times), right after the current column for the column loop. A load
 * is done once every column, trailing ones included, matches and the watch list is empty.
 */
public final class ColumnEditor implements Activity {
	/** Ops (blocks mined or placed) one column may take before it is skipped. */
	private static final int MAX_OPS = 24;
	/** Failed clicks, walks or confirmations per column before it is skipped. */
	private static final int MAX_FAILS = 4;
	/** Ticks to wait for a placement to show before clicking again; clicks per placement attempt. */
	private static final int PLACE_WAIT = 10, PLACE_CLICKS = 3;
	/** Walks to standing cells one column may take. */
	private static final int MAX_WALKS = 6;
	private static final int MAX_DEAD_WALKS = 3;
	/** Ticks a walk to a standing cell may take. */
	private static final int WALK_TICKS = 600;
	/** Reach kept in hand when choosing a standing cell (the walker rests within its block, not exactly in the middle). */
	private static final double REACH_MARGIN = 0.35;

	/** Ticks a change stays watched for a late revert. */
	private static final int WATCH_TICKS = 40;
	/** Ticks a burst break may take to show before it counts as refused. */
	private static final int BURST_SHOW_TICKS = 20;
	/** Columns ahead searched for extra breaks and placements; requeues of one column before it is left to AUDIT. */
	private static final int LOOKAHEAD = 8, MAX_REQUEUES = 3;
	/** Printer sweep: columns ahead it takes placements from; sends of one block before it is left to the column loop. */
	private static final int SWEEP_LOOKAHEAD = 32, MAX_SWEEP_TRIES = 3;
	/** Printer sweep: columns the loop may leave to the sweep in one tick; ticks a trailing column may be out of the sweep's reach. */
	private static final int LEAVE_PER_TICK = 16, TRAIL_GRACE = 5;
	/** Printer sweep: reach kept in hand for a placement to count as the sweep's (the bot may be moving). */
	private static final double SWEEP_MARGIN = 0.3;
	/** Printer sweep: ticks a new walk may wait for trailing placements the bot can still send from where it stands. */
	private static final int DRAIN_MAX = 40;
	/** Ticks between checks of the columns already passed; how far beyond reach they are checked. */
	private static final int PASSED_EVERY = 10;
	private static final double PASSED_RANGE = 2;
	/** Printer sweep: ticks a trailing column may go without a placement of its showing before it is put back. */
	private static final int TRAIL_STALL = 100;
	/** Printer sweep: the walk is held back while an unsent trailing placement is this close to the edge of reach. */
	private static final double BRAKE_EDGE = 1.0;

	private enum Phase { PLAN, WALK, MINE, PLACE, DONE, FAILED }

	/** A change to watch: a block mined (or placed) at pos for column key; shown once the cache showed it. */
	private static final class Watch {
		final BlockPos pos;
		final boolean mine;
		final int key;
		final long born;
		/** The map color the placed block must show (-1: any). */
		final int expect;
		boolean shown, counted;

		Watch(BlockPos pos, boolean mine, int key, long born, boolean shown) {
			this(pos, mine, key, born, shown, -1);
		}

		Watch(BlockPos pos, boolean mine, int key, long born, boolean shown, int expect) {
			this.pos = pos;
			this.mine = mine;
			this.key = key;
			this.born = born;
			this.shown = shown;
			this.expect = expect;
		}
	}

	private final List<Watch> watch = new ArrayList<>();
	private final Map<Integer, ColumnEdit> byKey = new HashMap<>();
	private final Map<Integer, Integer> requeues = new HashMap<>();
	private long tickCount;
	private int burstBreaks, burstPlaces, burstRefused, reverts;
	/** Printer sweep counters: placements sent, columns left to it, columns put back, ticks the walk was held, wrong blocks. */
	private int sweepSent, left, putBack, brakes, wrong, missed;
	private boolean reported;

	private record Op(boolean mine, BlockPos pos, String item) {}

	private final BuildContext ctx;
	private final Cell cell;
	private final List<ColumnEdit> edits;
	private final Set<Integer> pending = new HashSet<>();
	private final Set<Integer> edited = new HashSet<>();
	/** Columns queued again {@link #MAX_REQUEUES} times: left to AUDIT. */
	private final Set<Integer> givenUp = new HashSet<>();
	private final Walker.Options walkOptions;
	private final int[] rotate = {0};
	private final BreakEngine breaker;
	private final PlaceEngine placer;
	private Predicate<String> surplus;
	private Map<String, Integer> demand;
	/** Printer placing ({@code engine.rotationPlace} off): the sweep places, the column loop moves (class doc). */
	private final boolean printer;
	/** Printer sweep: columns left to it, in the order left, until they match. */
	private final Map<Integer, ColumnEdit> trailing = new java.util.LinkedHashMap<>();
	/** Printer sweep: per trailing column, ticks in a row the sweep could not place its next block. */
	private final Map<Integer, Integer> trailLost = new HashMap<>();
	/** Printer sweep: per trailing column, the tick it was left or last had a placement show. */
	private final Map<Integer, Long> trailSince = new HashMap<>();
	/** Printer sweep: sends per block. */
	private final Map<BlockPos, Integer> sweepTries = new HashMap<>();
	/** Printer sweep: cells (x, z as BlockPos.asLong(x, 0, z)) of the walker's route this tick. */
	private final Set<Long> route = new HashSet<>();
	private long lastStage;
	/** Printer sweep: ticks the next walk has waited for the trailing placements (reset when a walk starts). */
	private int drainTicks;

	private int index;
	private Phase phase = Phase.PLAN;
	private String failure, missing;
	private boolean fullAfterColumn;

	// The column being edited
	private boolean touched;
	private int ops, fails, walks;
	private final Set<Long> badStands = new HashSet<>();

	// The op under way
	private Op op;
	private int ticks, clicks;
	private CompletableFuture<Walker.Result> walk;
	/** The stand the walk under way goes to: feet block x, y, z. */
	private int goalX, goalY, goalZ;

	public ColumnEditor(BuildContext ctx, List<ColumnEdit> edits) {
		this.ctx = ctx;
		this.cell = ctx.cell;
		this.edits = new ArrayList<>(edits);
		for (ColumnEdit e : edits) {
			pending.add(e.key());
			byKey.put(e.key(), e);
		}
		Set<Block> scaffold = new LinkedHashSet<>();
		scaffold.add(BlockRegistry.DIRT);
		Block filler = Hands.block(ctx.task.filler);
		if (filler != null) scaffold.add(filler);
		// no scaffolding: a block placed to get somewhere outside the map is one the recycling never sees (the lab's lane
		// kept resin blocks); walks may still mine their way (AUDIT rebuilds what they touch)
		this.walkOptions = new Walker.Options(Mode.BALANCED, true, false, false, false, Set.of(), Set.of(), false, 10_000, true);
		this.surplus = this::defaultSurplus;
		this.breaker = new BreakEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY);
		this.placer = new PlaceEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY, cell.airplace());
		this.printer = !PlaceEngine.manual();
	}

	/**
	 * Replaces the test for "this color has a surplus and may be buried as a support" (§5.3). The default: carried stock
	 * above the planner's remaining demand (this trip and later) plus one stack. The machine may pass one that counts
	 * chest stock too.
	 */
	public ColumnEditor surplus(Predicate<String> test) {
		this.surplus = test;
		return this;
	}

	/** Columns not finished yet (for resuming after an interrupt: a new editor gets these). */
	public List<ColumnEdit> remaining() {
		List<ColumnEdit> out = new ArrayList<>();
		Set<Integer> keys = new HashSet<>();
		for (ColumnEdit e : trailing.values()) if (keys.add(e.key())) out.add(e);
		for (ColumnEdit e : edits.subList(Math.min(index, edits.size()), edits.size())) if (keys.add(e.key())) out.add(e);
		return out;
	}

	@Override
	public Status tick() {
		if (phase == Phase.FAILED) return Status.FAILED;
		tickCount++;
		try {
			checkWatch();
			if (phase == Phase.DONE) {
				if (!watch.isEmpty()) return Status.RUNNING;
				if (!reported) {
					reported = true;
					LOG.info("ColumnEditor: load done in {} ticks: {} burst breaks, {} burst placements ({} refused), {} reverts{}{}", tickCount, burstBreaks, burstPlaces, burstRefused, reverts,
						printer ? String.format("; printer sweep: %d sent, %d columns left to it, %d put back, %d wrong blocks, %d ticks held", sweepSent, left, putBack, wrong, brakes) : "",
						missed > 0 ? String.format("; %d passed columns found wrong and fixed", missed) : "");
				}
				return Status.DONE;
			}
			if (Hands.deselectMap(this)) return Status.RUNNING;
			if (printer) checkTrailing();
			if (tickCount % PASSED_EVERY == 0) checkPassed();
			step();
			if (printer && (phase == Phase.PLAN || phase == Phase.WALK)) sweep();
		} catch (Exception e) {
			LOG.error("ColumnEditor: tick failed", e);
			fail("error: " + e, null);
		}
		return phase == Phase.DONE && watch.isEmpty() ? Status.DONE : phase == Phase.FAILED ? Status.FAILED : Status.RUNNING;
	}

	// Rollback watch

	private void checkWatch() {
		for (Iterator<Watch> it = watch.iterator(); it.hasNext(); ) {
			Watch w = it.next();
			boolean holds = w.mine ? BlockBreaker.broken(w.pos) : BlockPlacer.placed(w.pos);
			if (!w.shown) {
				if (holds) {
					w.shown = true;
					if (trailSince.containsKey(w.key)) trailSince.put(w.key, tickCount);
					if (w.expect >= 0) {
						Integer c = WorldView.mapColor(WorldView.block(w.pos));
						if (c != null && c != w.expect) {
							// the server placed another block (a slot changed under the printer): mined and placed again
							it.remove();
							wrong++;
							reverted(w, "wrong block " + WorldView.block(w.pos));
							continue;
						}
					}
					count(w, 1);
				} else if (tickCount - w.born > BURST_SHOW_TICKS) {
					it.remove();
					burstRefused++;
					reverted(w, w.mine ? "burst break refused" : "burst placement refused");
				}
				continue;
			}
			if (!holds) {
				it.remove();
				count(w, -1);
				reverts++;
				reverted(w, (w.mine ? "break" : "placement") + " reverted");
			} else if (tickCount - w.born > WATCH_TICKS) {
				it.remove();
			}
		}
	}

	private void count(Watch w, int d) {
		if (d > 0 == w.counted) return;
		w.counted = d > 0;
		if (w.mine) ctx.record.counters.mined += d;
		else ctx.record.counters.placed += d;
	}

	/**
	 * A watched change did not hold. The current column needs nothing (its next step is read from the world), nor does a
	 * trailing one (the sweep places it again, or {@link #checkTrailing} puts it back); a column already finished is
	 * queued again right after the current one, so it is fixed while the bot is still near.
	 */
	private void reverted(Watch w, String why) {
		boolean current = index < edits.size() && edits.get(index).key() == w.key;
		boolean again = !current && !trailing.containsKey(w.key) && edited.contains(w.key);
		LOG.info("ColumnEditor: {} at {}{}", why, w.pos.toShortString(), again ? ", column queued again" : "");
		if (again) requeue(byKey.get(w.key));
	}

	/**
	 * Columns already passed are checked again while the bot is near them (every {@link #PASSED_EVERY} ticks, within
	 * reach plus {@link #PASSED_RANGE}): one that does not match - a block missing (never sent, refused unseen, gone
	 * after its watch) or of the wrong color - is fixed at once, like a watched change that failed: by the sweep when
	 * its next block is a placement it can send, else right after the current column.
	 */
	private void checkPassed() {
		if (edited.isEmpty()) return;
		Vec3 eyes = eyes();
		double range = Rotations.reach() + PASSED_RANGE;
		for (int key : List.copyOf(edited)) {
			ColumnEdit e = byKey.get(key);
			// dead columns are only recycling, and one out of reach is left on purpose (AUDIT skips them too)
			if (e == null || e.dead() || givenUp.contains(key) || trailing.containsKey(key) || pending.contains(key)) continue;
			int px = MapGeometry.px(key), py = MapGeometry.py(key);
			BlockPos top = cell.surface(px, py, e.want().level());
			if (eyes.distanceTo(Vec3.atCenterOf(top)) > range) continue;
			Surface s = ctx.world.at(px, py);
			if (s == null || matches(e, s)) continue;
			boolean underWay = false;
			for (Watch w : watch) underWay |= w.key == key && !w.shown;
			if (underWay) continue;
			missed++;
			LOG.info("ColumnEditor: passed column {},{} wrong (level {} color {}, want {} {}), fixing", px, py, s.level(), s.color(),
				e.want().level(), e.want().any() ? "any" : e.want().color());
			Op o = printer ? sweepOp(e) : null;
			if (o != null && !o.mine() && sweepable(o) && requeues.getOrDefault(key, 0) < MAX_REQUEUES) {
				requeues.merge(key, 1, Integer::sum);
				trailing.put(key, e);
				trailLost.remove(key);
				trailSince.put(key, tickCount);
			} else {
				requeue(e);
			}
		}
	}

	/** Queues a column again right after the current one (at most {@link #MAX_REQUEUES} times, then it is left to AUDIT). */
	private void requeue(ColumnEdit e) {
		if (e == null) return;
		trailing.remove(e.key());
		trailLost.remove(e.key());
		trailSince.remove(e.key());
		if (requeues.merge(e.key(), 1, Integer::sum) > MAX_REQUEUES) {
			givenUp.add(e.key());
			LOG.info("ColumnEditor: column {},{} left to AUDIT", MapGeometry.px(e.key()), MapGeometry.py(e.key()));
			return;
		}
		edits.add(Math.min(index + 1, edits.size()), e);
		pending.add(e.key());
		edited.remove(e.key());
		if (phase == Phase.DONE) phase = Phase.PLAN;
	}

	private boolean watching(BlockPos pos) {
		for (Watch w : watch) if (w.pos.equals(pos)) return true;
		return false;
	}

	/** The change at pos went through (shown in the cache): counted, watched, on to the next step. */
	private void changed() {
		int key = edits.get(index).key();
		Watch w = new Watch(op.pos(), op.mine(), key, tickCount, true);
		count(w, 1);
		watch.add(w);
		op = null;
		phase = Phase.PLAN;
	}

	@Override
	public String failure() {
		return failure;
	}

	@Override
	public String missingItem() {
		return missing;
	}

	@Override
	public void abort() {
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		walk = null;
		if (phase != Phase.DONE && phase != Phase.FAILED) {
			phase = Phase.FAILED;
			failure = "aborted";
		}
	}

	@Override
	public boolean atSafePoint() {
		return phase == Phase.DONE || phase == Phase.FAILED || phase == Phase.PLAN && !touched;
	}

	// Steps

	private void step() {
		switch (phase) {
			case PLAN -> plan();
			case WALK -> walking();
			case MINE -> mining();
			case PLACE -> placing();
			default -> {
			}
		}
	}

	/** Columns that already match, skipped in one tick: a load lists every required column, most of them untouched. */
	private static final int SKIP_PER_TICK = 512;

	private void plan() {
		for (int n = 0; n < LEAVE_PER_TICK && phase == Phase.PLAN; n++) if (!planOne()) break;
	}

	/** One column's next step; true when the column was left to the printer sweep and the next one may be planned now. */
	private boolean planOne() {
		// skip loaded columns that already match without spending a tick on each (a 64-row trip lists thousands)
		for (int n = 0; n < SKIP_PER_TICK && index < edits.size() && !touched; n++) {
			ColumnEdit c = edits.get(index);
			Surface cs = ctx.world.at(MapGeometry.px(c.key()), MapGeometry.py(c.key()));
			if (cs == null || !matches(c, cs)) break;
			nextColumn(null);
		}
		if (index >= edits.size()) {
			// the trailing columns are the sweep's until they match or are put back
			if (trailing.isEmpty()) phase = Phase.DONE;
			return false;
		}
		ColumnEdit e = edits.get(index);
		int px = MapGeometry.px(e.key()), py = MapGeometry.py(e.key());
		Surface s = ctx.world.at(px, py);
		if (s == null) {
			// Not loaded: walk toward it
			if (printer && walk != null && !walk.isDone()) {
				phase = Phase.WALK; // the walk under way brings it into view
				return false;
			}
			if (!walkToward(px, py, null)) nextColumn("not loaded");
			return false;
		}
		Op next = nextOp(e, px, py, s, false);
		if (phase == Phase.FAILED) return false;
		if (next == null) {
			nextColumn(null);
			return true;
		}
		if (printer && !next.mine()) return planPlacement(e, px, py, supported(next));
		if (++ops > MAX_OPS) {
			nextColumn("too many steps");
			return false;
		}
		if (next.mine()) {
			int state = getBlockStateId(next.pos().getX(), next.pos().getY(), next.pos().getZ());
			if (States.destroySpeed(state) < 0) {
				nextColumn("unbreakable block at " + next.pos().toShortString());
				return false;
			}
			String drop = Hands.drop(WorldView.block(next.pos()));
			if (!Hands.fits(drop)) {
				if (!touched) {
					fail("inventory full", null);
					return false;
				}
				// Mid-column: the drop stays on the ground for COLLECT; stop after this column
				fullAfterColumn = true;
			}
		}
		op = next;
		if (printer && walkReaches(op)) {
			// the walk under way ends in reach: mine once there
			ops--;
			phase = Phase.WALK;
			return false;
		}
		if (reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			if (walk != null && !walk.isDone()) {
				ctx.walker.cancel();
				walk = null;
			}
			start(op.mine() ? Phase.MINE : Phase.PLACE);
			return false;
		}
		ops--; // Walking is not a step of the column
		if (!walkToward(px, py, op)) nextColumn("no standing cell in reach");
		return false;
	}

	/**
	 * Printer: a column whose next step is a placement. Left to the sweep when it has sent it or can send it now;
	 * else the bot walks (or keeps walking) to where it can; a block the sweep keeps failing on is placed by the column
	 * loop the manual way once the bot stands.
	 */
	private boolean planPlacement(ColumnEdit e, int px, int py, Op o) {
		if (o == null) return false; // failed: no support carried
		if (watchingPending(o.pos()) || sweepable(o)) {
			leave(e);
			return true;
		}
		op = o;
		boolean walking = walk != null && !walk.isDone();
		if (walking && walkReaches(o)) {
			phase = Phase.WALK;
			return false;
		}
		if (!walking && reachable(o, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			// in reach but not the sweep's (refused too often, or at body height beside the bot): placed the manual way
			if (++ops > MAX_OPS) {
				nextColumn("too many steps");
				return false;
			}
			start(Phase.PLACE);
			return false;
		}
		if (!walkToward(px, py, o)) nextColumn("no standing cell in reach");
		return false;
	}

	/** The block of a carried stack counting as the item key (hotbar first), or null. */
	private static Block carriedBlock(String key) {
		for (int slot = Inventory.HOTBAR + 8; slot >= Inventory.MAIN_START; slot--) {
			String id = Hands.itemId(plugin.kelvinlby.mapartist.interact.Hotbar.stack(slot));
			if (id != null && key.equals(Items.key(id))) return Hands.block(id);
		}
		return Hands.block(key);
	}

	/** A column left to the sweep: on to the next one, the walk kept going. */
	private void leave(ColumnEdit e) {
		trailing.put(e.key(), e);
		trailLost.remove(e.key());
		trailSince.put(e.key(), tickCount);
		left++;
		walks = 0;
		drainTicks = 0;
		nextColumn(null);
	}

	/** The op itself, or for a falling block over air the support to place under it first (null when none is carried: failed). */
	private Op supported(Op o) {
		BlockPos support = PlaceEngine.supportFor(o.pos(), carriedBlock(o.item()));
		if (support == null) return o;
		String item = support();
		if (item == null) {
			fail("no support block carried", ctx.task.filler);
			return null;
		}
		return new Op(false, support, item);
	}

	/**
	 * The next block to mine or place in the column, or null when it matches. Sets FAILED (missing item) when the block
	 * to place is not carried; with {@code peek} nothing is set and such a step is null too.
	 */
	private Op nextOp(ColumnEdit e, int px, int py, Surface s, boolean peek) {
		int h = e.dead() ? cell.floorLevel() : e.want().level();
		boolean any = e.dead() || e.want().any();
		if (e.dead()) {
			// recycling: every placed block comes out, a block sunk into the ground too; dirt goes back in the hole
			if (BuildPlanner.holdsPlaced(s, cell.airplace(), -1)) return new Op(true, cell.surface(px, py, s.level()), null);
			if (!refill(s)) return null;
			BlockPos hole = cell.surface(px, py, BuildPlanner.GROUND);
			return BlockPlacer.free(hole) ? new Op(false, hole, BuildPlanner.DIRT) : null;
		}
		if (s.level() > h) return new Op(true, cell.surface(px, py, s.level()), null);
		if (s.level() == h) {
			if (any || s.color() == e.want().color()) return null;
			return new Op(true, cell.surface(px, py, h), null);
		}
		// With airplace the block goes straight to its level; on the ground it is stacked one level at a time
		BlockPos target = cell.surface(px, py, cell.airplace() ? h : s.level() + 1);
		if (!BlockPlacer.free(target)) return new Op(true, target, null); // A NONE block (glass, a torch...) in the way
		// a block that dies under another (grass and mycelium to dirt, nylium to netherrack) comes out before anything
		// is placed on it, so it goes back to its chest whole; the ground's own block at level 1 is the platform's
		BlockPos below = target.below();
		int belowLevel = cell.level(below.getY());
		if ((cell.airplace() ? belowLevel >= 0 : belowLevel > BuildPlanner.GROUND) && BuildPlanner.diesCovered(WorldView.block(below)))
			return new Op(true, below, null);
		String item;
		if ((cell.airplace() || s.level() + 1 == h) && !any) {
			item = ctx.task.palette.get(e.want().color());
			if (item == null) {
				if (!peek) fail("no palette item for color " + e.want().color(), null);
				return null;
			}
			Integer color = WorldView.mapColor(item);
			if (color == null || color == 0) {
				if (!peek) fail("palette item " + item + " has no map color", null);
				return null;
			}
			if (Inventory.count(item) <= 0) {
				if (!peek) fail("missing " + item, item);
				return null;
			}
		} else {
			item = support();
			if (item == null) {
				if (!peek) fail("no support block carried", ctx.task.filler);
				return null;
			}
		}
		return new Op(false, target, item);
	}

	/** The support block to use (§5.3): dirt, then the filler, then a color with a surplus; null when none is carried. */
	private String support() {
		List<String> order = new ArrayList<>();
		order.add("minecraft:dirt");
		if (ctx.task.filler != null) order.add(Hands.id(ctx.task.filler));
		for (String item : order) if (placeable(item) && !falls(item) && Inventory.count(item) > 0) return item;
		for (String item : new LinkedHashSet<>(ctx.task.palette.values())) {
			String id = Hands.id(item);
			if (order.contains(id) || !placeable(id) || falls(id) || Inventory.count(id) <= 0) continue;
			if (surplus.test(id)) return id;
		}
		return null;
	}

	private final Map<String, Boolean> placeable = new HashMap<>();

	/** With air placing, a support must not fall itself (it would need one of its own). */
	private boolean falls(String item) {
		return cell.airplace() && PlaceEngine.falls(Hands.block(item));
	}

	/** A block item with a map color other than NONE. */
	private boolean placeable(String item) {
		return placeable.computeIfAbsent(item, i -> {
			Integer c = WorldView.mapColor(i);
			return c != null && c != 0;
		});
	}

	private boolean defaultSurplus(String item) {
		if (demand == null) {
			demand = Map.of();
			if (ctx.planner != null) {
				try {
					int from = Math.max(0, ctx.record.tripIndex);
					demand = ctx.planner.demand(from, Math.max(1, ctx.planner.trips().size() - from));
				} catch (RuntimeException e) {
					LOG.warn("ColumnEditor: no demand from the planner ({}), no color is used as support", e.toString());
					return false;
				}
			}
			if (demand.isEmpty() && ctx.planner == null) return false;
		}
		return Inventory.count(item) > Hands.get(demand, item) + 64;
	}

	// Printer sweep

	/**
	 * Whether a column meets its edit. A dead column: no placed block left in it (down to the floor, which with air
	 * placing is below level 1; on the ground, a ground block at level 1, or a hole when no dirt is carried to fill it).
	 */
	private boolean matches(ColumnEdit e, Surface s) {
		return e.dead() ? !BuildPlanner.holdsPlaced(s, cell.airplace(), -1) && !refill(s) : Audit.matches(e, s);
	}

	/** Whether a dead column's hole (level 0) gets its dirt back: on the ground, while dirt is carried. */
	private boolean refill(Surface s) {
		return !cell.airplace() && s.level() == BuildPlanner.GROUND - 1 && Inventory.count(BuildPlanner.DIRT) > 0;
	}

	/** Whether a placement at pos is under way: sent and not shown yet. */
	private boolean watchingPending(BlockPos pos) {
		for (Watch w : watch) if (!w.shown && w.pos.equals(pos)) return true;
		return false;
	}

	private int tries(BlockPos pos) {
		Integer n = sweepTries.get(pos);
		return n == null ? 0 : n;
	}

	/** Whether the sweep can send this placement from where the bot is now. */
	private boolean sweepable(Op o) {
		if (o.mine() || tries(o.pos()) >= MAX_SWEEP_TRIES) return false;
		BlockPos p = o.pos();
		if (!BlockPlacer.free(p) || Sight.inBody(p)) return false;
		Vec3 eyes = eyes();
		if (eyes.distanceTo(hit(o, eyes)) > Rotations.reach() - SWEEP_MARGIN) return false;
		// on the ground the UP face of the block below is clicked: it must face the eyes
		if (!cell.airplace() && eyes.y() <= p.getY() + 0.05) return false;
		return sweepAllowed(p);
	}

	/** Feet block Y the last time the bot stood on the ground (a jump does not move the body-height band). */
	private int feet = Integer.MIN_VALUE;

	/**
	 * Whether a block may go into this cell without walling in the bot: anything above its head or below its feet; at
	 * feet or head height only north of the bot (behind it, the band is worked north to south) and off the walker's
	 * route.
	 */
	private boolean sweepAllowed(BlockPos p) {
		if (BOT.isOnGround() || feet == Integer.MIN_VALUE) feet = (int) Math.floor(BOT.getY() + 1e-3);
		return Sweep.allowed(p, feet, BOT.getZ(), route);
	}

	/** The walker's remaining route as cells, the body's width either side, for {@link #sweepAllowed}. */
	private void readRoute() {
		route.clear();
		if (walk == null || walk.isDone()) return;
		List<Vec3> pts = new ArrayList<>(ctx.walker.route());
		pts.addFirst(new Vec3(BOT.getX(), BOT.getY(), BOT.getZ()));
		pts.add(new Vec3(goalX + 0.5, goalY, goalZ + 0.5));
		route.addAll(Sweep.routeCells(pts));
	}

	/** The block the sweep would place next in a column, or null (matches, not loaded, a block to mine, no item). */
	private Op sweepOp(ColumnEdit c) {
		int px = MapGeometry.px(c.key()), py = MapGeometry.py(c.key());
		Surface s = ctx.world.at(px, py);
		if (s == null || matches(c, s)) return null;
		Op o = nextOp(c, px, py, s, true);
		if (o == null || o.mine()) return o;
		BlockPos support = PlaceEngine.supportFor(o.pos(), carriedBlock(o.item()));
		if (support == null) return o;
		String item = support();
		return item == null ? null : new Op(false, support, item);
	}

	/** The map color a placement must show: the column's color for its last block, else -1 (supports, references). */
	private int expect(ColumnEdit c, Op o) {
		if (c.dead() || c.want().any()) return -1;
		return o.pos().getY() == cell.surfaceY(c.want().level()) ? c.want().color() : -1;
	}

	/**
	 * Trailing columns: done once they match; put back right after the current column when the sweep has had no
	 * placement of theirs to send for {@link #TRAIL_GRACE} ticks (out of reach, a block to mine, refused too often).
	 */
	private void checkTrailing() {
		if (trailing.isEmpty()) return;
		for (ColumnEdit c : List.copyOf(trailing.values())) {
			int px = MapGeometry.px(c.key()), py = MapGeometry.py(c.key());
			Surface s = ctx.world.at(px, py);
			if (s != null && matches(c, s)) {
				trailing.remove(c.key());
				trailLost.remove(c.key());
				trailSince.remove(c.key());
				continue;
			}
			if (tickCount - trailSince.getOrDefault(c.key(), tickCount) > TRAIL_STALL) {
				// the sweep keeps it but nothing of it shows (no face the engine takes, its item kept out of the hotbar)
				LOG.info("ColumnEditor: column {},{} stalled in the sweep, queued again", px, py);
				putBack++;
				requeue(c);
				continue;
			}
			boolean underWay = false;
			for (Watch w : watch) underWay |= w.key == c.key() && !w.shown;
			Op o = underWay ? null : sweepOp(c);
			if (underWay || o != null && sweepable(o)) {
				trailLost.remove(c.key());
				continue;
			}
			if (trailLost.merge(c.key(), 1, Integer::sum) < TRAIL_GRACE) continue;
			LOG.info("ColumnEditor: column {},{} out of the sweep's reach unfinished, queued again", px, py);
			putBack++;
			requeue(c);
		}
	}

	/** A placement the sweep may send this tick, with its column and distance. */
	private record SweepItem(ColumnEdit column, Op op, double dist) {}

	/** Every placement of the trailing and the next columns the sweep can send now, nearest first. */
	private List<SweepItem> sweepItems() {
		readRoute();
		List<SweepItem> out = new ArrayList<>();
		Set<BlockPos> seen = new HashSet<>();
		List<ColumnEdit> cols = new ArrayList<>(trailing.values());
		int reached = cols.size();
		for (int j = index; j < edits.size() && j < index + SWEEP_LOOKAHEAD; j++) cols.add(edits.get(j));
		Vec3 eyes = eyes();
		for (int i = 0; i < cols.size(); i++) {
			ColumnEdit c = cols.get(i);
			Op o = sweepOp(c);
			if (o == null || o.mine() || watchingPending(o.pos()) || !seen.add(o.pos()) || !sweepable(o)) continue;
			// columns ahead of the loop get no block at body height yet: the loop leaves columns in its north-to-south
			// order, and a block placed early could stand in the way of the walks still to come
			if (i >= reached && Sweep.bodyHeight(o.pos(), feet)) continue;
			out.add(new SweepItem(c, o, eyes.distanceTo(Vec3.atCenterOf(o.pos()))));
		}
		out.sort(java.util.Comparator.comparingDouble(SweepItem::dist));
		return out;
	}

	/**
	 * One tick of the sweep: keeps the hotbar stocked with what is wanted nearby, hands the engine every placement in
	 * reach (nearest first), watches what went out, and holds the walk back while a trailing placement is about to fall
	 * out of reach unsent.
	 */
	private void sweep() {
		List<SweepItem> items = sweepItems();
		if (items.isEmpty()) return;
		stage(items);
		List<PlaceEngine.Request> reqs = new ArrayList<>(items.size());
		for (SweepItem it : items) reqs.add(request(it.op()));
		PlaceEngine.Result r = placer.tick(reqs.getFirst(), reqs.subList(1, reqs.size()));
		Set<BlockPos> sent = new HashSet<>(r.sent());
		for (SweepItem it : items) {
			if (!sent.contains(it.op().pos())) continue;
			watch.removeIf(w -> w.pos.equals(it.op().pos()));
			watch.add(new Watch(it.op().pos(), false, it.column().key(), tickCount, false, expect(it.column(), it.op())));
			sweepTries.merge(it.op().pos(), 1, Integer::sum);
			sweepSent++;
		}
		if (walk == null || walk.isDone()) return;
		double edge = Rotations.reach() - SWEEP_MARGIN - BRAKE_EDGE;
		for (SweepItem it : items) {
			if (sent.contains(it.op().pos()) || !trailing.containsKey(it.column().key()) || it.dist() < edge) continue;
			// about to leave it behind unsent: stand still this tick (above the walker's keys)
			Hands.submit(this, com.zenith.feature.player.Input.builder(), new Rotations.Rotation(BOT.getYaw(), BOT.getPitch()));
			brakes++;
			break;
		}
	}

	/** Moves the items wanted most by the sweep's placements into the block hotbar slots (at most every 4 ticks). */
	private void stage(List<SweepItem> items) {
		if (tickCount - lastStage < 4) return;
		Map<String, Integer> want = new HashMap<>();
		for (SweepItem it : items) want.merge(it.op().item(), 1, Integer::sum);
		if (op != null && !op.mine() && op.item() != null) want.merge(op.item(), 1, Integer::sum);
		if (Hands.stage(this, want, ctx.settings.tools)) lastStage = tickCount;
	}

	// Reach and standing cells

	private static Vec3 eyes() {
		return Rotations.eyes();
	}

	/**
	 * The point a click aims at: the block's middle to mine; to place, the middle of the support's UP face, or with airplace
	 * (airplace) the middle of the target's own face toward the eyes.
	 */
	private Vec3 hit(Op op, Vec3 eyes) {
		if (op.mine()) return BlockBreaker.point(op.pos());
		if (cell.airplace()) return Faces.middle(op.pos(), Faces.toward(op.pos(), eyes));
		return Vec3.atCenterOf(op.pos()).add(0, -0.5, 0);
	}

	/** Whether the op can be clicked from these eyes with the feet at (fx, fy, fz). */
	private boolean reachable(Op op, Vec3 eyes, double fx, double fy, double fz) {
		BlockPos pos = op.pos();
		// Never inside or on the column being edited
		if ((int) Math.floor(fx) == pos.getX() && (int) Math.floor(fz) == pos.getZ()) return false;
		Vec3 hit = hit(op, eyes);
		if (eyes.distanceTo(hit) > Rotations.reach() - 0.05) return false;
		if (op.mine()) return Sight.clear(eyes, hit, pos);
		if (cell.airplace()) {
			// airplace: any face in reach and in sight, the block clear of the body
			AABB body = new AABB(fx - 0.3, fy, fz - 0.3, fx + 0.3, fy + 1.8, fz + 0.3);
			if (body.intersects(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1))) return false;
			return Sight.clear(eyes, hit, pos);
		}
		// The UP face is clicked from above only
		if (hit.y() > eyes.y() - 0.1) return false;
		AABB body = new AABB(fx - 0.3, fy, fz - 0.3, fx + 0.3, fy + 1.8, fz + 0.3);
		if (body.intersects(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1))) return false;
		return Sight.clear(eyes, hit, pos, pos.below());
	}

	/**
	 * Starts a walk to the best standing cell for the op (or, with no op, a cell south of the column). Returns false when
	 * there is none left to try.
	 */
	private boolean walkToward(int px, int py, Op op) {
		if (fails >= MAX_FAILS || walks >= MAX_WALKS) return false;
		// a dead column is only recycling: a few walks toward it, no more (one out of reach stays marked standing and is
		// tried again next trip)
		if (index < edits.size() && edits.get(index).dead() && walks >= MAX_DEAD_WALKS) return false;
		int tx = cell.blockX(px), tz = cell.blockZ(py);
		int top = cell.surfaceY(5), bottom = cell.surfaceY(-1);
		double best = Double.MAX_VALUE;
		int bx = 0, bz = 0;
		boolean found = false;
		for (int dz = -3; dz <= 3; dz++) {
			for (int dx = -3; dx <= 3; dx++) {
				if (dx == 0 && dz == 0) continue;
				int x = tx + dx, z = tz + dz;
				long key = BlockPos.asLong(x, 0, z);
				if (badStands.contains(key)) continue;
				int feet = Hands.feetY(x, z, top, bottom, cell.standing(0).getY());
				double fx = x + 0.5, fz = z + 0.5;
				Vec3 eyes = new Vec3(fx, feet + Hands.EYES, fz);
				if (op != null) {
					if (!reachable(op, eyes, fx, feet, fz)) continue;
					if (eyes.distanceTo(hit(op, eyes)) > Rotations.reach() - REACH_MARGIN) continue;
				} else if (dz < 1 || Math.abs(dx) > 1) continue;
				double score = penalty(x, z, dz) * 4 + Math.hypot(fx - BOT.getX(), fz - BOT.getZ()) * 0.5;
				if (printer && op != null && !op.mine()) score -= coverage(eyes, x, z);
				if (score < best) {
					best = score;
					bx = x;
					bz = z;
					found = true;
				}
			}
		}
		if (!found) return false;
		if (printer && draining()) return true; // the walk starts once the sweep has sent what it can from here
		drainTicks = 0;
		badStands.add(BlockPos.asLong(bx, 0, bz)); // Tried once: a failed or useless walk there is not repeated
		walks++;
		goalX = bx;
		goalZ = bz;
		goalY = Hands.feetY(bx, bz, top, bottom, cell.standing(0).getY());
		walk = ctx.walker.walkTo(bx, null, bz, walkOptions);
		ticks = 0;
		phase = Phase.WALK;
		return true;
	}

	/**
	 * Printer: whether a new walk should wait (at most {@link #DRAIN_MAX} ticks) because a trailing column still has a
	 * placement the sweep can send from here: walking off first would leave it behind, or put it on the route.
	 */
	private boolean draining() {
		if (trailing.isEmpty() || drainTicks >= DRAIN_MAX) return false;
		for (ColumnEdit c : trailing.values()) {
			Op o = sweepOp(c);
			if (o != null && !o.mine() && !watchingPending(o.pos()) && sweepable(o)) {
				drainTicks++;
				return true;
			}
		}
		return false;
	}

	/**
	 * Printer: how many placements of the next columns a stand reaches (each worth a block of walking), so the walk
	 * goes where the sweep has the most to place.
	 */
	private double coverage(Vec3 eyes, int x, int z) {
		int n = 0;
		for (int j = index + 1; j < edits.size() && j < index + LOOKAHEAD * 2; j++) {
			ColumnEdit c = edits.get(j);
			BlockPos p = cell.surface(MapGeometry.px(c.key()), MapGeometry.py(c.key()), c.dead() ? cell.floorLevel() : c.want().level());
			if (c.dead() || p.getZ() >= z) continue;
			if (eyes.distanceTo(Vec3.atCenterOf(p)) <= Rotations.reach() - SWEEP_MARGIN - REACH_MARGIN) n++;
		}
		return n;
	}

	/** Whether the walk under way ends where the op can be clicked. */
	private boolean walkReaches(Op o) {
		if (walk == null || walk.isDone()) return false;
		Vec3 eyes = new Vec3(goalX + 0.5, goalY + Hands.EYES, goalZ + 0.5);
		return reachable(o, eyes, goalX + 0.5, goalY, goalZ + 0.5) && eyes.distanceTo(hit(o, eyes)) <= Rotations.reach() - REACH_MARGIN;
	}

	/**
	 * Standing preference: south of the column (where nothing is built yet), then beside it, then north; off the lane;
	 * off columns of this load (above all off columns already edited, which the bot must not step on).
	 */
	private int penalty(int x, int z, int dz) {
		int p = dz > 0 ? 0 : dz == 0 ? 3 : 8;
		if (x == cell.centerX()) p += 2;
		if (cell.sampled(x, z)) {
			int key = MapGeometry.key(cell.pixelX(x), cell.pixelY(z));
			if (edited.contains(key)) p += 6;
			else if (pending.contains(key)) p += 1;
		}
		return p;
	}

	private void walking() {
		ticks++;
		if (walk == null) {
			phase = Phase.PLAN;
			return;
		}
		if (!walk.isDone() && ticks > WALK_TICKS) {
			ctx.walker.cancel();
			walk = null;
			fails++;
			phase = Phase.PLAN;
			return;
		}
		if (printer && !walk.isDone() && index < edits.size()) {
			ColumnEdit e = edits.get(index);
			if (op != null && !op.mine() && !BlockPlacer.free(op.pos()) && !watchingPending(op.pos())) {
				// the sweep placed it already: plan again (the walk goes on unless the next column wants another)
				phase = Phase.PLAN;
				return;
			}
			if (op == null) {
				// walking toward a column out of view: plan it once it is
				if (ctx.world.at(MapGeometry.px(e.key()), MapGeometry.py(e.key())) != null) phase = Phase.PLAN;
				return;
			}
			if (!op.mine() && (watchingPending(op.pos()) || sweepable(op))) {
				// in the sweep's reach on the way: on to the next column, the walk goes on
				leave(e);
				return;
			}
		}
		if (!walk.isDone()) return;
		Walker.Result r = walk.getNow(null);
		walk = null;
		if (r == null || r.outcome() != Walker.Outcome.ARRIVED) {
			fails++;
			LOG.info("ColumnEditor: walk failed ({})", r == null ? "?" : r.message());
		}
		phase = Phase.PLAN;
	}

	private void start(Phase p) {
		// a change of ours to this block again is not a revert
		watch.removeIf(w -> w.pos.equals(op.pos()));
		phase = p;
		ticks = 0;
		clicks = 0;
		touched = true;
	}

	// Mining and placing

	private void mining() {
		BlockPos pos = op.pos();
		ticks++;
		if (BlockBreaker.broken(pos)) {
			changed();
			return;
		}
		if (!reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			phase = Phase.PLAN;
			return;
		}
		BreakEngine.Result r = breaker.tick(pos, this::toolAllowed, BreakEngine.perTick() > 1 ? breakCandidates() : List.of(),
			p -> !watching(p) && Hands.fits(Hands.drop(WorldView.block(p))));
		if (r.status() == BreakEngine.Status.NO_TOOL) {
			nextColumn("cannot mine " + WorldView.block(pos));
			return;
		}
		if (ticks > r.ticks() * 3 + 40) {
			opFailed("mining timed out at " + pos.toShortString());
			return;
		}
		for (BlockPos extra : r.extra()) {
			watch.add(new Watch(extra, true, keyOf(extra), tickCount, false));
			burstBreaks++;
		}
	}

	/** A hotbar stack mining may use: the hand, or anything but the map and a tool worn down to its reserve. */
	private boolean toolAllowed(ItemStack st) {
		if (st == null) return true;
		String id = Hands.itemId(st);
		return id != null && !id.equals("minecraft:filled_map") && (Items.durability(st) < 0 || Items.durability(st) > ctx.settings.toolReserve);
	}

	/**
	 * Blocks the load mines anyway, for the break engine to take in the same tick: lower blocks of this column, then
	 * the blocks above the wanted level of the next columns, top first (one group per column).
	 */
	private List<List<BlockPos>> breakCandidates() {
		List<List<BlockPos>> groups = new ArrayList<>();
		for (int j = index; j < edits.size() && j < index + LOOKAHEAD; j++) {
			ColumnEdit c = edits.get(j);
			int px = MapGeometry.px(c.key()), py = MapGeometry.py(c.key());
			Surface s = ctx.world.at(px, py);
			if (s == null) continue;
			int h = c.dead() ? cell.floorLevel() : c.want().level();
			List<BlockPos> group = new ArrayList<>();
			for (int level = s.level(); level > h; level--) group.add(cell.surface(px, py, level));
			if (!group.isEmpty()) groups.add(group);
		}
		return groups;
	}

	/** The column key of a block of the cell. */
	private int keyOf(BlockPos pos) {
		return MapGeometry.key(cell.pixelX(pos.getX()), cell.pixelY(pos.getZ()));
	}

	/** Stacks that place an item (a palette key counts every block of its color), in a slot the edit may use. */
	private static Predicate<ItemStack> stacksOf(String item) {
		return st -> {
			String id = Hands.itemId(st);
			return id != null && !Inventory.protectedItem(id) && item.equals(Items.key(id));
		};
	}

	/** A place request for an op: against the block below on the ground, into the air with air placing. */
	private PlaceEngine.Request request(Op o) {
		return new PlaceEngine.Request(o.pos(), stacksOf(o.item()), cell.airplace() ? null : Direction.DOWN);
	}

	private void placing() {
		BlockPos target = op.pos();
		ticks++;
		if (BlockPlacer.placed(target)) {
			changed();
			return;
		}
		if (clicks > 0 && ticks < PLACE_WAIT) return; // Waiting for the server
		if (clicks >= PLACE_CLICKS) {
			opFailed("placement refused at " + target.toShortString());
			return;
		}
		if (ticks > PLACE_WAIT * (PLACE_CLICKS + 4)) {
			opFailed("could not place " + op.item());
			return;
		}
		// Manual placing holds the item; the printer only needs it in a block slot of the hotbar (it selects it itself)
		if (PlaceEngine.manual() || !Hands.inBlockHotbar(op.item(), ctx.settings.tools)) {
			int held = Hands.holdItem(this, op.item(), ctx.settings.tools, rotate);
			if (held < 0) {
				fail("missing " + op.item(), op.item());
				return;
			}
			if (held == 0) return;
		}
		if (!reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			phase = Phase.PLAN;
			return;
		}
		// printer: the sweep's placements in reach go in the same tick
		List<SweepItem> more = printer ? sweepItems() : List.of();
		more = new ArrayList<>(more);
		more.removeIf(it -> it.op().pos().equals(target));
		List<PlaceEngine.Request> reqs = new ArrayList<>();
		for (SweepItem it : more) reqs.add(request(it.op()));
		PlaceEngine.Result r = placer.tick(request(op), reqs);
		for (SweepItem it : more) {
			if (!r.sent().contains(it.op().pos())) continue;
			watch.removeIf(w -> w.pos.equals(it.op().pos()));
			watch.add(new Watch(it.op().pos(), false, it.column().key(), tickCount, false, expect(it.column(), it.op())));
			sweepTries.merge(it.op().pos(), 1, Integer::sum);
			burstPlaces++;
		}
		switch (r.status()) {
			case SENT -> {
				clicks++;
				ticks = 0;
			}
			case NO_ITEM -> fail("missing " + op.item(), op.item());
			case NO_FACE -> opFailed("nothing to place against at " + target.toShortString());
			case NEEDS_SUPPORT -> {
				// A falling block over air: a support goes under it first
				String item = support();
				if (item == null) {
					fail("no support block carried", ctx.task.filler);
					return;
				}
				if (++ops > MAX_OPS) {
					nextColumn("too many steps");
					return;
				}
				op = new Op(false, target.below(), item);
				start(Phase.PLACE);
			}
			default -> {
			}
		}
	}

	private void opFailed(String why) {
		LOG.info("ColumnEditor: {}", why);
		op = null;
		if (++fails >= MAX_FAILS) {
			nextColumn(why);
			return;
		}
		phase = Phase.PLAN;
	}

	/** Ends the current column (done, or skipped with a reason) and moves to the next. */
	private void nextColumn(String skipped) {
		if (index < edits.size()) {
			ColumnEdit e = edits.get(index);
			if (skipped != null) LOG.info("ColumnEditor: skipping column {},{} ({})", MapGeometry.px(e.key()), MapGeometry.py(e.key()), skipped);
			pending.remove(e.key());
			edited.add(e.key());
		}
		index++;
		touched = false;
		ops = 0;
		fails = 0;
		walks = 0;
		badStands.clear();
		op = null;
		phase = Phase.PLAN;
		if (fullAfterColumn) {
			fullAfterColumn = false;
			fail("inventory full", null);
		}
	}

	private void fail(String why, String item) {
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		walk = null;
		failure = why;
		missing = item;
		phase = Phase.FAILED;
		LOG.info("ColumnEditor: failed: {}", why);
	}
}
