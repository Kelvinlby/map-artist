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

	private enum Phase { PLAN, WALK, MINE, PLACE, DONE, FAILED }

	/** A change to watch: a block mined (or placed) at pos for column key; shown once the cache showed it. */
	private static final class Watch {
		final BlockPos pos;
		final boolean mine;
		final int key;
		final long born;
		boolean shown, counted;

		Watch(BlockPos pos, boolean mine, int key, long born, boolean shown) {
			this.pos = pos;
			this.mine = mine;
			this.key = key;
			this.born = born;
			this.shown = shown;
		}
	}

	private final List<Watch> watch = new ArrayList<>();
	private final Map<Integer, ColumnEdit> byKey = new HashMap<>();
	private final Map<Integer, Integer> requeues = new HashMap<>();
	private long tickCount;
	private int burstBreaks, burstPlaces, burstRefused, reverts;
	private boolean reported;

	private record Op(boolean mine, BlockPos pos, String item) {}

	private final BuildContext ctx;
	private final Cell cell;
	private final List<ColumnEdit> edits;
	private final Set<Integer> pending = new HashSet<>();
	private final Set<Integer> edited = new HashSet<>();
	private final Walker.Options walkOptions;
	private final int[] rotate = {0};
	private final BreakEngine breaker;
	private final PlaceEngine placer;
	private Predicate<String> surplus;
	private Map<String, Integer> demand;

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
		this.walkOptions = new Walker.Options(Mode.BALANCED, true, true, false, false, Set.copyOf(scaffold), Set.of(), false, 10_000, true);
		this.surplus = this::defaultSurplus;
		this.breaker = new BreakEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY);
		this.placer = new PlaceEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY, cell.airplace());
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
		return List.copyOf(edits.subList(Math.min(index, edits.size()), edits.size()));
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
					LOG.info("ColumnEditor: load done in {} ticks: {} burst breaks, {} burst placements ({} refused), {} reverts", tickCount, burstBreaks, burstPlaces, burstRefused, reverts);
				}
				return Status.DONE;
			}
			if (Hands.deselectMap(this)) return Status.RUNNING;
			step();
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

	/** A watched change did not hold: a column already finished is queued again (the current one re-reads the world). */
	private void reverted(Watch w, String why) {
		boolean current = index < edits.size() && edits.get(index).key() == w.key;
		LOG.info("ColumnEditor: {} at {}{}", why, w.pos.toShortString(), current || !edited.contains(w.key) ? "" : ", column queued again");
		if (current || !edited.contains(w.key)) return;
		ColumnEdit e = byKey.get(w.key);
		if (e == null || requeues.merge(w.key, 1, Integer::sum) > MAX_REQUEUES) return; // left to AUDIT
		edits.add(e);
		pending.add(w.key);
		edited.remove(w.key);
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
		// skip loaded columns that already match without spending a tick on each (a 64-row trip lists thousands)
		for (int n = 0; n < SKIP_PER_TICK && index < edits.size() && !touched; n++) {
			ColumnEdit c = edits.get(index);
			Surface cs = ctx.world.at(MapGeometry.px(c.key()), MapGeometry.py(c.key()));
			if (cs == null || !Audit.matches(c, cs)) break;
			nextColumn(null);
		}
		if (index >= edits.size()) {
			phase = Phase.DONE;
			return;
		}
		ColumnEdit e = edits.get(index);
		int px = MapGeometry.px(e.key()), py = MapGeometry.py(e.key());
		Surface s = ctx.world.at(px, py);
		if (s == null) {
			// Not loaded: walk toward it
			if (!walkToward(px, py, null)) nextColumn("not loaded");
			return;
		}
		Op next = nextOp(e, px, py, s, false);
		if (phase == Phase.FAILED) return;
		if (next == null) {
			nextColumn(null);
			return;
		}
		if (++ops > MAX_OPS) {
			nextColumn("too many steps");
			return;
		}
		if (next.mine()) {
			int state = getBlockStateId(next.pos().getX(), next.pos().getY(), next.pos().getZ());
			if (States.destroySpeed(state) < 0) {
				nextColumn("unbreakable block at " + next.pos().toShortString());
				return;
			}
			String drop = Hands.drop(WorldView.block(next.pos()));
			if (!Hands.fits(drop)) {
				if (!touched) {
					fail("inventory full", null);
					return;
				}
				// Mid-column: the drop stays on the ground for COLLECT; stop after this column
				fullAfterColumn = true;
			}
		}
		op = next;
		if (reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			start(op.mine() ? Phase.MINE : Phase.PLACE);
			return;
		}
		ops--; // Walking is not a step of the column
		if (!walkToward(px, py, op)) nextColumn("no standing cell in reach");
	}

	/**
	 * The next block to mine or place in the column, or null when it matches. Sets FAILED (missing item) when the block
	 * to place is not carried; with {@code peek} nothing is set and such a step is null too.
	 */
	private Op nextOp(ColumnEdit e, int px, int py, Surface s, boolean peek) {
		int h = e.dead() ? cell.floorLevel() : e.want().level();
		boolean any = e.dead() || e.want().any();
		if (e.dead()) {
			if (s.level() <= cell.floorLevel()) return null;
			return new Op(true, cell.surface(px, py, s.level()), null);
		}
		if (s.level() > h) return new Op(true, cell.surface(px, py, s.level()), null);
		if (s.level() == h) {
			if (any || s.color() == e.want().color()) return null;
			return new Op(true, cell.surface(px, py, h), null);
		}
		// With airplace the block goes straight to its level; on the ground it is stacked one level at a time
		BlockPos target = cell.surface(px, py, cell.airplace() ? h : s.level() + 1);
		if (!BlockPlacer.free(target)) return new Op(true, target, null); // A NONE block (glass, a torch...) in the way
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
				if (score < best) {
					best = score;
					bx = x;
					bz = z;
					found = true;
				}
			}
		}
		if (!found) return false;
		badStands.add(BlockPos.asLong(bx, 0, bz)); // Tried once: a failed or useless walk there is not repeated
		walks++;
		walk = ctx.walker.walkTo(bx, null, bz, walkOptions);
		ticks = 0;
		phase = Phase.WALK;
		return true;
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
		if (!walk.isDone()) {
			if (ticks > WALK_TICKS) {
				ctx.walker.cancel();
				walk = null;
				fails++;
				phase = Phase.PLAN;
			}
			return;
		}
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

	/**
	 * The next columns' placements, for the place engine to send in the same tick in printer mode: each column's next
	 * step when it is a placement of a carried block not already under way.
	 */
	private List<PlaceEngine.Request> placeCandidates() {
		List<PlaceEngine.Request> out = new ArrayList<>();
		for (int j = index + 1; j < edits.size() && j < index + LOOKAHEAD; j++) {
			ColumnEdit c = edits.get(j);
			int px = MapGeometry.px(c.key()), py = MapGeometry.py(c.key());
			Surface s = ctx.world.at(px, py);
			if (s == null) continue;
			Op o = nextOp(c, px, py, s, true);
			if (o == null || o.mine() || watching(o.pos())) continue;
			out.add(request(o));
		}
		return out;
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
		PlaceEngine.Result r = placer.tick(request(op), PlaceEngine.perTick() > 1 ? placeCandidates() : List.of());
		for (BlockPos extra : r.sent()) {
			if (extra.equals(target)) continue;
			watch.add(new Watch(extra, false, keyOf(extra), tickCount, false));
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
