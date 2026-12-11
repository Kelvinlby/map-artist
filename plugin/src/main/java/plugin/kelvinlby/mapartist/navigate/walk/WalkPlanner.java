package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.block.properties.api.BlockStateProperties;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Mth;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.WalkCells.Cell;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPhysics.Body;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPhysics.Input;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPhysics.Params;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPhysics.Pose;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A* over the cells the feet can be in ({@link WalkCells}), standing or crawling, priced in ticks from the physics
 * ({@link WalkPhysics}) of the trip's mode:
 * <ul>
 *   <li>walks (diagonals too) with steps up to the step height, crouched under 1.5-high ceilings;</li>
 *   <li>jumps up as high as the jump reaches (Jump Boost raises it, honey underfoot lowers it), drops down as far as a
 *       fall is harmless (any depth onto a ladder; NoFall's own reach with NoFall on);</li>
 *   <li>parkour across gaps, as wide as the simulated jump - sprinting or walking, with the run-up the ground allows -
 *       carries the body, up a block or down a few;</li>
 *   <li>ladders, vines and scaffolding up and down, jumped onto where the bottom is missing;</li>
 *   <li>crawling through 1-high tunnels, entered by closing a trapdoor overhead (an existing one, or one placed);</li>
 *   <li>with mining allowed: blocks in the way mined (priced by the best hotbar tool), the floor mined to drop down;</li>
 *   <li>with placing allowed: blocks bridged under a gap, pillared up under the feet.</li>
 * </ul>
 * Past what is loaded the search stops at the frontier: the path then ends at the cell nearest the goal it found, and is
 * planned on from there as more of the world loads.
 */
public final class WalkPlanner {
	/** The mining tools' speed, from a copy of the hotbar taken on the main thread. */
	@FunctionalInterface
	public interface BreakTime {
		/** Ticks to mine the block with the best hotbar tool, or a negative number when it cannot be mined. */
		int ticks(int state);
	}

	public enum Move {
		/** On foot to a neighbour cell: flat, a step up or down, crouched, crawling, or into a ladder. */
		WALK,
		/** A jump up onto the next cell (from a ladder, the climb carries it). */
		JUMP,
		/** Off an edge, down more than a step. */
		FALL,
		/** A running jump across a gap. */
		PARKOUR,
		/** Up or down a ladder. */
		CLIMB,
		/** A jump with a block placed under the feet. */
		PILLAR,
		/** A block placed under the next cell, then onto it. */
		BRIDGE,
		/** The floor mined away, then down onto what is under it. */
		MINE_DOWN,
		/** Into the next cell under a trapdoor (placed and opened first as needed), closed overhead to crawl. */
		ENTER_CRAWL,
		/**
		 * Under water, sprint-swimming in the 0.6-high pose: down from the surface, between cells under water (through 1-high
		 * gaps too), and back up to the surface or out onto a floor.
		 */
		SWIM
	}

	/**
	 * One move of a path.
	 *
	 * @param feet    where the feet rest at {@code to}
	 * @param crawl   arriving crawling
	 * @param breaks  blocks to mine before moving, in order
	 * @param place   the block to place (a bridge's or pillar's block, or the trapdoor), null when none
	 * @param against the direction from {@code place} to the block whose face is clicked, null to airplace
	 * @param toggles blocks to click open or shut before moving (doors, fence gates, trapdoors), with the state wanted
	 */
	public record Step(Move move, BlockPos from, BlockPos to, double feet, boolean crawl, List<BlockPos> breaks, BlockPos place,
					   Direction against, List<Toggle> toggles, double cost) {
		public Vec3 target() {
			return new Vec3(to.getX() + 0.5, feet, to.getZ() + 0.5);
		}

		/** Key of the move between two cells, for {@link Request#failed}. */
		public long key() {
			return edgeKey(from, to);
		}
	}

	/** A door, fence gate or trapdoor to click into the {@code open} state (a door by its lower half). */
	public record Toggle(BlockPos pos, boolean open) {}

	public static long edgeKey(BlockPos from, BlockPos to) {
		return from.asLong() * 31 + to.asLong();
	}

	/** Where to go: the block column {@code x, z}, at height {@code y} or any when null. */
	public record Goal(int x, Integer y, int z) {
		boolean reached(int nx, int ny, int nz) {
			return nx == x && nz == z && (y == null || ny == y);
		}

		/** Whether feet at this spot are inside the goal block's cube (its column, when the height is any). */
		public boolean contains(double px, double py, double pz) {
			return Mth.floor(px) == x && Mth.floor(pz) == z && (y == null || Mth.floor(py + 1.0E-5) == y);
		}

		double distance(double px, double py, double pz) {
			double h = Math.hypot(px - x - 0.5, pz - z - 0.5);
			return y == null ? h : Math.sqrt(h * h + Mth.square(py - y));
		}
	}

	/** A spot to keep away from: an entity of a type the request avoids, and how far from it. */
	public record Avoid(Vec3 pos, double radius) {}

	/**
	 * @param scaffold    throwaway blocks the hands can place (placing only): the most bridges and pillars a path plans
	 * @param trapdoor    a hand-openable trapdoor in the hotbar to place for a crawl, null when none
	 * @param falls       which drops are harmless
	 * @param paired      blocks are mined two at a time, ahead of the walk (PacketMine's double break)
	 * @param airPlace    a block may be placed with no face to click it against (a bridge or pillar block only)
	 * @param interact    doors, fence gates and trapdoors may be opened or shut on the way
	 * @param air         the player's air supply now, in ticks ({@link WalkPhysics#MAX_AIR} full)
	 */
	public record Request(BlockPos start, boolean crawling, Goal goal, Mode mode, Params params, boolean mine, boolean paired, boolean place,
						  boolean airPlace, boolean interact,
						  Set<Block> forbidden, List<Avoid> avoid, BreakTime breakTime, int scaffold, Block trapdoor, Falls falls,
						  LongSet failed, long generation, int maxNodes, long maxMillis, int air) {}

	/**
	 * @param complete  reaches the goal (else ends nearest it, at the frontier of what is loaded or of the search)
	 * @param expanded  cells searched
	 */
	public record Path(List<Step> steps, boolean complete, String status, long generation, int expanded) {
		public boolean empty() {
			return steps.isEmpty();
		}
	}

	/**
	 * Which drops hurt, as LivingEntity.computeFallDamage has it: {@code floor((fall - safeDistance) * factor * multiplier)}
	 * half-hearts, from the player's safe_fall_distance (3, more on Jump Boost) and fall_damage_multiplier attributes and
	 * the landing block's factor (hay and honey 0.2, a bed halving the fall). Water anywhere on the way down clears the
	 * fall; with NoFall on, nothing hurts.
	 */
	public record Falls(double safeDistance, double multiplier, boolean noFall) {
		public static final Falls VANILLA = new Falls(3, 1, false);
		/** How far short of hurting a planned drop stays: the server measures the fall it saw, not the one planned. */
		static final double MARGIN = 0.6;

		public boolean harmless(double drop, int floor, boolean water) {
			if (noFall || water || drop <= 0) return true;
			double fall = drop, factor = 1;
			if (States.is(floor, BlockRegistry.HAY_BLOCK) || States.is(floor, BlockRegistry.HONEY_BLOCK)) factor = 0.2;
			if (States.tagged(floor, BlockTags.BEDS)) fall *= 0.5;
			return (fall + MARGIN - safeDistance) * factor * multiplier < 1;
		}
	}
	private static final double PLACE_PENALTY = 12;
	private static final double MINE_EXTRA = 6;
	/** Ticks a block clicked open or shut on the way costs: the stop, the click, its answer. */
	private static final double TOGGLE_TICKS = 8;
	/** At most this many nearby doors, gates and trapdoors are tried flipped when a cell is expanded. */
	private static final int MAX_TOGGLES = 6;
	/** Ticks a trapdoor's interactions take on top of the walk. */
	private static final double TRAPDOOR_TICKS = 12;
	private static final int MAX_GAP = 4;
	/** Cells of run-up the controller backs up for at most, to jump over something (see {@link #hop}). */
	static final int MAX_RUN_UP = 2;
	/** How far past the landing column's edge a planned parkour jump must carry the body's middle in the physics. */
	static final double LAND_MARGIN = 0.1;
	/** How much the heuristic is trusted over the cost so far: a hair greedy, many fewer cells searched. */
	private static final double GREED = 1.15;

	private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
	private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

	/** The cells as this expansion sees them: {@link #world}'s, or with the blocks the node's own path changed (see {@link #expand}). */
	private WalkCells cells;
	/** The blocks the expanded node's own path mined (air) or placed (stone), null when none. */
	private Map<Long, Integer> pathChanges;
	private final WalkCells worldCells;
	private final Request r;
	private final Costs costs;

	private WalkPlanner(BlockSource world, Request r) {
		this.worldCells = new WalkCells(world, r.forbidden());
		this.cells = worldCells;
		this.r = r;
		this.costs = Costs.of(r.params(), r.mode());
	}

	public static Path plan(BlockSource world, Request request) {
		return new WalkPlanner(world, request).search();
	}

	// Search

	private static final class Node {
		final int x, y, z;
		final boolean crawl;
		double g, f, h;
		/** Air left arriving here along the best way found (ticks): spent under water, refilled with the head out. */
		double air;
		/** Scaffold blocks the best way found here places (bridges and pillars): never more than the request carries. */
		int placed;
		Node parent;
		Step step;
		int heap = -1;
		boolean closed;

		Node(int x, int y, int z, boolean crawl) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.crawl = crawl;
		}
	}

	private static long key(int x, int y, int z, boolean crawl) {
		return BlockPos.asLong(x, y * 2 + (crawl ? 1 : 0), z);
	}

	private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
	private Node[] heap = new Node[1024];
	private int heapSize;
	private boolean startInsideAvoid;

	private Path search() {
		long deadline = System.nanoTime() + r.maxMillis() * 1_000_000L;
		BlockPos s = r.start();
		Cell startCell = cells.cell(s.getX(), s.getY(), s.getZ());
		if (!startCell.known()) return new Path(List.of(), false, "start not loaded", r.generation(), 0);
		startInsideAvoid = avoidPenalty(s.getX(), s.getY(), s.getZ(), true) > 0;
		Node start = node(s.getX(), s.getY(), s.getZ(), r.crawling());
		start.g = 0;
		start.air = r.air();
		start.h = heuristic(start);
		start.f = start.h * GREED;
		push(start);
		Node best = start;
		int expanded = 0;
		while (heapSize > 0) {
			Node n = pop();
			n.closed = true;
			if (r.goal().reached(n.x, n.y, n.z)) return path(n, true, "path found", expanded);
			if (n.h < best.h) best = n;
			if (++expanded >= r.maxNodes() || ((expanded & 255) == 0 && System.nanoTime() > deadline)) break;
			expand(n);
		}
		if (best == start) return new Path(List.of(), false, heapSize == 0 ? "no way found" : "search ran out", r.generation(), expanded);
		return path(best, false, heapSize == 0 ? "partial: nothing nearer reachable" : "partial: search ran out", expanded);
	}

	private Path path(Node end, boolean complete, String status, int expanded) {
		List<Step> steps = new ArrayList<>();
		for (Node n = end; n.parent != null; n = n.parent) steps.add(n.step);
		Collections.reverse(steps);
		return new Path(List.copyOf(steps), complete, status, r.generation(), expanded);
	}

	private Node node(int x, int y, int z, boolean crawl) {
		long k = key(x, y, z, crawl);
		Node n = nodes.get(k);
		if (n == null) {
			n = new Node(x, y, z, crawl);
			n.g = Double.POSITIVE_INFINITY;
			nodes.put(k, n);
		}
		return n;
	}

	private void offer(Node from, int x, int y, int z, boolean crawl, Move move, double feet, List<BlockPos> breaks, BlockPos place,
					   Direction against, double cost) {
		BlockPos fromPos = new BlockPos(from.x, from.y, from.z), toPos = new BlockPos(x, y, z);
		if (r.failed() != null && r.failed().contains(edgeKey(fromPos, toPos))) return;
		double penalty = avoidPenalty(x, y, z, false);
		if (penalty < 0) return;
		Node n = node(x, y, z, crawl);
		if (n.closed) return;
		double g = from.g + cost + penalty + toggling.size() * TOGGLE_TICKS;
		if (g >= n.g) return;
		// Air: spent on the way into a cell under water, and never so low there that it does not last back up to air; topped
		// up with the head out.
		boolean under = cells.submerged(x, y, z);
		double air = under ? from.air - cost : Math.min(WalkPhysics.MAX_AIR, from.air + 4 * cost);
		if (under && air < airReserve(x, y, z)) return;
		n.air = air;
		n.placed = from.placed + (move == Move.BRIDGE || move == Move.PILLAR ? 1 : 0);
		n.g = g;
		n.parent = from;
		n.step = new Step(move, fromPos, toPos, feet, crawl, breaks, place, against, toggling, cost);
		n.h = heuristic(n);
		n.f = g + n.h * GREED;
		if (n.heap < 0) push(n);
		else up(n.heap);
	}

	private double heuristic(Node n) {
		Goal goal = r.goal();
		double horizontal = Math.hypot(n.x - goal.x(), n.z - goal.z());
		double t = horizontal / costs.v;
		if (goal.y() != null) {
			int dy = goal.y() - n.y;
			t += dy > 0 ? dy * (1 / costs.v + costs.jump) : -dy * 1.5;
		}
		return t;
	}

	/**
	 * The extra cost of a cell near an entity kept away from; -1 when it is too near. Starting inside a radius already,
	 * cells in it are allowed at a price that falls with distance, so the way out is the shortest.
	 */
	private double avoidPenalty(int x, int y, int z, boolean probe) {
		double penalty = 0;
		for (Avoid a : r.avoid()) {
			double d = Math.sqrt(Mth.square(x + 0.5 - a.pos().x()) + Mth.square(y + 0.9 - a.pos().y()) + Mth.square(z + 0.5 - a.pos().z()));
			if (d >= a.radius()) continue;
			if (!probe && !startInsideAvoid) return -1;
			penalty += (a.radius() - d) * 40;
		}
		return penalty;
	}

	// Moves

	/** How far back along a node's path the blocks it mined or placed are still taken into account when expanding it. */
	private static final int CHANGES_BACK = 12;

	/**
	 * Expands a node with the world as its own path leaves it: blocks its last {@value #CHANGES_BACK} moves mined are air,
	 * blocks they placed are there - else a node mined into reads as the stone it was, and a tunnel or bridge never plans
	 * past its first block. Most nodes changed nothing and use the shared cells.
	 */
	private void expand(Node n) {
		Map<Long, Integer> changes = null;
		int depth = 0;
		for (Node a = n; a != null && a.step != null && depth < CHANGES_BACK; a = a.parent, depth++) {
			Step step = a.step;
			if (step.breaks().isEmpty() && step.toggles().isEmpty() && (step.place() == null || step.move() == Move.ENTER_CRAWL)) continue;
			if (changes == null) changes = new java.util.HashMap<>();
			for (BlockPos pos : step.breaks()) changes.putIfAbsent(pos.asLong(), States.AIR);
			if (step.place() != null && step.move() != Move.ENTER_CRAWL) changes.putIfAbsent(step.place().asLong(), States.STONE);
			for (Toggle t : step.toggles()) toggle(changes, t.pos(), t.open(), true);
		}
		try {
			run(n, changes, List.of());
			if (!r.interact()) return;
			// Again with each door, gate or trapdoor around flipped: whatever move that opens (a door to walk through, a hatch
			// to climb or drop through, a trapdoor over a ladder to climb on) comes with the click.
			int tried = 0;
			for (int y = n.y - 1; y <= n.y + 2 && tried < MAX_TOGGLES; y++) {
				for (int x = n.x - 1; x <= n.x + 1 && tried < MAX_TOGGLES; x++) {
					for (int z = n.z - 1; z <= n.z + 1 && tried < MAX_TOGGLES; z++) {
						BlockSource current = changes == null ? worldCells.world : new Overlay(worldCells.world, changes);
						int state = current.state(x, y, z);
						if (!WalkCells.openable(state) || isUpperDoor(state)) continue;
						tried++;
						Map<Long, Integer> flipped = changes == null ? new java.util.HashMap<>() : new java.util.HashMap<>(changes);
						boolean open = !States.open(state);
						toggle(flipped, new BlockPos(x, y, z), open, false);
						run(n, flipped, List.of(new Toggle(new BlockPos(x, y, z), open)));
					}
				}
			}
		} finally {
			cells = worldCells;
			pathChanges = null;
			toggling = List.of();
		}
	}

	/** The moves from {@code n} with the world as {@code changes} leave it, each carrying {@code toggles}. */
	private void run(Node n, Map<Long, Integer> changes, List<Toggle> toggles) {
		cells = changes == null ? worldCells : new WalkCells(new Overlay(worldCells.world, changes), r.forbidden());
		pathChanges = changes;
		toggling = toggles;
		expandIn(n);
	}

	/** The moves offered now carry these clicks (see {@link #expand}). */
	private List<Toggle> toggling = List.of();

	/** Records a door, gate or trapdoor flipped into {@code open}: a door's other half with it. */
	private void toggle(Map<Long, Integer> changes, BlockPos pos, boolean open, boolean keepEarlier) {
		int state = worldCells.world.state(pos.getX(), pos.getY(), pos.getZ());
		if (state < 0 || !States.has(state, BlockStateProperties.OPEN)) return;
		if (keepEarlier && changes.containsKey(pos.asLong())) return;
		changes.put(pos.asLong(), States.with(state, BlockStateProperties.OPEN, open));
		if (States.door(state)) {
			BlockPos other = States.lowerDoor(state) ? pos.above() : pos.below();
			int half = worldCells.world.state(other.getX(), other.getY(), other.getZ());
			if (States.door(half)) changes.put(other.asLong(), States.with(half, BlockStateProperties.OPEN, open));
		}
	}

	private static boolean isUpperDoor(int state) {
		return States.upperDoor(state);
	}

	private void expandIn(Node n) {
		if (cells.submerged(n.x, n.y, n.z)) {
			swim(n, true);
			return;
		}
		Cell here = cells.cell(n.x, n.y, n.z);
		if (!here.usable()) return;
		if (here.water() || here.upright()) swim(n, false);
		double feet = here.feet();
		if (n.crawl) {
			// Stood up by mining what is overhead wherever that can be done; crawled on only where it cannot.
			if (!r.mine() || !standUp(n, here)) for (int[] d : CARDINALS) crawl(n, here, d[0], d[1]);
			// Room overhead after all (the start read crawling): the pose comes back by itself, so on as upright too.
			if (!here.upright()) return;
		}
		if (!here.upright()) return;
		for (int[] d : CARDINALS) {
			neighbour(n, here, d[0], d[1]);
			parkour(n, here, d[0], d[1]);
			if (r.place()) bridge(n, here, d[0], d[1]);
			if (r.mine()) mineThrough(n, here, d[0], d[1]);
			enterCrawl(n, here, d[0], d[1]);
		}
		for (int[] d : DIAGONALS) diagonal(n, here, d[0], d[1]);
		climb(n, here);
		if (r.place()) pillar(n, here);
		if (r.mine()) mineDown(n, here);
	}

	/** Ticks to get the eyes under from the surface (sneaking down) before sprinting starts the swim. */
	private static final double DIVE_TICKS = 6;

	/**
	 * Swimming under water: from a cell under water to any of its 26 neighbours under water - diagonals too, the swimmer
	 * heading along and up or down at once as it looks (the push along does not wait on the pitch, so a diagonal takes as
	 * long as the slower of its parts) - or out into a cell with the head out (the surface, a floor) straight up or across;
	 * into the water from the surface or a shore ({@code under} false), diving first. The swimming box (0.6 high, at the
	 * cells' base) swept along the way, corners included.
	 */
	private void swim(Node n, boolean under) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 0 && dy == 0 && dz == 0 || !under && dy > 0) continue;
					int tx = n.x + dx, ty = n.y + dy, tz = n.z + dz;
					double h = Math.hypot(dx, dz);
					if (cells.submerged(tx, ty, tz)) {
						if (!swept(n.x, n.y, n.z, tx, ty, tz)) continue;
						double t = Math.max(h / costs.vSwim, dy > 0 ? 1 / costs.vSwimUp : dy < 0 ? 1 / costs.vSwimDown : 0);
						offer(n, tx, ty, tz, false, Move.SWIM, ty, List.of(), null, null, t + (under ? 0 : DIVE_TICKS));
					} else if (under && Math.abs(dx) + Math.abs(dz) + Math.abs(dy) == 1 && dy >= 0) {
						// Out: up to the surface or across onto a floor, the head in the air there.
						Cell c = cells.cell(tx, ty, tz);
						if (!c.upright() || c.climb() || Math.abs(c.feet() - ty) > 0.6) continue;
						AABB sweep = dy == 0 ? WalkCells.sweep(n.x, n.z, tx, tz, ty, Pose.CRAWLING.height)
							: WalkCells.body(n.x, n.z, n.y + 1.0E-4, Pose.CRAWLING.height + 1);
						if (!cells.clear(sweep)) continue;
						offer(n, tx, ty, tz, false, Move.SWIM, c.feet(), List.of(), null, null, 1 / (dy > 0 ? costs.vSwimUp : costs.vSwim));
					}
				}
			}
		}
	}

	/** Whether the 0.6 swimming box passes from one cell's base to the other's along the straight line, nothing in it, nothing harmful. */
	private boolean swept(int x0, int y0, int z0, int x1, int y1, int z1) {
		for (int i = 0; i <= 8; i++) {
			double t = i / 8.0, x = x0 + 0.5 + (x1 - x0) * t, y = y0 + (y1 - y0) * t + 1.0E-4, z = z0 + 0.5 + (z1 - z0) * t;
			AABB box = new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + Pose.CRAWLING.height, z + 0.3);
			if (!cells.clear(box) || !cells.harmless(box)) return false;
		}
		return true;
	}

	/** The air a swimmer under water here keeps in hand: enough to swim straight up to the air, with a margin - or a lot, under a roof. */
	private double airReserve(int x, int y, int z) {
		for (int k = 1; k <= 24; k++) {
			if (cells.submerged(x, y + k, z)) continue;
			int s = cells.world.state(x, y + k, z);
			if (s < 0 || !WalkPhysics.boxes(s, x, y + k, z).isEmpty()) break;
			return 20 + k / costs.vSwimUp;
		}
		return 120;
	}

	/** Walk, step, jump up or drop into the cardinal neighbour column. */
	private void neighbour(Node n, Cell here, int dx, int dz) {
		int cx = n.x + dx, cz = n.z + dz;
		double feet = here.feet();
		double reach = jumpReach(n);
		// Up as high as the jump reaches, then level - every cell there is, a ledge above and the floor under it both -
		// then down the column.
		for (int ny = n.y + Mth.ceil(reach); ny >= n.y; ny--) {
			Cell c = cells.cell(cx, ny, cz);
			if (!c.known()) return;
			if (!c.upright()) continue;
			double rise = c.feet() - feet;
			if (rise < -0.6) break;
			double height = c.crouch() || here.crouch() ? Pose.CROUCHING.height : Pose.STANDING.height;
			double top = Math.max(c.feet(), feet);
			if (!cells.clear(WalkCells.sweep(n.x, n.z, cx, cz, top, height))) continue;
			if (rise <= r.params().stepHeight() + 1.0E-6 || stepsUp(n.x, n.z, cx, cz, feet, c)) {
				offer(n, cx, ny, cz, false, Move.WALK, c.feet(), List.of(), null, null, walkCost(1, here, c));
			} else if (rise <= reach && here.room() >= Math.min(rise + height, WalkCells.MAX_ROOM) && (here.climb() || height == Pose.STANDING.height)) {
				// A jump (or, on a ladder, the climb) up onto it; the head needs the room over the take-off.
				offer(n, cx, ny, cz, false, Move.JUMP, c.feet(), List.of(), null, null, walkCost(1, here, c) + costs.jump + 2);
			}
		}
		hop(n, here, cx, cz);
		fall(n, here, cx, cz);
	}

	/**
	 * Over something low in the way into the cardinal neighbour at about the same height - an open trapdoor standing at the
	 * cell's edge, a one-high wall - where the physics says a running jump clears it: run in from the cell behind (or from
	 * here, standing), jump on the first tick from which the jump - held back while rising into the obstacle, then steered
	 * onto the cell's middle ({@link WalkController#hopForward}) - comes down there rather than on the obstacle's top. What
	 * the controller does live, tick for tick. Nothing is assumed about what can be jumped.
	 */
	private void hop(Node n, Cell here, int cx, int cz) {
		if (here.climb() || here.water() || here.room() < 2.6) return;
		int dx = cx - n.x, dz = cz - n.z;
		for (int ny = n.y + 1; ny >= n.y - 1; ny--) {
			Cell c = cells.cell(cx, ny, cz);
			if (!c.stand() || c.climb() || c.water() || Math.abs(c.feet() - here.feet()) > 0.6) continue;
			double top = Math.max(c.feet(), here.feet());
			if (cells.clear(WalkCells.sweep(n.x, n.z, cx, cz, top, Pose.STANDING.height))) return; // A walk there
			// Run in from as far back as the floor allows (here, one cell, two), the shortest run that clears it.
			boolean sprint = r.mode() != Mode.EFFICIENCY && r.params().canSprint();
			int ticks = -1;
			for (int back = 0; back <= MAX_RUN_UP && ticks < 0; back++) {
				if (back > 0) {
					Cell behind = cells.cell(n.x - dx * back, n.y, n.z - dz * back);
					if (!behind.stand() || Math.abs(behind.feet() - here.feet()) > 0.01) break;
				}
				Body start = new Body(n.x - dx * back + 0.5, here.feet(), n.z - dz * back + 0.5);
				ticks = WalkController.hopTicks(cells.world, r.params(), start, new Vec3(cx + 0.5, c.feet(), cz + 0.5), dx, dz, sprint);
			}
			if (ticks < 0) continue;
			offer(n, cx, ny, cz, false, Move.JUMP, c.feet(), List.of(), null, null, ticks + costs.jump + 2);
			return;
		}
	}

	/** Off the edge into column {@code cx, cz}: down to the first floor, if the fall is harmless and the column clear. */
	private void fall(Node n, Cell here, int cx, int cz) {
		double feet = here.feet();
		if (!cells.clear(WalkCells.sweep(n.x, n.z, cx, cz, feet, Pose.STANDING.height))) return;
		int deepest = Math.min(n.y - cells.world.bottomY(), r.falls().noFall() ? 400 : 128);
		for (int k = 1; k <= deepest; k++) {
			int ny = n.y - k;
			Cell c = cells.cell(cx, ny, cz);
			if (!c.known() || c.bad()) return;
			if (Double.isNaN(c.feet())) {
				if (!c.open()) return;
				continue;
			}
			double drop = feet - c.feet();
			if (!c.upright()) return;
			if (!c.climb() && !r.falls().harmless(drop, cells.world.state(cx, c.floorY(), cz), c.water())) return;
			if (!cells.clear(WalkCells.body(cx, cz, c.feet(), feet - c.feet() + Pose.STANDING.height))) return;
			if (!cells.harmless(WalkCells.body(cx, cz, c.feet(), feet - c.feet() + Pose.STANDING.height))) return;
			Move move = drop <= r.params().stepHeight() + 1.0E-6 ? Move.WALK : Move.FALL;
			offer(n, cx, ny, cz, false, move, c.feet(), List.of(), null, null, walkCost(1, here, c) + costs.fallTicks(drop));
			return;
		}
	}

	/** A diagonal walk on level ground (a step at most), both corner columns clear. */
	private void diagonal(Node n, Cell here, int dx, int dz) {
		int cx = n.x + dx, cz = n.z + dz;
		for (int ny = n.y + 1; ny >= n.y - 1; ny--) {
			Cell c = cells.cell(cx, ny, cz);
			if (!c.upright() || c.climb()) continue;
			double rise = c.feet() - here.feet();
			if (Math.abs(rise) > r.params().stepHeight() + 1.0E-6) return;
			double top = Math.max(c.feet(), here.feet());
			double height = c.crouch() || here.crouch() ? Pose.CROUCHING.height : Pose.STANDING.height;
			AABB sideA = WalkCells.body(cx, n.z, top, height), sideB = WalkCells.body(n.x, cz, top, height);
			if (!cells.clear(sideA) || !cells.clear(sideB) || !cells.harmless(sideA) || !cells.harmless(sideB)) return;
			// The body itself swept along the diagonal: whatever stands at the corner cells' edges (an open trapdoor, a
			// door, a fence post) is where the body passes, and the cells' middles say nothing of it.
			for (int i = 1; i < 10; i++) {
				double t = i / 10.0, px = n.x + 0.5 + dx * t, pz = n.z + 0.5 + dz * t;
				if (!cells.clear(new AABB(px - 0.3, top + 1.0E-4, pz - 0.3, px + 0.3, top + height, pz + 0.3))) return;
			}
			// Never cut a corner over a drop the body could slip into.
			if (!supported(cx, n.z, top) || !supported(n.x, cz, top)) return;
			offer(n, cx, ny, cz, false, Move.WALK, c.feet(), List.of(), null, null, walkCost(Math.sqrt(2), here, c));
			return;
		}
	}

	private boolean supported(int x, int z, double feet) {
		int y = Mth.floor(feet + 0.5 - 1.0E-6);
		Cell c = cells.cell(x, y, z);
		if (c.usable() && Math.abs(c.feet() - feet) <= 0.6) return true;
		Cell below = cells.cell(x, y - 1, z);
		return below.usable() && feet - below.feet() <= 1.01;
	}

	/** A running jump over {@code 1..MAX_GAP} gap columns to a floor up to one higher or three lower, landing harmlessly. */
	private void parkour(Node n, Cell here, int dx, int dz) {
		if (here.climb() || here.room() < 2.4) return;
		// Never off a block the plan itself places: the jump would leave from a block the server may not have taken yet,
		// and a gap is bridged across, not hopped from a tower built in it.
		if (pathChanges != null && pathChanges.containsKey(BlockPos.asLong(n.x, here.floorY(), n.z)) && !States.isAir(pathChanges.get(BlockPos.asLong(n.x, here.floorY(), n.z)))) return;
		double feet = here.feet();
		// The gap starts right here: the neighbour has no floor at this level (else it is a walk).
		Cell first = cells.cell(n.x + dx, n.y, n.z + dz);
		if (!first.known() || !Double.isNaN(first.feet())) return;
		Cell behind = cells.cell(n.x - dx, n.y, n.z - dz);
		boolean runUp = behind.stand() && Math.abs(behind.feet() - feet) < 0.01;
		double apex = costs.apex(r.params().jumpVelocity());
		for (int gap = 1; gap <= MAX_GAP; gap++) {
			int gx = n.x + dx * gap, gz = n.z + dz * gap;
			Cell g = cells.cell(gx, n.y, gz);
			if (!g.known() || !Double.isNaN(g.feet())) return; // A floor in the way: walk to it instead
			if (!cells.clear(WalkCells.body(gx, gz, feet, apex + Pose.STANDING.height - 0.05))) return;
			if (dangerBelow(gx, n.y, gz)) return;
			// Over water a jump comes down in it, short of any far bank: in from the edge (a fall), then swum.
			if (waterBelow(gx, n.y, gz)) return;
			int lx = gx + dx, lz = gz + dz;
			for (int ly = n.y + 1; ly >= n.y - 3; ly--) {
				Cell l = cells.cell(lx, ly, lz);
				if (!l.known()) return;
				if (l.water()) break;
				if (!l.stand()) continue;
				double rise = l.feet() - feet;
				if (rise > 1.0 + 1.0E-6 || !r.falls().harmless(-rise, cells.world.state(lx, l.floorY(), lz), l.water())) break;
				int reach = costs.gapReach(runUp, rise);
				if (gap > reach) break;
				double top = Math.max(feet + apex, l.feet()) + Pose.STANDING.height - 0.05;
				if (!cells.clear(WalkCells.body(n.x, n.z, feet, apex + Pose.STANDING.height - 0.05))
					|| !cells.clear(new AABB(lx + 0.2, l.feet() + 1.0E-4, lz + 0.2, lx + 0.8, top, lz + 0.8))) break;
				// Priced by its flight: a jump down a few blocks spends far longer in the air than its width suggests.
				double cost = Math.max((gap + 1) / costs.air, costs.flightTicks(r.params().jumpVelocity(), rise)) + costs.jump + costs.parkour;
				offer(n, lx, ly, lz, false, Move.PARKOUR, l.feet(), List.of(), null, null, cost);
				break;
			}
		}
	}

	private boolean waterBelow(int x, int y, int z) {
		for (int k = 0; k <= 4; k++) {
			int s = cells.world.state(x, y - k, z);
			if (s < 0) return false;
			if (States.hasFluid(s)) return true;
			if (!WalkPhysics.boxes(s, x, y - k, z).isEmpty()) return false;
		}
		return false;
	}

	private boolean dangerBelow(int x, int y, int z) {
		for (int k = 1; k <= 4; k++) {
			int s = cells.world.state(x, y - k, z);
			if (s < 0) return true;
			if (cells.isBad(s, true) && !States.isAir(s)) return true;
			if (!WalkPhysics.boxes(s, x, y - k, z).isEmpty()) return false;
		}
		return false;
	}

	/** Up or down a ladder (vines...), from a cell the climb holds. */
	private void climb(Node n, Cell here) {
		if (!here.climb()) jumpToLadder(n, here);
		if (!here.climb() && !cells.cell(n.x, n.y + 1, n.z).climb()) {
			if (!cells.cell(n.x, n.y - 1, n.z).climb()) return;
		}
		Cell up = cells.cell(n.x, n.y + 1, n.z);
		// Up the climb, and off its top onto the floor right above (the top of a scaffolding tower).
		if (here.climb() && up.upright() && (up.climb() || up.feet() - here.feet() <= 1.01)
			&& cells.clear(WalkCells.body(n.x, n.z, here.feet() + 0.01, up.feet() - here.feet() + Pose.STANDING.height))) {
			offer(n, n.x, n.y + 1, n.z, false, Move.CLIMB, up.feet(), List.of(), null, null, (up.feet() - here.feet()) / costs.climbUp);
		}
		Cell down = cells.cell(n.x, n.y - 1, n.z);
		if (down.upright() && (down.climb() || here.climb()) && !Double.isNaN(down.feet()) && here.feet() - down.feet() <= 1.01
			&& cells.clear(WalkCells.body(n.x, n.z, down.feet(), here.feet() - down.feet() + Pose.STANDING.height))) {
			offer(n, n.x, n.y - 1, n.z, false, Move.CLIMB, down.feet(), List.of(), null, null, (here.feet() - down.feet()) / costs.climbDown);
		}
	}

	/**
	 * A ladder starting above the floor (its bottom rungs missing): a jump straight up carries the feet into its lowest
	 * cell, and the climb takes over from there - as high as the jump reaches (one cell, more on Jump Boost).
	 */
	private void jumpToLadder(Node n, Cell here) {
		if (!here.stand()) return;
		double reach = jumpReach(n);
		for (int k = 1; k <= Math.floor(reach); k++) {
			Cell c = cells.cell(n.x, n.y + k, n.z);
			if (!c.known() || c.bad()) return;
			if (!c.climb()) {
				if (!c.open()) return;
				continue;
			}
			double rise = c.feet() - here.feet();
			if (rise > reach || !cells.clear(WalkCells.body(n.x, n.z, here.feet(), rise + Pose.STANDING.height))) return;
			offer(n, n.x, n.y + k, n.z, false, Move.CLIMB, c.feet(), List.of(), null, null, costs.jump + 2 + rise / costs.climbUp);
			return;
		}
	}

	/**
	 * Through a 1-high tunnel, crawling; out of it (room to stand or crouch) the pose comes back by itself. Level or a step
	 * up, or off an edge down onto whatever the fall lands on unharmed - crawling or not.
	 */
	private void crawl(Node n, Cell here, int dx, int dz) {
		int cx = n.x + dx, cz = n.z + dz;
		double feet = here.feet();
		int deepest = Math.min(n.y - cells.world.bottomY(), r.falls().noFall() ? 400 : 128);
		for (int ny = n.y + 1; ny >= n.y - deepest; ny--) {
			Cell c = cells.cell(cx, ny, cz);
			if (!c.known() || (c.bad() && !Double.isNaN(c.feet()))) return;
			if (!c.usable() || c.climb()) continue;
			double drop = feet - c.feet();
			if (-drop > r.params().stepHeight() + 1.0E-6) return;
			if (!cells.clear(WalkCells.sweep(n.x, n.z, cx, cz, Math.max(feet, c.feet()), Pose.CRAWLING.height))) return;
			double cost = 1 / costs.vSneak;
			if (drop > r.params().stepHeight() + 1.0E-6) {
				// Off the edge: the column down to the landing clear, and the landing harmless.
				AABB column = WalkCells.body(cx, cz, c.feet(), drop + Pose.CRAWLING.height);
				if (!cells.clear(column) || !cells.harmless(column)) return;
				if (!r.falls().harmless(drop, cells.world.state(cx, c.floorY(), cz), c.water())) return;
				cost += costs.fallTicks(drop);
			}
			offer(n, cx, ny, cz, c.crawlOnly(), drop > r.params().stepHeight() + 1.0E-6 ? Move.FALL : Move.WALK, c.feet(), List.of(), null, null, cost);
			return;
		}
	}

	/**
	 * Up from a crawl by mining what is over the body here: the blocks in this column a standing body would be in. The
	 * pose comes back by itself once they are gone.
	 *
	 * @return whether it can be done (and was offered)
	 */
	private boolean standUp(Node n, Cell here) {
		if (here.climb() || here.water()) return false;
		double feet = here.feet();
		AABB body = WalkCells.body(n.x, n.z, feet, Pose.STANDING.height);
		List<BlockPos> breaks = new ArrayList<>();
		int ticks = 0;
		for (int y = Mth.floor(feet); y <= Mth.floor(feet + Pose.STANDING.height - 1.0E-6); y++) {
			int s = cells.world.state(n.x, y, n.z);
			if (s < 0) return false;
			boolean inBody = false;
			for (AABB b : WalkPhysics.boxes(s, n.x, y, n.z)) if (b.move(n.x, y, n.z).intersects(body)) inBody = true;
			if (!inBody) continue;
			int t = breakTicks(n.x, y, n.z);
			if (t < 0 || !cells.mineable(n.x, y, n.z)) return false;
			breaks.add(new BlockPos(n.x, y, n.z));
			ticks += t + MINE_EXTRA;
		}
		if (breaks.isEmpty()) return false;
		if (r.paired() && breaks.size() > 1) ticks = pairedTicks(breaks);
		BlockSource mined = new Overlay(cells.world, breaks, States.AIR);
		// Nothing of the neighbours' in the way either (mineable already keeps out what would fall or flow in).
		if (!WalkPhysics.empty(mined, body.deflate(1.0E-7)) || !cells.harmless(body)) return false;
		offer(n, n.x, n.y, n.z, false, Move.WALK, feet, List.copyOf(breaks), null, null, ticks);
		return true;
	}

	/**
	 * Into the cardinal neighbour under a hand-openable trapdoor at head height, closed over the head to crawl: one
	 * already there (opened first if closed), or with placing allowed and a trapdoor carried, one placed against a solid
	 * block beside that head cell. Open, it stands against its wall and leaves the way in clear; closed, it lies across
	 * the cell at 1.0-1.19 and squeezes the body into a crawl.
	 */
	private void enterCrawl(Node n, Cell here, int dx, int dz) {
		int ax = n.x + dx, az = n.z + dz, ay = n.y;
		Cell a = cells.cell(ax, ay, az);
		if (!a.known() || a.bad() || a.climb()) return;
		BlockPos head = new BlockPos(ax, ay + 1, az);
		int existing = cells.world.state(ax, ay + 1, az);
		if (existing < 0) return;
		// The trapdoor must close at the feet + 1.0: the feet on a full block's top.
		double feet;
		Cell a0 = a;
		if (WalkCells.handTrapdoor(existing)) {
			if (!r.interact()) return; // Shut over the head: a click
			int below = cells.world.state(ax, ay - 1, az);
			if (below < 0 || WalkPhysics.boxes(below, ax, ay - 1, az).isEmpty()) return;
			feet = ay;
			if (!fitsCrawlEntry(n, here, ax, ay, az, head, existing, feet)) return;
			offer(n, ax, ay, az, true, Move.ENTER_CRAWL, feet, List.of(), null, null, walkCost(1, here, a0) + TRAPDOOR_TICKS);
			return;
		}
		if (!r.place() || !r.interact() || r.trapdoor() == null || !a.stand() || Math.abs(a.feet() - ay) > 1.0E-6) return;
		if (!cells.placeable(ax, ay + 1, az)) return;
		// Only worth it in front of somewhere to crawl: the cell beyond is crawl-only.
		Cell beyond = cells.cell(ax + dx, ay, az + dz);
		if (!beyond.crawlOnly()) return;
		for (Direction side : Direction.HORIZONTAL) {
			if (side.getStepX() == -dx && side.getStepZ() == -dz) continue; // Never on the way in
			if (!cells.solidFace(ax + side.getStepX(), ay + 1, az + side.getStepZ())) continue;
			int placed = States.trapdoorState(r.trapdoor(), side.getOpposite(), false);
			if (!fitsCrawlEntry(n, here, ax, ay, az, head, placed, ay)) continue;
			offer(n, ax, ay, az, true, Move.ENTER_CRAWL, ay, List.of(), head, side, walkCost(1, here, a0) + TRAPDOOR_TICKS + PLACE_PENALTY);
			return;
		}
	}

	private boolean fitsCrawlEntry(Node n, Cell here, int ax, int ay, int az, BlockPos head, int trapdoor, double feet) {
		BlockSource open = new Overlay(cells.world, head, States.with(trapdoor, BlockStateProperties.OPEN, true));
		BlockSource closed = new Overlay(cells.world, head, States.with(trapdoor, BlockStateProperties.OPEN, false));
		double top = Math.max(here.feet(), feet);
		if (!WalkPhysics.empty(open, WalkCells.sweep(n.x, n.z, ax, az, top, Pose.STANDING.height))) return false;
		if (!WalkPhysics.empty(closed, WalkCells.body(ax, az, feet, Pose.CRAWLING.height).deflate(1.0E-7))) return false;
		return !WalkPhysics.empty(closed, WalkCells.body(ax, az, feet, Pose.CROUCHING.height).deflate(1.0E-7));
	}

	/** A block placed under the cardinal neighbour (against the side of the block underfoot), then onto it. */
	private void bridge(Node n, Cell here, int dx, int dz) {
		if (n.placed >= r.scaffold() || here.climb() || Math.abs(here.feet() - n.y) > 1.0E-6 || here.floorY() != n.y - 1) return;
		// Clicked against the side of the block underfoot - or, with airplace, against nothing.
		boolean face = cells.solidFace(n.x, n.y - 1, n.z);
		if (!face && !r.airPlace()) return;
		int cx = n.x + dx, cz = n.z + dz;
		Cell c = cells.cell(cx, n.y, cz);
		if (!c.known() || !Double.isNaN(c.feet()) || !c.open() || c.bad()) return;
		if (!cells.placeable(cx, n.y - 1, cz)) return;
		AABB body = WalkCells.body(cx, cz, n.y, Pose.STANDING.height);
		if (!cells.clear(body) || !cells.harmless(body)) return;
		if (!cells.clear(WalkCells.sweep(n.x, n.z, cx, cz, n.y, Pose.STANDING.height))) return;
		Direction against = face ? Direction.getNearest(-dx, 0, -dz) : null;
		// Sneaked out to the edge to click the face; airplaced from where the body stands, walked on at the gait's pace.
		double walk = face ? 1 / costs.vSneak + 8 : 1 / costs.v + 4;
		offer(n, cx, n.y, cz, false, Move.BRIDGE, n.y, List.of(), new BlockPos(cx, n.y - 1, cz), against, walk + PLACE_PENALTY);
	}

	/** A jump with a block placed under the feet at the top of it (against the top of the block underfoot). */
	private void pillar(Node n, Cell here) {
		if (n.placed >= r.scaffold() || here.climb() || Math.abs(here.feet() - n.y) > 1.0E-6) return;
		boolean face = cells.solidFace(n.x, n.y - 1, n.z);
		if (!face && !r.airPlace()) return;
		if (!cells.placeable(n.x, n.y, n.z) || r.params().jumpVelocity() < 0.42 - 1.0E-6) return;
		List<BlockPos> breaks = new ArrayList<>();
		int topY = n.y + 2;
		int above = cells.world.state(n.x, topY, n.z);
		if (above < 0) return;
		if (!cells.clear(WalkCells.body(n.x, n.z, n.y + 1, Pose.STANDING.height))) {
			// Only the block over the head may be in the way, and only with mining.
			if (!r.mine() || !cells.mineable(n.x, topY, n.z) || breakTicks(n.x, topY, n.z) < 0) return;
			breaks.add(new BlockPos(n.x, topY, n.z));
			if (!WalkPhysics.empty(new Overlay(cells.world, breaks.getFirst(), States.AIR),
				WalkCells.body(n.x, n.z, n.y + 1, Pose.STANDING.height))) return;
		}
		if (!cells.harmless(WalkCells.body(n.x, n.z, n.y + 1, Pose.STANDING.height))) return;
		double cost = 12 + costs.jump + PLACE_PENALTY + (breaks.isEmpty() ? 0 : breakTicks(n.x, topY, n.z) + MINE_EXTRA);
		offer(n, n.x, n.y + 1, n.z, false, Move.PILLAR, n.y + 1, breaks, new BlockPos(n.x, n.y, n.z), face ? Direction.DOWN : null, cost);
	}

	/** Mining through to the cardinal neighbour: level (feet and head blocks) or one up (with the block over the head here). */
	private void mineThrough(Node n, Cell here, int dx, int dz) {
		if (here.climb()) return;
		int cx = n.x + dx, cz = n.z + dz;
		double feet = here.feet();
		for (int rise = 0; rise <= 1; rise++) {
			int ny = n.y + rise;
			// The floor there must already be solid to stand on: never mined into the air.
			int floor = cells.world.state(cx, ny - 1, cz);
			if (floor < 0) return;
			double floorTop = topOf(floor, cx, ny - 1, cz);
			if (floorTop < 0.99 || cells.isBad(floor, false)) continue;
			if (rise == 1 && (r.params().jumpVelocity() < 0.42 - 1.0E-6 || Math.abs(feet - n.y) > 1.0E-6)) continue;
			List<BlockPos> breaks = new ArrayList<>();
			int ticks = 0;
			int[][] cellsToClear = rise == 0 ? new int[][] {{cx, ny, cz}, {cx, ny + 1, cz}} : new int[][] {{n.x, n.y + 2, n.z}, {cx, ny, cz}, {cx, ny + 1, cz}};
			boolean ok = true;
			for (int[] p : cellsToClear) {
				int s = cells.world.state(p[0], p[1], p[2]);
				if (s < 0) {
					ok = false;
					break;
				}
				if (WalkPhysics.boxes(s, p[0], p[1], p[2]).isEmpty() && !cells.isBad(s, true)) continue;
				int t = breakTicks(p[0], p[1], p[2]);
				if (t < 0 || !cells.mineable(p[0], p[1], p[2])) {
					ok = false;
					break;
				}
				breaks.add(new BlockPos(p[0], p[1], p[2]));
				ticks += t + MINE_EXTRA;
			}
			if (!ok || breaks.isEmpty()) continue;
			if (r.paired() && breaks.size() > 1) ticks = pairedTicks(breaks);
			BlockSource mined = new Overlay(cells.world, breaks, States.AIR);
			double nfeet = ny - 1 + floorTop;
			if (!WalkPhysics.empty(mined, WalkCells.sweep(n.x, n.z, cx, cz, Math.max(feet, nfeet), Pose.STANDING.height))) continue;
			if (!WalkPhysics.empty(mined, WalkCells.body(cx, cz, nfeet, Pose.STANDING.height))) continue;
			if (!cells.harmless(WalkCells.body(cx, cz, nfeet, Pose.STANDING.height))) continue;
			Move move = rise == 0 ? Move.WALK : Move.JUMP;
			offer(n, cx, ny, cz, false, move, nfeet, List.copyOf(breaks), null, null, walkCost(1, here, here) + ticks + (rise == 1 ? costs.jump + 2 : 0));
		}
	}

	/** The floor mined away and down onto the block under it. */
	private void mineDown(Node n, Cell here) {
		if (here.climb() || here.floorY() != n.y - 1 || !cells.mineable(n.x, n.y - 1, n.z)) return;
		int ticks = breakTicks(n.x, n.y - 1, n.z);
		if (ticks < 0) return;
		Cell below = cells.cell(n.x, n.y - 1, n.z);
		int under = cells.world.state(n.x, n.y - 2, n.z);
		if (under < 0) return;
		double top = topOf(under, n.x, n.y - 2, n.z);
		if (top <= 0.5 || cells.isBad(under, false) || below.bad()) return;
		double feet = n.y - 2 + top;
		offer(n, n.x, n.y - 1, n.z, false, Move.MINE_DOWN, feet, List.of(new BlockPos(n.x, n.y - 1, n.z)), null, null,
			ticks + MINE_EXTRA + costs.fallTicks(here.feet() - feet));
	}

	// Costs

	private double walkCost(double distance, Cell from, Cell to) {
		double v = from.water() || to.water() ? costs.vWater : from.crouch() || to.crouch() ? costs.vSneak : costs.v;
		return distance / v * Math.max(from.slow(), to.slow());
	}

	/**
	 * Mined in pairs: each pair takes as long as its slower block, the faster finishing on its speed-mined 70% alongside -
	 * what PacketMine's double break gives.
	 */
	private int pairedTicks(List<BlockPos> breaks) {
		int total = 0;
		for (int i = 0; i < breaks.size(); i += 2) {
			int a = breakTicks(breaks.get(i).getX(), breaks.get(i).getY(), breaks.get(i).getZ());
			int b = i + 1 < breaks.size() ? breakTicks(breaks.get(i + 1).getX(), breaks.get(i + 1).getY(), breaks.get(i + 1).getZ()) : 0;
			total += Math.max(a, (int) Math.ceil(b * 0.7)) + MINE_EXTRA;
		}
		return total;
	}

	private int breakTicks(int x, int y, int z) {
		int s = cells.world.state(x, y, z);
		return s < 0 ? -1 : r.breakTime().ticks(s);
	}

	private static double topOf(int s, int x, int y, int z) {
		double top = -1;
		for (AABB b : WalkPhysics.boxes(s, x, y, z)) {
			if (b.maxX() > 0.2 && b.minX() < 0.8 && b.maxZ() > 0.2 && b.minZ() < 0.8) top = Math.max(top, b.maxY());
		}
		return top;
	}

	/** How high the jump from this cell rises: the take-off speed after its floor's multiplier (honey halves it). */
	private double jumpReach(Node n) {
		Cell here = cells.cell(n.x, n.y, n.z);
		if (here.climb()) return 1.0 + 0.6; // The climb lifts the body as far as the ladder goes; one block and a step past its top
		if (here.water()) return 1.0; // Out of water: the swim up and the 0.3 hop against the bank
		int floor = cells.world.state(n.x, here.floorY(), n.z);
		int at = cells.world.state(n.x, n.y, n.z);
		float multiplier = at >= 0 && States.jumpFactor(at) != 1.0F ? States.jumpFactor(at)
			: floor >= 0 ? States.jumpFactor(floor) : 1.0F;
		return costs.apex(r.params().jumpStrength() * multiplier + r.params().jumpBoost()) - 0.05;
	}

	/**
	 * Whether a rise of more than a step is still walked: the block's half on this side is low enough to step onto, and
	 * the rest a second step from there (stairs).
	 */
	private boolean stepsUp(int x, int z, int cx, int cz, double feet, Cell c) {
		int fy = c.floorY();
		int s = cells.world.state(cx, fy, cz);
		if (s < 0) return false;
		double step = r.params().stepHeight() + 1.0E-6;
		double nearTop = -1;
		double minX = cx < x ? 0.5 : 0, maxX = cx > x ? 0.5 : 1, minZ = cz < z ? 0.5 : 0, maxZ = cz > z ? 0.5 : 1;
		if (cx == x) {
			minX = 0.2;
			maxX = 0.8;
		}
		if (cz == z) {
			minZ = 0.2;
			maxZ = 0.8;
		}
		for (AABB b : WalkPhysics.boxes(s, cx, fy, cz)) {
			if (b.maxX() > minX && b.minX() < maxX && b.maxZ() > minZ && b.minZ() < maxZ) nearTop = Math.max(nearTop, b.maxY());
		}
		if (nearTop < 0) return false;
		double middle = fy + nearTop;
		return middle - feet <= step && c.feet() - middle <= step;
	}

	// Physics-derived prices

	/** The mode's prices, worked out from the physics: speeds, jump reach and run-up gap tables. */
	static final class Costs {
		/** Plain-ground speed in the mode's gait, blocks a tick. */
		double v;
		double vSneak;
		/** Through still water: 0.02 of acceleration a tick under 0.8 drag. */
		double vWater = 0.02 * 0.98 / (1 - 0.8);
		/**
		 * Under water: sprint-swimming 0.02 a tick under 0.9 drag, up or down as the look (measured in the physics: 0.168 up at
		 * 60 degrees, more down); without sprint, paddled under 0.8 drag, up on the jump key and down on sneak.
		 */
		double vSwim, vSwimUp, vSwimDown;
		/** Speed through the air on a parkour jump. */
		double air;
		double climbUp = 0.1176, climbDown = 0.15;
		/** Extra ticks a jump costs: none for Performance, food for Balanced, a lot for Efficiency. */
		double jump;
		double parkour;
		/** [run-up][rise + 3]: the widest gap jumped (rise -3..+1), see {@link #gapReach}. */
		final int[][] reach = new int[2][5];
		private final Params params;

		private Costs(Params params) {
			this.params = params;
		}

		static Costs of(Params params, Mode mode) {
			Costs c = new Costs(params);
			boolean sprint = mode != Mode.EFFICIENCY && params.canSprint();
			double walk = gaitSpeed(params, false, false, false);
			double sprinting = gaitSpeed(params, sprint, false, false);
			c.vSneak = gaitSpeed(params, false, true, false);
			switch (mode) {
				case PERFORMANCE -> {
					c.v = sprint ? gaitSpeed(params, true, false, true) : walk;
					c.jump = 0;
					c.parkour = 2;
				}
				case BALANCED -> {
					c.v = sprinting;
					c.jump = 3;
					c.parkour = 8;
				}
				case EFFICIENCY -> {
					c.v = walk;
					c.jump = 15;
					c.parkour = 40;
				}
			}
			c.air = Math.max(sprint ? 0.3 : 0.22, c.v);
			c.vSwim = sprint ? 0.02 * 0.98 * 0.9 / (1 - 0.9) : c.vWater;
			c.vSwimUp = sprint ? 0.165 : 0.13;
			c.vSwimDown = sprint ? 0.2 : 0.18;
			for (int run = 0; run < 2; run++) {
				for (int rise = -3; rise <= 1; rise++) c.reach[run][rise + 3] = widestGap(params, sprint, run == 1, rise);
			}
			return c;
		}

		int gapReach(boolean runUp, double rise) {
			int r = (int) Math.max(-3, Math.min(1, Math.floor(rise + 1.0E-6)));
			return reach[runUp ? 1 : 0][r + 3];
		}

		/** How high a jump taking off at {@code velocity} rises. */
		double apex(double velocity) {
			double y = 0, vy = velocity, best = 0;
			for (int i = 0; i < 40 && vy > 0; i++) {
				y += vy;
				best = Math.max(best, y);
				vy = (vy - params.gravity()) * 0.98F;
			}
			return best;
		}

		/** Ticks in the air of a jump taking off at {@code velocity} until it comes down {@code rise} above the take-off. */
		double flightTicks(double velocity, double rise) {
			double y = 0, vy = velocity;
			int t = 0;
			while (t < 200) {
				y += vy;
				vy = (vy - params.gravity()) * 0.98F;
				t++;
				if (vy < 0 && y <= rise) break;
			}
			return t;
		}

		/** Ticks falling {@code drop} blocks from a standstill. */
		double fallTicks(double drop) {
			if (drop <= 0) return 0;
			double y = 0, vy = 0;
			int t = 0;
			while (y < drop && t < 200) {
				vy = (vy - params.gravity()) * 0.98F;
				y -= vy;
				t++;
			}
			return t;
		}
	}

	/** Steady speed on flat stone, from the physics. */
	static double gaitSpeed(Params params, boolean sprint, boolean sneak, boolean bunnyHop) {
		BlockSource flat = new Flat();
		Body b = new Body(0.5, 0, 0.5);
		Input in = new Input(-90, 1, 0, bunnyHop, sneak, sprint);
		for (int i = 0; i < 60; i++) WalkPhysics.tick(flat, params, b, in);
		double x0 = b.x;
		for (int i = 0; i < 120; i++) WalkPhysics.tick(flat, params, b, in);
		return (b.x - x0) / 120;
	}

	/**
	 * The widest gap a running jump clears, from the physics: a run from the take-off cell's middle (or, with a run-up,
	 * from the middle of the cell behind it), the jump on the last tick on the ground, and a landing with the body's middle
	 * at least {@value #LAND_MARGIN} into the landing column (slack for steering). Holding forward all the way, as the controller does.
	 */
	static int widestGap(Params params, boolean sprint, boolean runUp, int rise) {
		int widest = 0;
		for (int gap = 1; gap <= MAX_GAP; gap++) {
			if (!clears(params, sprint, runUp ? 1.5 : 0.5, gap, rise)) break;
			widest = gap;
		}
		return widest;
	}

	static boolean clears(Params params, boolean sprint, double runUp, int gap, int rise) {
		BlockSource world = new Gap(gap, rise);
		Body b = new Body(-runUp, 0, 0.5);
		boolean airborne = false;
		for (int t = 0; t < 80; t++) {
			Body probe = b.copy();
			WalkPhysics.tick(world, params, probe, new Input(-90, 1, 0, false, false, sprint));
			boolean jump = b.onGround && !probe.onGround && b.x < 0.5;
			WalkPhysics.tick(world, params, b, new Input(-90, 1, 0, jump, false, sprint));
			airborne |= !b.onGround;
			if (airborne && b.onGround) return Math.abs(b.y - rise) < 0.01 && b.x >= gap + LAND_MARGIN;
			if (b.y < Math.min(0, rise) - 1.5) return false;
		}
		return false;
	}

	/** Flat stone under y 0, everywhere. */
	private static final class Flat implements BlockSource {
		@Override
		public int state(int x, int y, int z) {
			return y < 0 && y >= -2 ? States.STONE : States.AIR;
		}

		@Override
		public boolean loaded(int x, int z) {
			return true;
		}

		@Override
		public int bottomY() {
			return -64;
		}

		@Override
		public int topY() {
			return 320;
		}
	}

	/** A take-off floor ending at x 0, {@code gap} columns of air, and a landing floor {@code rise} higher (lower when negative). */
	private record Gap(int gap, int rise) implements BlockSource {
		@Override
		public int state(int x, int y, int z) {
			if (x < 0 && y < 0 && y >= -2) return States.STONE;
			if (x >= gap && y < rise && y >= rise - 2) return States.STONE;
			return States.AIR;
		}

		@Override
		public boolean loaded(int x, int z) {
			return true;
		}

		@Override
		public int bottomY() {
			return -64;
		}

		@Override
		public int topY() {
			return 320;
		}
	}

	/** A world with some blocks replaced: a planned mine or placement, judged before it happens. */
	static final class Overlay implements BlockSource {
		private final BlockSource world;
		private final Map<Long, Integer> changes;

		Overlay(BlockSource world, BlockPos pos, int state) {
			this(world, List.of(pos), state);
		}

		Overlay(BlockSource world, List<BlockPos> positions, int state) {
			this.world = world;
			this.changes = new java.util.HashMap<>();
			for (BlockPos p : positions) changes.put(p.asLong(), state);
		}

		Overlay(BlockSource world, Map<Long, Integer> changes) {
			this.world = world;
			this.changes = changes;
		}

		@Override
		public int state(int x, int y, int z) {
			Integer changed = changes.get(BlockPos.asLong(x, y, z));
			if (changed != null && world.loaded(x, z)) return changed;
			return world.state(x, y, z);
		}

		@Override
		public boolean loaded(int x, int z) {
			return world.loaded(x, z);
		}

		@Override
		public int bottomY() {
			return world.bottomY();
		}

		@Override
		public int topY() {
			return world.topY();
		}
	}

	// Heap

	private void push(Node n) {
		if (heapSize == heap.length) heap = java.util.Arrays.copyOf(heap, heapSize * 2);
		heap[heapSize] = n;
		n.heap = heapSize;
		up(heapSize++);
	}

	private Node pop() {
		Node top = heap[0];
		top.heap = -1;
		heapSize--;
		if (heapSize > 0) {
			heap[0] = heap[heapSize];
			heap[0].heap = 0;
			down(0);
		}
		heap[heapSize] = null;
		return top;
	}

	private void up(int i) {
		Node n = heap[i];
		while (i > 0) {
			int p = (i - 1) >> 1;
			if (heap[p].f <= n.f) break;
			heap[i] = heap[p];
			heap[i].heap = i;
			i = p;
		}
		heap[i] = n;
		n.heap = i;
	}

	private void down(int i) {
		Node n = heap[i];
		while (true) {
			int c = 2 * i + 1;
			if (c >= heapSize) break;
			if (c + 1 < heapSize && heap[c + 1].f < heap[c].f) c++;
			if (heap[c].f >= n.f) break;
			heap[i] = heap[c];
			heap[i].heap = i;
			i = c;
		}
		heap[i] = n;
		n.heap = i;
	}
}
