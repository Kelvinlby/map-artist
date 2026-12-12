package plugin.kelvinlby.mapartist.build.edit;

import com.zenith.Proxy;
import com.zenith.feature.player.Input;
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
import plugin.kelvinlby.mapartist.interact.BlockPlacer;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.interact.Tools;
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

import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPlayerActionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPunchPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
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
 * <p><b>Instant breaks.</b> When the held tool breaks the block being mined in one tick, up to
 * {@code settings.instantBreaks - 1} more instantly breakable blocks in reach (lower in this column, then the next
 * columns of the load) are broken in the same tick, each with its own dig packet; they are watched like any change.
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
	/** Ticks a walk to a standing cell may take. */
	private static final int WALK_TICKS = 600;
	/** Reach kept in hand when choosing a standing cell (the walker rests within its block, not exactly in the middle). */
	private static final double REACH_MARGIN = 0.35;

	/** Ticks a change stays watched for a late revert. */
	private static final int WATCH_TICKS = 40;
	/** Ticks a burst break may take to show before it counts as refused. */
	private static final int BURST_SHOW_TICKS = 20;
	/** Columns ahead searched for burst breaks; requeues of one column before it is left to AUDIT. */
	private static final int BURST_LOOKAHEAD = 8, MAX_REQUEUES = 3;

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
	private int burstBreaks, burstRefused, reverts;
	private boolean reported;

	private record Op(boolean mine, BlockPos pos, String item) {}

	private final BuildContext ctx;
	private final Cell cell;
	private final List<ColumnEdit> edits;
	private final Set<Integer> pending = new HashSet<>();
	private final Set<Integer> edited = new HashSet<>();
	private final Walker.Options walkOptions;
	private final int[] rotate = {0};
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
					LOG.info("ColumnEditor: load done in {} ticks: {} burst breaks ({} refused), {} reverts", tickCount, burstBreaks, burstRefused, reverts);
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
					reverted(w, "burst break refused");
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
		Op next = nextOp(e, px, py, s);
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
	 * to place is not carried.
	 */
	private Op nextOp(ColumnEdit e, int px, int py, Surface s) {
		int h = e.dead() ? 1 : e.want().level();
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
				fail("no palette item for color " + e.want().color(), null);
				return null;
			}
			Integer color = WorldView.mapColor(item);
			if (color == null || color == 0) {
				fail("palette item " + item + " has no map color", null);
				return null;
			}
			if (Inventory.count(item) <= 0) {
				fail("missing " + item, item);
				return null;
			}
		} else {
			item = support();
			if (item == null) {
				fail("no support block carried", ctx.task.filler);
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
		for (String item : order) if (placeable(item) && Inventory.count(item) > 0) return item;
		for (String item : new LinkedHashSet<>(ctx.task.palette.values())) {
			String id = Hands.id(item);
			if (order.contains(id) || !placeable(id) || Inventory.count(id) <= 0) continue;
			if (surplus.test(id)) return id;
		}
		return null;
	}

	private final Map<String, Boolean> placeable = new HashMap<>();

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
		if (cell.airplace()) return facePoint(op.pos(), face(op.pos(), eyes));
		return Vec3.atCenterOf(op.pos()).add(0, -0.5, 0);
	}

	/** The middle of a block face. */
	private static Vec3 facePoint(BlockPos pos, org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction face) {
		double x = 0.5, y = 0.5, z = 0.5;
		switch (face) {
			case UP -> y = 1;
			case DOWN -> y = 0;
			case EAST -> x = 1;
			case WEST -> x = 0;
			case SOUTH -> z = 1;
			case NORTH -> z = 0;
		}
		return new Vec3(pos.getX() + x, pos.getY() + y, pos.getZ() + z);
	}

	/** Whether the op can be clicked from these eyes with the feet at (fx, fy, fz). */
	private boolean reachable(Op op, Vec3 eyes, double fx, double fy, double fz) {
		BlockPos pos = op.pos();
		// Never inside or on the column being edited
		if ((int) Math.floor(fx) == pos.getX() && (int) Math.floor(fz) == pos.getZ()) return false;
		Vec3 hit = hit(op, eyes);
		if (eyes.distanceTo(hit) > Rotations.reach() - 0.05) return false;
		if (op.mine()) return Hands.clear(eyes, hit, pos);
		if (cell.airplace()) {
			// airplace: any face in reach and in sight, the block clear of the body
			AABB body = new AABB(fx - 0.3, fy, fz - 0.3, fx + 0.3, fy + 1.8, fz + 0.3);
			if (body.intersects(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1))) return false;
			return Hands.clear(eyes, hit, pos);
		}
		// The UP face is clicked from above only
		if (hit.y() > eyes.y() - 0.1) return false;
		AABB body = new AABB(fx - 0.3, fy, fz - 0.3, fx + 0.3, fy + 1.8, fz + 0.3);
		if (body.intersects(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1))) return false;
		return Hands.clear(eyes, hit, pos, pos.below());
	}

	/**
	 * Starts a walk to the best standing cell for the op (or, with no op, a cell south of the column). Returns false when
	 * there is none left to try.
	 */
	private boolean walkToward(int px, int py, Op op) {
		if (fails >= MAX_FAILS || walks >= MAX_WALKS) return false;
		// a dead column is only recycling: one walk toward it, no more (behind the band it may be out of reach)
		if (index < edits.size() && edits.get(index).dead() && walks >= 1) return false;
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
		int state = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		Block block = States.block(state);
		// The fastest of pickaxe, shovel, axe (or any other hotbar stack), never a tool worn down to its reserve nor the map
		int mapSlot = Hotbar.HOTBAR_START + Hands.MAP_HOTBAR;
		int reserve = ctx.settings.toolReserve;
		int slot = Tools.bestHotbarSlot(block, st -> st == null || (Hands.itemId(st) != null && !Hands.itemId(st).equals("minecraft:filled_map")
			&& (Items.durability(st) < 0 || Items.durability(st) > reserve)));
		if (slot == mapSlot) slot = -1;
		int need = slot < 0 ? -1 : Tools.breakTicks(block, Hotbar.stack(slot));
		if (need < 0) {
			nextColumn("cannot mine " + block.name());
			return;
		}
		if (ticks > need * 3 + 40) {
			opFailed("mining timed out at " + pos.toShortString());
			return;
		}
		if (!reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			phase = Phase.PLAN;
			return;
		}
		if (slot >= 0 && !Hotbar.hold(this, slot, Hands.INVENTORY_PRIORITY)) return;
		Hands.submit(this, BlockBreaker.click(Input.builder(), pos), BlockBreaker.aim(pos));
		if (need == 1 && ctx.settings.instantBreaks > 1 && slot == Hotbar.HOTBAR_START + Hotbar.selected()) burst(Hotbar.stack(slot));
	}

	/**
	 * Breaks up to {@code instantBreaks - 1} more blocks this tick, besides the op's (clicked through the input
	 * manager): blocks the held tool breaks instantly, in reach and in sight, that the load mines anyway - lower blocks
	 * of this column, then the tops of the next columns. One START_DESTROY_BLOCK each, numbered from ZenithProxy's
	 * prediction sequence so the server's acks stay in step.
	 */
	private void burst(ItemStack tool) {
		Vec3 eyes = eyes();
		List<BlockPos> batch = new ArrayList<>();
		batch.add(op.pos());
		int max = Math.min(8, ctx.settings.instantBreaks);
		for (int j = index; j < edits.size() && j < index + BURST_LOOKAHEAD && batch.size() < max; j++) {
			ColumnEdit c = edits.get(j);
			int px = MapGeometry.px(c.key()), py = MapGeometry.py(c.key());
			Surface s = ctx.world.at(px, py);
			if (s == null) continue;
			int h = c.dead() ? 1 : c.want().level();
			for (int level = s.level(); level > h && batch.size() < max; level--) {
				BlockPos pos = cell.surface(px, py, level);
				if (batch.contains(pos)) continue;
				if (watching(pos) || !burstable(pos, tool, eyes, batch)) break; // the ones below stay behind it
				batch.add(pos);
			}
		}
		if (batch.size() < 2) return;
		var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler();
		for (int i = 1; i < batch.size(); i++) {
			BlockPos pos = batch.get(i);
			try (var p = prediction.startPredicting()) {
				Proxy.getInstance().getClient().sendAsync(new ServerboundPlayerActionPacket(PlayerAction.START_DESTROY_BLOCK,
					pos.getX(), pos.getY(), pos.getZ(), face(pos, eyes), p.currentSequence()));
			}
			watch.add(new Watch(pos, true, keyOf(pos), tickCount, false));
			burstBreaks++;
		}
	}

	/** Whether a block can join a burst: instant with this tool, in reach and sight, room for its drop, not under the bot. */
	private boolean burstable(BlockPos pos, ItemStack tool, Vec3 eyes, List<BlockPos> batch) {
		if ((int) Math.floor(BOT.getX()) == pos.getX() && (int) Math.floor(BOT.getZ()) == pos.getZ()) return false;
		int state = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		if (States.isAir(state) || States.destroySpeed(state) < 0) return false;
		if (Tools.breakTicks(States.block(state), tool) != 1) return false;
		Vec3 hit = BlockBreaker.point(pos);
		if (eyes.distanceTo(hit) > Rotations.reach() - 0.05) return false;
		BlockPos[] ignore = new BlockPos[batch.size() + 1];
		for (int i = 0; i < batch.size(); i++) ignore[i] = batch.get(i);
		ignore[batch.size()] = pos;
		if (!Hands.clear(eyes, hit, ignore)) return false;
		return Hands.fits(Hands.drop(WorldView.block(pos)));
	}

	/** The block's face toward the eyes. */
	private static org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction face(BlockPos pos, Vec3 eyes) {
		double dx = eyes.x() - (pos.getX() + 0.5), dy = eyes.y() - (pos.getY() + 0.5), dz = eyes.z() - (pos.getZ() + 0.5);
		double ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
		if (ay >= ax && ay >= az) return dy > 0 ? org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.UP
			: org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.DOWN;
		if (ax >= az) return dx > 0 ? org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.EAST
			: org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.WEST;
		return dz > 0 ? org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.SOUTH
			: org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.NORTH;
	}

	/**
	 * Airplace ({@code settings.airplace}): the block goes into the air at its level, nothing under it. Looks at the middle of the
	 * target's face toward the eyes, and once the server has that look (sent the tick before), sends the use-item-on
	 * for the target block itself - the server places into a clicked block that is replaceable (air) - plus the swing.
	 * Numbered from ZenithProxy's prediction sequence like its own clicks.
	 */
	private void airplacing(BlockPos target) {
		if (clicks > 0 && ticks < PLACE_WAIT) return; // Waiting for the server
		if (clicks >= PLACE_CLICKS) {
			opFailed("airplace refused at " + target.toShortString());
			return;
		}
		if (ticks > PLACE_WAIT * (PLACE_CLICKS + 4)) {
			opFailed("could not airplace " + op.item());
			return;
		}
		if (playerIn(target)) {
			// the server refuses a block inside a player (a watching spectator, too): try this column again later
			postpone("a player is in " + target.toShortString());
			return;
		}
		int held = Hands.holdItem(this, op.item(), ctx.settings.tools, rotate);
		if (held < 0) {
			fail("missing " + op.item(), op.item());
			return;
		}
		if (held == 0) return;
		Vec3 eyes = eyes();
		if (!reachable(op, eyes, BOT.getX(), BOT.getY(), BOT.getZ())) {
			phase = Phase.PLAN;
			return;
		}
		var face = face(target, eyes);
		Vec3 hit = facePoint(target, face);
		Rotations.Rotation look = Rotations.to(hit);
		Hands.submit(this, Input.builder(), look);
		float dyaw = plugin.kelvinlby.mapartist.navigate.geom.Mth.wrapDegrees(BOT.getYaw() - look.yaw());
		if (Math.abs(dyaw) > 3 || Math.abs(BOT.getPitch() - look.pitch()) > 3) return; // the look goes out this tick
		var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler();
		var client = Proxy.getInstance().getClient();
		try (var p = prediction.startPredicting()) {
			client.sendAsync(new ServerboundUseItemOnPacket(target.getX(), target.getY(), target.getZ(), face, Hand.MAIN_HAND,
				(float) (hit.x() - target.getX()), (float) (hit.y() - target.getY()), (float) (hit.z() - target.getZ()), false, false,
				p.currentSequence()));
		}
		client.sendAsync(ServerboundPunchPacket.INSTANCE);
		clicks++;
		ticks = 0;
	}

	/** Whether another player's hitbox (0.6 x 1.8) overlaps the block. */
	private static boolean playerIn(BlockPos pos) {
		AABB block = new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1);
		var self = CACHE.getPlayerCache().getThePlayer();
		for (var e : CACHE.getEntityCache().getEntities().values()) {
			if (e == null || e == self || e.getEntityType() != org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType.PLAYER) continue;
			AABB body = new AABB(e.getX() - 0.3, e.getY(), e.getZ() - 0.3, e.getX() + 0.3, e.getY() + 1.8, e.getZ() + 0.3);
			if (body.intersects(block)) return true;
		}
		return false;
	}

	/**
	 * Moves the current column to the end of the load (at most {@link #MAX_REQUEUES} times, then it is skipped and left
	 * to AUDIT) and goes on with the next one.
	 */
	private void postpone(String why) {
		ColumnEdit e = edits.get(index);
		if (requeues.merge(e.key(), 1, Integer::sum) > MAX_REQUEUES) {
			nextColumn(why);
			return;
		}
		LOG.info("ColumnEditor: column {},{} later ({})", MapGeometry.px(e.key()), MapGeometry.py(e.key()), why);
		edits.add(e);
		index++;
		touched = false;
		ops = 0;
		fails = 0;
		walks = 0;
		badStands.clear();
		op = null;
		phase = Phase.PLAN;
	}

	/** The column key of a block of the cell. */
	private int keyOf(BlockPos pos) {
		return MapGeometry.key(cell.pixelX(pos.getX()), cell.pixelY(pos.getZ()));
	}

	private void placing() {
		BlockPos target = op.pos();
		ticks++;
		if (BlockPlacer.placed(target)) {
			changed();
			return;
		}
		if (cell.airplace()) {
			airplacing(target);
			return;
		}
		if (clicks > 0 && ticks < PLACE_WAIT) return; // Waiting for the server
		if (clicks >= PLACE_CLICKS) {
			opFailed("placement refused at " + target.toShortString());
			return;
		}
		if (ticks > PLACE_WAIT * (PLACE_CLICKS + 4)) {
			opFailed("could not hold " + op.item());
			return;
		}
		int held = Hands.holdItem(this, op.item(), ctx.settings.tools, rotate);
		if (held < 0) {
			fail("missing " + op.item(), op.item());
			return;
		}
		if (held == 0) return;
		if (!reachable(op, eyes(), BOT.getX(), BOT.getY(), BOT.getZ())) {
			phase = Phase.PLAN;
			return;
		}
		BlockPlacer.Placement p = BlockPlacer.against(target, Direction.DOWN, null);
		Hands.submit(this, BlockPlacer.click(Input.builder(), p), p.rotation());
		clicks++;
		ticks = 0;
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
