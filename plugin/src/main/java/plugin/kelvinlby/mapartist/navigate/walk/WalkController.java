package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.mc.block.Block;
import com.zenith.mc.block.properties.api.BlockStateProperties;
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
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.Move;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.Path;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.Step;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Walks a {@link Path} one tick at a time: which keys to hold, which way to face, and which block to mine, place or
 * click - worked out from the player's movement state and the blocks alone (no game calls), so the same code runs in
 * game and in the closed-loop tests against {@link WalkPhysics}.
 *
 * <ul>
 *   <li>Straight runs are aimed down their far end, turns braked into just early enough that the drift (the speed times
 *       the ground friction's geometric tail) ends on the cell, and an edge never walked off by accident: a tick that
 *       would leave the ground where nothing is planned holds sneak instead, and vanilla's ledge clip keeps the feet on.</li>
 *   <li>Jumps go on the last tick before the body would run into the step (none where the block steps up like stairs);
 *       parkour jumps on the last tick on the ground, after the physics says the jump lands - else it runs up from the
 *       cell behind, or gives the move up for another way. Performance sprint-jumps along straight level runs wherever
 *       the physics lands the hop on the path.</li>
 *   <li>Sneak is held ahead of 1.5-high ceilings; a crawl is entered by standing under a trapdoor and closing it.</li>
 * </ul>
 * The path ahead is checked against the blocks every tick: anything changed (or an effect that changes the jump) asks for
 * a new plan, and the controller only walks the part still good.
 */
public final class WalkController {
	public enum ActionKind { BREAK, PLACE, INTERACT }

	/**
	 * A block to work on this tick: mine {@code pos}, place a block into {@code pos} against its neighbour toward
	 * {@code against} (clicking {@code hit}), or click {@code pos} (a trapdoor).
	 */
	public record Action(ActionKind kind, BlockPos pos, Direction against, Vec3 hit, boolean trapdoor) {}

	public enum Signal {
		NONE,
		/** Plan again: from the target of step {@link Command#replanFrom} (kept up to there), or from the player when -1. */
		REPLAN,
		ARRIVED
	}

	/**
	 * @param failed the move just given up on (its {@link Step#key()}), for the planner to leave out; 0 when none
	 */
	public record Command(Input input, Action action, String status, Signal signal, int replanFrom, long failed) {}

	private static final double GROUND_FRICTION = 0.6 * 0.91;
	private static final double AIR_FRICTION = 0.91;
	/** Ticks the steering looks ahead for the speed it leaves to die down ({@link #steerClimbing}). */
	private static final int COAST_TICKS = 30;
	/** Ticks a block may take to show up after its place went out, before it is placed again. */
	private static final int PLACE_WAIT = 12;
	private static final int TRAPDOOR_WAIT = 12;
	/** Steps checked against the blocks every tick. */
	private static final int CHECK_AHEAD = 8;
	/** Ask for the next leg of a partial path this many steps before its end. */
	private static final int CONTINUE_BEFORE = 30;
	/**
	 * How many steps ahead the body is looked for on the path: past the farthest a sprint-jump may land ({@link #hopLands}
	 * takes landings six steps on), or a hop reads as off the path and the walk stops for a new one.
	 */
	private static final int FIND_AHEAD = 8;
	/** Steps kept as they are when the rest of the path is planned again ({@link #refresh}). */
	private static final int COMMITTED = 4;
	/** How near the current step's target an off-path body still steers back to it while a new path is planned. */
	private static final double REJOIN = 1.6;

	private final Set<Block> forbidden;
	private Path path;
	private List<Step> steps = List.of();
	private int index;
	private WalkPlanner.Goal goal;
	private Mode mode = Mode.BALANCED;

	private enum Phase { WORK, BACKUP, MOVE, OPEN, ENTER, CLOSE }

	private Phase phase = Phase.WORK;
	private int stepTicks, waitTicks, attempts;
	private boolean backedUp;
	/** Steps of level way a sprint-jump may be looked at landing on, Jump Boost's long ones included. */
	private static final int HOP_REACH = 16;
	/** A Performance sprint-jump along a level run is in the air: the run's steps are passed over, not stood on. */
	private boolean hopping;
	private int replanPendingFrom = Integer.MIN_VALUE;
	private int pendingTicks;
	private String status = "waiting for a path";
	/** Why this tick's keys hold sneak, null when they do not (or no site said): for the walk's debug trace. */
	private String sneakWhy;
	private float lastYaw;
	private boolean swimming; // This tick: the body touches water
	private BlockSource world; // This tick's blocks
	private Params params; // This tick's physics

	public WalkController(Set<Block> forbidden) {
		this.forbidden = forbidden;
	}

	public void setGoal(WalkPlanner.Goal goal, Mode mode) {
		this.goal = goal;
		this.mode = mode;
	}

	public WalkPlanner.Goal goal() {
		return goal;
	}

	public List<Step> steps() {
		return steps;
	}

	public int index() {
		return index;
	}

	public Path path() {
		return path;
	}

	public boolean hasPath() {
		return path != null;
	}

	public void clear() {
		path = null;
		steps = List.of();
		index = 0;
		resetStep();
		replanPendingFrom = Integer.MIN_VALUE;
	}

	/**
	 * Takes a new path in: a whole one ({@code from} -1), or the next leg from the target of step {@code from} of the path
	 * being walked, which replaces everything after that step.
	 */
	public void accept(Path next, int from) {
		if (from < 0 || path == null) {
			replanPendingFrom = Integer.MIN_VALUE;
			path = next;
			steps = next.steps();
			index = 0;
			resetStep();
			return;
		}
		// A next leg asked for on a path since replaced arrives late: it fits this one only if it starts where step
		// {@code from} of this one ends. Taking it as a whole path instead walked off to wherever that old path ended.
		if (from >= steps.size() || next.steps().isEmpty() || !steps.get(from).to().equals(next.steps().getFirst().from())) return;
		replanPendingFrom = Integer.MIN_VALUE;
		List<Step> joined = new ArrayList<>(steps.subList(0, from + 1));
		joined.addAll(next.steps());
		steps = List.copyOf(joined);
		path = new Path(steps, next.complete(), next.status(), next.generation(), next.expanded());
		if (index > steps.size()) index = steps.size();
	}

	/**
	 * The blocks the path still has to mine, in the order it needs them: the current step's, then those of the steps after
	 * it, as far as {@code reach} blocks of the way ahead - for a miner that works ahead (PacketMine) to have them broken
	 * before the walk gets there.
	 */
	public List<BlockPos> upcomingBreaks(BlockSource world, double reach) {
		List<BlockPos> out = new ArrayList<>();
		double along = 0;
		for (int i = index; i < steps.size() && along <= reach; i++) {
			Step s = steps.get(i);
			for (BlockPos pos : s.breaks()) {
				int state = world.state(pos.getX(), pos.getY(), pos.getZ());
				if (state >= 0 && !WalkPhysics.boxes(state, pos.getX(), pos.getY(), pos.getZ()).isEmpty()) out.add(pos);
			}
			along += Math.sqrt(s.from().distSqr(s.to()));
		}
		return out;
	}

	/**
	 * Has the rest of the path planned again in the background, from the current step's target, while it is walked on:
	 * the physics or the entities around changed what it was priced for, but nothing in it is wrong yet.
	 */
	public void refresh() {
		// The next few steps stay as they are: a jump under way was aimed down them, and an equally good route
		// spliced in behind it had the jump land off the new path.
		if (path != null && index < steps.size()) askFrom(Math.min(steps.size() - 1, index + COMMITTED));
	}

	public String status() {
		return status;
	}

	/** Why the last tick's keys held sneak, null when they did not or no site recorded it. */
	public String sneakWhy() {
		return sneakWhy;
	}

	private void resetStep() {
		phase = Phase.WORK;
		stepTicks = 0;
		waitTicks = 0;
		attempts = 0;
		backedUp = false;
	}

	// Tick

	public Command tick(BlockSource world, Body b, Params p) {
		sneakWhy = null;
		this.world = world;
		this.params = p;
		WalkCells cells = new WalkCells(world, forbidden);
		BlockPos node = nodeOf(b);
		boolean swimming = WalkPhysics.waterHeight(world, b.box()) >= 0;
		// Bobbing at the surface the feet rise into the cell over the water: the water's cell is the node.
		if (swimming && !cells.isWater(world.state(node.getX(), node.getY(), node.getZ())) && cells.isWater(world.state(node.getX(), node.getY() - 1, node.getZ()))) {
			node = node.below();
		}
		this.swimming = swimming;
		if (b.onGround && !swimming && !cells.cell(node.getX(), node.getY(), node.getZ()).usable()) {
			// Standing where no cell plans for - up on something narrow (an open trapdoor's edge, a fence post), or
			// overhanging an edge with the feet's own cell floorless - the node is the cell the planner starts from
			// (startNode). Resolved any other way (only the feet's column was searched), an overhang read as a cell the
			// path never goes, and the walk stood "off the path" for good: every replan started from the cell under the
			// body again, which the controller would not take as being on it.
			node = startNode(world, forbidden, b);
		}
		boolean grounded = b.onGround || swimming || WalkPhysics.climbing(world, b);

		// At the goal: the feet in the goal block's cube, standing - or held by a climb, only when the goal is a cell of the
		// climb - and coming to rest there (arrive).
		boolean settled = b.onGround || grounded && (swimming || cells.cell(node.getX(), node.getY(), node.getZ()).climb());
		if (goal != null && settled && goal.contains(b.x, b.y, b.z)) return arrive(world, p, b, false);
		if (path == null) return replan(b, -1, "waiting for a path");

		advance(world, cells, b, node, grounded);
		if (index >= steps.size()) {
			if (path.complete() && goal != null && goal.y() == null && node.getX() == goal.x() && node.getZ() == goal.z()) {
				return arrive(world, p, b, false);
			}
			if (goal != null && goal.reached(node.getX(), node.getY(), node.getZ())) {
				// In the goal's cell but the feet not in its cube: on a climb, on into it; on a floor low in the cube under
				// it (a chest, a path block), as close as it gets.
				if (WalkPhysics.climbing(world, b)) {
					Vec3 centre = new Vec3(goal.x() + 0.5, b.y, goal.z() + 0.5);
					return command(steerClimbing(world, p, b, centre, b.y < goal.y() + 0.05, false), null, "climbing into the goal", Signal.NONE, 0);
				}
				if (b.onGround) return arrive(world, p, b, true);
			}
			return replan(b, -1, path.complete() ? "off the end of the path" : "planning on from the end of the path");
		}
		Step step = steps.get(index);

		// Off the path, standing somewhere it never goes: plan again from here.
		// Swimming the depth is the water's, not the path's: only the column counts.
		BlockPos judged = swimming && !cells.submerged(node.getX(), node.getY(), node.getZ()) ? surfaceIn(node, step) : node;
		if (grounded && phase != Phase.BACKUP && !judged.equals(step.from()) && !judged.equals(step.to()) && !onWay(judged, step)) {
			// Drifted a little (a corner cut, a nudge): steer back to the step while a path from here is planned. Only
			// far off is there nothing to do but stand and wait for it.
			if (Math.hypot(step.to().getX() + 0.5 - b.x, step.to().getZ() + 0.5 - b.z) > REJOIN || Math.abs(b.y - step.feet()) > 0.6) {
				int nearest = nearestStep(cells, b);
				if (nearest < 0) return replan(b, -1, "off the path");
				// A step of the path a little further off: walked to while a path from here is planned.
				index = nearest;
				resetStep();
				step = steps.get(index);
			}
			askFrom(-1);
		}

		// Under water with less air than the way up takes (the plan's budget overrun: knocked about, a slow plan): plan again
		// from here, with the air there is - which leaves only the ways up.
		if (b.submerged && b.air < 20 + headroom(cells, node) / 0.165 && step.move() == Move.SWIM && step.to().getY() <= step.from().getY()) {
			return replan(b, -1, "short of air");
		}

		// The path ahead, as the blocks are now.
		for (int i = index; i < Math.min(steps.size(), index + CHECK_AHEAD); i++) {
			if (!valid(cells, steps.get(i), i == index)) {
				if (i == index) return replan(b, -1, "the way changed");
				askFrom(i - 1);
				break;
			}
		}
		if (!path.complete() && steps.size() - index <= CONTINUE_BEFORE) askFrom(steps.size() - 1);

		stepTicks++;
		if (stepTicks > budget(step)) {
			long failed = step.key();
			clear();
			return new Command(stop(b), null, "gave up a move: " + step.move(), Signal.REPLAN, -1, failed);
		}

		Command c = execute(world, cells, b, p, step);
		if (swimming && !b.submerged && !b.swimming && c.input().sprint()) {
			// Touching water with the eyes out and not swimming: never sprinting (Grim SprintG, auto-swim's rule) - whatever
			// the move, wading, climbing out onto a bank or diving from the surface.
			Input in = c.input();
			c = new Command(new Input(in.yaw(), in.forward(), in.strafe(), in.jump(), in.sneak(), false, in.pitch()), c.action(), c.status(), c.signal(), c.replanFrom(), c.failed());
		}
		if (mode == Mode.EFFICIENCY && b.sprinting && c.input().forward() > 0) {
			// A sprint begun before (or by hand): vanilla ends it the tick forward is let go, as a player would.
			Input in = c.input();
			c = new Command(new Input(in.yaw(), 0, in.strafe(), in.jump(), in.sneak(), false), c.action(), c.status(), c.signal(), c.replanFrom(), c.failed());
		}
		if (c.signal() == Signal.NONE && replanPendingFrom != Integer.MIN_VALUE && pendingTicks++ == 0) {
			return new Command(c.input(), c.action(), c.status(), Signal.REPLAN, replanPendingFrom, 0);
		}
		return c;
	}

	/**
	 * In the goal block: arrived once the body comes to rest in it - the coast, a climb's slide or a swimmer's bob worked
	 * out with the keys that hold it there ({@link #holdKeys}) never leaves it - else steered for the block's middle,
	 * pressing only where a press brings the rest nearer it ({@link #approach}). A body arriving at speed was reported
	 * there and coasted out of the block, or off the edge of a platform. {@code column}: the feet rest low in the goal's
	 * cell, under its cube (a path block, farmland): only the column counts.
	 */
	private Command arrive(BlockSource world, Params p, Body b, boolean column) {
		if (restsInGoal(world, p, b, column)) return command(holdKeys(world, b), null, "arrived", Signal.ARRIVED, 0);
		Vec3 centre = new Vec3(goal.x() + 0.5, b.y, goal.z() + 0.5);
		Input in;
		if (WalkPhysics.climbing(world, b) && !b.onGround) in = steerClimbing(world, p, b, centre, false, true);
		else in = approach(world, p, b, centre);
		if (swimming) in = new Input(in.yaw(), in.forward(), in.strafe(), holdKeys(world, b).jump(), false, false);
		return command(in, null, "settling into the goal", Signal.NONE, 0);
	}

	/** Whether the body, held by {@link #holdKeys} from now on, stays in the goal block (its column, with {@code column}). */
	private boolean restsInGoal(BlockSource world, Params p, Body b, boolean column) {
		Body probe = b.copy();
		for (int t = 0; t < COAST_TICKS; t++) {
			WalkPhysics.tick(world, p, probe, holdKeys(world, probe));
			boolean in = column ? Mth.floor(probe.x) == goal.x() && Mth.floor(probe.z) == goal.z() && Math.abs(probe.y - b.y) < 0.1
				: goal.contains(probe.x, probe.y, probe.z);
			if (!in) return false;
		}
		return true;
	}

	/**
	 * The keys that keep a body where it is: on a climb, sneak (which stops the slide; not in scaffolding, which it sinks
	 * through); in water, the jump key while the feet are under the goal's height (a swimmer bobbing at the top of its
	 * block, at the surface or below); else let go, sneak held where the coast would carry it off an edge.
	 */
	public Input holdKeys(BlockSource world, Body b) {
		if (WalkPhysics.waterHeight(world, b.box()) >= 0) {
			boolean low = goal == null || goal.y() == null || b.y < goal.y() + 0.1;
			return new Input(lastYaw, 0, 0, low, false, false);
		}
		if (WalkPhysics.climbing(world, b) && !b.onGround && !WalkPhysics.isScaffolding(world, Mth.floor(b.x), Mth.floor(b.y), Mth.floor(b.z))) {
			return new Input(lastYaw, 0, 0, false, true, false);
		}
		Input off = new Input(lastYaw, 0, 0, false, false, false);
		if (!b.onGround || onScaffolding(world, b) || params == null) return off;
		Body probe = b.copy();
		for (int t = 0; t < 12; t++) {
			WalkPhysics.tick(world, params, probe, off);
			if (!probe.onGround) return new Input(lastYaw, 0, 0, false, true, false);
		}
		return off;
	}

	/**
	 * Moves the step index past every step the body has finished (or skipped ahead to) - and onto the step starting where
	 * the body is, for a path planned from where it stood a moment ago.
	 */
	private void advance(BlockSource world, WalkCells cells, Body b, BlockPos node, boolean grounded) {
		if (b.onGround) hopping = false;
		if (hopping) {
			// Over the level run in the air: on to the step being flown over, so the aim stays ahead. Kept on the step taken
			// off from, it pointed back once the jump passed its end, steered the jump back, and walked back to it after.
			int column = 0;
			for (int j = Math.min(steps.size() - 1, index + HOP_REACH); j > index; j--) {
				BlockPos from = steps.get(j).from();
				if (from.getX() == Mth.floor(b.x) && from.getZ() == Mth.floor(b.z) && level(steps.get(j), b, from.getY())) {
					column = j;
					break;
				}
			}
			if (column > index) {
				index = column;
				resetStep();
			}
			return;
		}
		if (grounded && b.onGround) {
			// Only over plain walking: a climb, a crawl entry or a block to mine or place is not done by standing at its end.
			int plainUpTo = index;
			while (plainUpTo < Math.min(steps.size() - 1, index + 6) && plain(steps.get(plainUpTo)) && steps.get(plainUpTo).move() == Move.WALK
				&& !steps.get(plainUpTo).crawl()) plainUpTo++;
			for (int j = plainUpTo; j > index; j--) {
				if (steps.get(j).from().equals(node)) {
					index = j;
					resetStep();
					break;
				}
			}
		}
		for (int j = Math.min(steps.size() - 1, index + FIND_AHEAD); j > index; j--) {
			Step s = steps.get(j);
			// Mined steps too once their blocks are gone: paired mining breaks the block under a mined-down floor along with
			// it, and the body drops through both steps at once.
			if (s.to().equals(node) && grounded && s.place() == null && mined(world, s) && s.toggles().isEmpty() && Math.abs(b.y - s.feet()) < 0.6) {
				index = j + 1;
				resetStep();
				return;
			}
		}
		while (index < steps.size() && done(world, b, node, grounded, index)) {
			index++;
			resetStep();
		}
	}

	/** Whether every block the step mines is gone. */
	private static boolean mined(BlockSource world, Step s) {
		for (BlockPos pos : s.breaks()) {
			int st = world.state(pos.getX(), pos.getY(), pos.getZ());
			if (st >= 0 && !WalkPhysics.boxes(st, pos.getX(), pos.getY(), pos.getZ()).isEmpty()) return false;
		}
		return true;
	}

	private boolean done(BlockSource world, Body b, BlockPos node, boolean grounded, int i) {
		Step s = steps.get(i);
		if (!node.equals(s.to())) return false;
		// Not before its blocks are mined: standing up out of a crawl mines over the cell it is already in.
		if (!mined(world, s)) return false;
		if (swimming && new WalkCells(world, forbidden).isWater(world.state(s.to().getX(), s.to().getY(), s.to().getZ()))) {
			// In the water: there once the body is in its column, floating or wading.
			return i == steps.size() - 1 ? centre(b, s) < 0.35 : continuesStraight(i) || centre(b, s) < 0.45;
		}
		switch (s.move()) {
			case ENTER_CRAWL -> {
				return b.pose == Pose.CRAWLING;
			}
			case SWIM -> {
				// Under water anywhere in the cell will do; out of it, as on foot.
				if (new WalkCells(world, forbidden).submerged(s.to().getX(), s.to().getY(), s.to().getZ())) return true;
			}
			case CLIMB -> {
				// Within the climb a level is passed on the way; off its top it ends standing on the floor there.
				if (WalkPhysics.climbable(world, s.to().getX(), s.to().getY(), s.to().getZ())) return Math.abs(b.y - s.feet()) < 0.25 || b.onGround;
				return b.onGround && Math.abs(b.y - s.feet()) < 0.1;
			}
			case PILLAR, BRIDGE -> {
				// Only on the placed block: sneaking out over the edge to place already puts the feet in the next cell.
				int placed = world.state(s.place().getX(), s.place().getY(), s.place().getZ());
				if (placed < 0 || States.replaceable(placed) || !grounded || Math.abs(b.y - s.feet()) > 0.1) return false;
			}
			case MINE_DOWN, FALL, PARKOUR, JUMP -> {
				// Into a climb, held there: done wherever in the column it was caught (the climb takes it on).
				boolean caught = WalkPhysics.climbing(world, b) && WalkPhysics.climbable(world, s.to().getX(), s.to().getY(), s.to().getZ());
				if (!(caught && Math.abs(b.y - s.feet()) < 1.2) && (!grounded || Math.abs(b.y - s.feet()) > 0.1)) return false;
			}
			default -> {
				if (!grounded && !s.crawl()) return false;
			}
		}
		if (i == steps.size() - 1) return centre(b, s) < 0.35;
		return continuesStraight(i) || centre(b, s) < 0.45;
	}

	/** Whether the node is a cell of the path near the current step: a little behind it, or a little ahead. */
	private boolean onWay(BlockPos node, Step step) {
		for (int i = Math.max(0, index - 2); i < Math.min(steps.size(), index + FIND_AHEAD); i++) {
			Step s = steps.get(i);
			if (s.to().equals(node) || s.from().equals(node)) return true;
			// A diagonal passes through the corner cells beside it: on the way there, not off it.
			if (s.from().getX() != s.to().getX() && s.from().getZ() != s.to().getZ() && node.getY() == s.from().getY()
				&& (node.getX() == s.from().getX() && node.getZ() == s.to().getZ() || node.getX() == s.to().getX() && node.getZ() == s.from().getZ())) return true;
		}
		// A pillar or a mined drop briefly stands in a cell between; a run-up to a jump or a bridge overhangs the edge.
		if (step.move() == Move.PILLAR || step.move() == Move.MINE_DOWN) return true;
		if (step.move() == Move.PARKOUR || step.move() == Move.BRIDGE || step.move() == Move.FALL || step.move() == Move.JUMP) {
			return node.getY() >= Math.min(step.from().getY(), step.to().getY()) - 1 && node.getY() <= Math.max(step.from().getY(), step.to().getY()) + 1
				&& between(node.getX(), step.from().getX(), step.to().getX()) && between(node.getZ(), step.from().getZ(), step.to().getZ());
		}
		return false;
	}

	private static boolean between(int v, int a, int b) {
		return v >= Math.min(a, b) && v <= Math.max(a, b);
	}

	/**
	 * The plain walking step near the current one whose target is nearest the body, level with it and within
	 * {@value #REJOIN_FAR} blocks, or -1.
	 */
	private int nearestStep(WalkCells cells, Body b) {
		int best = -1;
		double bestD = REJOIN_FAR;
		for (int i = Math.max(0, index - 2); i < Math.min(steps.size(), index + FIND_AHEAD * 3); i++) {
			Step s = steps.get(i);
			if (!plain(s) || s.move() != Move.WALK || s.crawl() || Math.abs(b.y - s.feet()) > 0.6) continue;
			double d = Math.hypot(s.to().getX() + 0.5 - b.x, s.to().getZ() + 0.5 - b.z);
			if (d < bestD && straightWalk(cells, b, s)) {
				bestD = d;
				best = i;
			}
		}
		return best;
	}

	/** Whether the body walks straight to the step's target over standable floor, clear all the way. */
	private static boolean straightWalk(WalkCells cells, Body b, Step s) {
		Vec3 to = s.target();
		int n = (int) Math.ceil(Math.hypot(to.x() - b.x, to.z() - b.z) / 0.3);
		for (int k = 1; k <= n; k++) {
			double t = (double) k / n, x = b.x + (to.x() - b.x) * t, z = b.z + (to.z() - b.z) * t;
			Cell c = cells.cell(Mth.floor(x), s.to().getY(), Mth.floor(z));
			if (!c.upright() || c.bad() || Math.abs(c.feet() - s.feet()) > 0.6) return false;
			if (!cells.clear(new AABB(x - 0.3, Math.max(c.feet(), b.y) + 1.0E-4, z - 0.3, x + 0.3, Math.max(c.feet(), b.y) + 1.5, z + 0.3))) return false;
		}
		return true;
	}

	private static final double REJOIN_FAR = 3.5;

	/** The path cell in the node's column near the current step, if any (a swimmer below the planned surface cell). */
	private BlockPos surfaceIn(BlockPos node, Step step) {
		for (int i = Math.max(0, index - 2); i < Math.min(steps.size(), index + FIND_AHEAD); i++) {
			for (BlockPos p : new BlockPos[] {steps.get(i).to(), steps.get(i).from()}) {
				if (p.getX() == node.getX() && p.getZ() == node.getZ() && Math.abs(p.getY() - node.getY()) <= 4) return p;
			}
		}
		return node;
	}

	private void askFrom(int from) {
		if (replanPendingFrom != Integer.MIN_VALUE && replanPendingFrom <= from) return; // An earlier start covers this one
		replanPendingFrom = from;
		pendingTicks = 0;
	}

	private Command replan(Body b, int from, String why) {
		status = why;
		boolean first = replanPendingFrom != from;
		replanPendingFrom = from;
		if (first) pendingTicks = 0;
		return new Command(stop(b), null, why, pendingTicks++ % 40 == 0 ? Signal.REPLAN : Signal.NONE, from, 0);
	}

	private int budget(Step s) {
		return (int) (s.cost() * 3) + 60 + (s.place() != null ? 40 : 0) + s.breaks().size() * 100;
	}

	/** Whether a step still holds with the blocks as they are now. */
	private boolean valid(WalkCells cells, Step s, boolean current) {
		if (!s.toggles().isEmpty()) {
			// Its clicks still to come: judged on the blocks they leave, not the closed door in the way now.
			Map<Long, Integer> after = new HashMap<>();
			for (WalkPlanner.Toggle t : s.toggles()) {
				int st = cells.world.state(t.pos().getX(), t.pos().getY(), t.pos().getZ());
				if (!WalkCells.openable(st)) return false;
				after.put(t.pos().asLong(), States.with(st, BlockStateProperties.OPEN, t.open()));
				if (States.door(st)) {
					BlockPos other = States.lowerDoor(st) ? t.pos().above() : t.pos().below();
					int half = cells.world.state(other.getX(), other.getY(), other.getZ());
					if (States.door(half)) after.put(other.asLong(), States.with(half, BlockStateProperties.OPEN, t.open()));
				}
			}
			cells = new WalkCells(new WalkPlanner.Overlay(cells.world, after), forbidden);
		}
		Cell to = cells.cell(s.to().getX(), s.to().getY(), s.to().getZ());
		if (!to.known()) return false;
		switch (s.move()) {
			case BRIDGE, PILLAR -> {
				int placed = cells.world.state(s.place().getX(), s.place().getY(), s.place().getZ());
				if (placed < 0) return false;
				if (!States.replaceable(placed) && !to.usable()) return false;
				return !to.bad() || Double.isNaN(to.feet());
			}
			case ENTER_CRAWL -> {
				int head = cells.world.state(s.to().getX(), s.to().getY() + 1, s.to().getZ());
				if (head < 0) return false;
				return WalkCells.handTrapdoor(head) || (s.place() != null && States.replaceable(head));
			}
			case MINE_DOWN -> {
				return !to.bad() || current;
			}
			case SWIM -> {
				return cells.submerged(s.to().getX(), s.to().getY(), s.to().getZ()) || to.upright();
			}
			default -> {
				if (!s.breaks().isEmpty()) {
					for (BlockPos pos : s.breaks()) {
						int st = cells.world.state(pos.getX(), pos.getY(), pos.getZ());
						if (st < 0 || (!States.isAir(st) && cells.isBad(st, true))) return false;
					}
					return true;
				}
				if (s.crawl()) return to.usable();
				return to.usable() && (to.upright() || current);
			}
		}
	}

	// Moves

	private Command execute(BlockSource world, WalkCells cells, Body b, Params p, Step step) {
		// Doors, gates and trapdoors clicked into the state the move needs first, standing still - and not sneaking, which
		// would have the click place the held block instead.
		for (WalkPlanner.Toggle t : step.toggles()) {
			int s = world.state(t.pos().getX(), t.pos().getY(), t.pos().getZ());
			if (!WalkCells.openable(s) || States.open(s) == t.open()) continue;
			if (waitTicks-- > 0) return command(still(), null, "opening the way", Signal.NONE, 0);
			waitTicks = TRAPDOOR_WAIT;
			if (++attempts > 4) return giveUp(b, step, "it would not open");
			String what = t.open() ? "opening " + name(s) : "shutting " + name(s);
			return command(still(), new Action(ActionKind.INTERACT, t.pos(), null, trapdoorHit(world, t.pos(), s), false), what, Signal.NONE, 0);
		}
		// Blocks to mine first, standing still.
		for (BlockPos pos : step.breaks()) {
			int s = world.state(pos.getX(), pos.getY(), pos.getZ());
			if (s >= 0 && !WalkPhysics.boxes(s, pos.getX(), pos.getY(), pos.getZ()).isEmpty()) {
				return command(stop(b), new Action(ActionKind.BREAK, pos, null, Vec3.atCenterOf(pos), false), "mining", Signal.NONE, 0);
			}
		}
		return switch (step.move()) {
			case WALK, FALL, CLIMB, MINE_DOWN -> walk(world, cells, b, p, step);
			case JUMP -> jumpUp(world, cells, b, p, step);
			case PARKOUR -> parkour(world, cells, b, p, step);
			case BRIDGE -> bridge(world, b, p, step);
			case PILLAR -> pillar(world, b, p, step);
			case ENTER_CRAWL -> enterCrawl(world, b, p, step);
			case SWIM -> swim(world, b, p, step);
		};
	}

	private Command walk(BlockSource world, WalkCells cells, Body b, Params p, Step step) {
		Vec3 aim = aim(step);
		if (swimming && step.move() != Move.CLIMB) {
			// Swimming (or wading): the jump key keeps the head up and lifts the body out against a bank; no sprint in water.
			return command(new Input(yawTo(b, aim), braking(b, step) ? 0 : 1, 0, true, false, false), null, "swimming", Signal.NONE, 0);
		}
		boolean climbing = WalkPhysics.climbing(world, b);
		String what = step.crawl() || b.pose == Pose.CRAWLING ? "crawling" : climbing ? "climbing" : step.move() == Move.FALL ? "dropping" : "walking";
		if (step.move() == Move.CLIMB) {
			boolean up = step.feet() > b.y + 0.05;
			double off = Math.hypot(step.to().getX() + 0.5 - b.x, step.to().getZ() + 0.5 - b.z);
			// Scaffolding is climbed on the jump key alone and sunk through on sneak (which would hold on a ladder).
			boolean sink = !up && (WalkPhysics.isScaffolding(world, step.to().getX(), step.to().getY(), step.to().getZ())
				|| WalkPhysics.isScaffolding(world, step.to().getX(), step.to().getY() - 1, step.to().getZ())
				|| WalkPhysics.isScaffolding(world, step.from().getX(), step.from().getY(), step.from().getZ())
				|| WalkPhysics.isScaffolding(world, step.from().getX(), step.from().getY() - 1, step.from().getZ()));
			// Kept in the column's middle with the momentum counted: on a climb the body is in the air, and speed let go of
			// coasts some ten times as far as it is fast - out of a one-wide column of vines, into a fall.
			Vec3 centre = new Vec3(step.to().getX() + 0.5, b.y, step.to().getZ() + 0.5);
			return command(steerClimbing(world, p, b, centre, up, sink), null, what, Signal.NONE, 0);
		}
		if (climbing && step.move() == Move.WALK && WalkPhysics.climbable(world, step.to().getX(), step.to().getY(), step.to().getZ())) {
			// Across from one climb to the next at the same height: held there on sneak (no sliding down meanwhile), stopped
			// in the next one's middle.
			Vec3 centre = new Vec3(step.to().getX() + 0.5, b.y, step.to().getZ() + 0.5);
			return command(steerClimbing(world, p, b, centre, false, true), null, "climbing across", Signal.NONE, 0);
		}
		boolean sneak = needsSneak(cells, b, step);
		// Off an edge from the ground, never on sneak: its ledge clip holds the feet on the edge, and the drop never comes.
		// The planner never drops from or into a crouch cell, but the look-ahead to the step after it (a low tunnel at
		// the bottom) held sneak at the rim until the move's budget ran out.
		if (sneak && b.onGround && step.move() == Move.FALL) {
			sneak = false;
			sneakWhy = null;
		}
		boolean sprint = sprintAllowed(p) && !sneak && !step.crawl() && b.pose != Pose.CRAWLING;
		int forward = braking(b, step) ? 0 : 1;
		if (!b.onGround && !climbing && (step.move() == Move.FALL || step.move() == Move.MINE_DOWN)) {
			// Off the edge or down the mined hole: the air steered onto the way below.
			return command(airSteer(world, p, b, step, sprintAllowed(p)), null, what, Signal.NONE, 0);
		}
		float yaw = yawTo(b, aim);
		// Close to where the run ends, a press only where it ends nearer than coasting: a press from standing carries some
		// 0.2 on, so a body a hair off the point was pushed past it, turned round, and pushed past again - back and forth.
		// Level walking only: a drop's or a climb's point is reached by going over the edge, not by resting at it.
		if (forward == 1 && b.onGround && step.move() == Move.WALK && Math.abs(step.feet() - b.y) < 0.1 && Math.hypot(aim.x() - b.x, aim.z() - b.z) < 0.5
			&& !pressHelps(world, p, b, aim, new Input(yaw, 1, 0, false, sneak, sprint))) forward = 0;
		boolean hop = forward == 1 && sprint && mode == Mode.PERFORMANCE && hopLands(world, cells, b, p, yaw);
		if (hop) hopping = true;
		Input in = new Input(yaw, forward, 0, hop, sneak, sprint);
		// Never off an edge by accident: a fall only where the path drops.
		if (!hop && !sneak && step.move() == Move.WALK && !onScaffolding(world, b) && wouldLeaveGround(world, b, p, in) && !droppingOn(cells, step)) {
			in = new Input(yaw, forward, 0, false, true, false);
			sneakWhy = "edge guard (" + step.move() + " " + step.from().toShortString() + " -> " + step.to().toShortString() + ")";
		}
		return command(in, null, hop ? "sprint-jumping" : what, Signal.NONE, 0);
	}

	private Command jumpUp(BlockSource world, WalkCells cells, Body b, Params p, Step step) {
		if (!WalkPhysics.climbing(world, b) && !swimming && Math.abs(step.feet() - step.from().getY()) <= 0.6
			&& !cells.clear(WalkCells.sweep(step.from().getX(), step.from().getZ(), step.to().getX(), step.to().getZ(),
			Math.max(step.feet(), step.from().getY()), Pose.STANDING.height))) {
			return hopOver(world, cells, b, p, step);
		}
		Vec3 target = step.target();
		float yaw = yawTo(b, target);
		boolean climbing = WalkPhysics.climbing(world, b);
		if (climbing && WalkPhysics.climbable(world, step.to().getX(), step.to().getY(), step.to().getZ())) {
			// Up into another climb: lifted by the climb, steered to stop in its middle (never through and out the far side).
			Vec3 centre = new Vec3(step.to().getX() + 0.5, b.y, step.to().getZ() + 0.5);
			return command(steerClimbing(world, p, b, centre, true, false), null, "climbing across", Signal.NONE, 0);
		}
		if (climbing || swimming) {
			// Off a ladder the climb lifts, out of water the swim and the hop against the bank; forward carries over the top.
			return command(new Input(yaw, 1, 0, true, false, false), null, climbing ? "climbing out" : "out of the water", Signal.NONE, 0);
		}
		boolean sprint = sprintAllowed(p);
		Input walk = new Input(yaw, 1, 0, false, false, sprint);
		boolean jump = false;
		if (b.onGround) {
			// Only where walking on would run into the step within a few ticks - never where it steps up by itself (stairs) -
			// and then as soon as a jump clears its edge, so the run keeps its speed (a jump into the face stops it dead).
			Body probe = b.copy();
			int hitIn = -1;
			for (int t = 0; t < 4 && hitIn < 0; t++) {
				double y0 = probe.y;
				WalkPhysics.tick(world, p, probe, walk);
				if (probe.horizontalCollision && probe.y - y0 < 0.01) hitIn = t;
			}
			if (hitIn >= 0) jump = hitIn <= 1 || clearsStep(world, p, b, yaw, sprint, step);
			if (!jump && centre(b, step) < 0.9 && b.horizontalSpeed() < 0.02) jump = true; // Pressed against it, standing
			// Only a jump the physics lands up there: taken on arriving with speed across the way (a turn at the step's
			// foot), the air carried the body past the block's side - the air takes off a tenth a tick, the ground half.
			// Walked at the face meanwhile, the speed across is gone in a few ticks.
			if (jump && !jumpLandsUp(world, p, b, yaw, sprint, step)) jump = false;
		}
		// Already in the target's column (up a ladder missing its bottom rungs): nothing to walk to, so straight up from here -
		// walking on for its middle circled it, never pressed against anything to jump from.
		boolean below = Mth.floor(b.x) == step.to().getX() && Mth.floor(b.z) == step.to().getZ();
		if (below && b.onGround) jump = true;
		// In the air, as the planner's physics had it: held back while rising into something, then steered to land on the way.
		if (!b.onGround && !below) {
			Body probe = b.copy();
			WalkPhysics.tick(world, p, probe, new Input(yaw, 1, 0, false, false, false));
			if (b.vy > 0 && probe.horizontalCollision) return command(new Input(yaw, 0, 0, false, false, sprint), null, "jumping up", Signal.NONE, 0);
			return command(airSteer(world, p, b, step, sprint), null, "jumping up", Signal.NONE, 0);
		}
		int forward = below ? 0 : 1;
		return command(new Input(yaw, forward, 0, jump, false, sprint), null, "jumping up", Signal.NONE, 0);
	}

	private static final float[] SWIM_PITCHES = {-80, -45, -20, 0, 20, 45, 80};
	private static final int SWIM_LOOKAHEAD = 5;

	/**
	 * Under water: of the keys (forward, sneak, jump - sprint held where allowed) and pitches looked at, the ones that held
	 * for a few ticks bring the body nearest where the swim is going ({@link #swimAim}) - the physics deciding the dive
	 * from the surface (sneak sinks the eyes under, then sprint starts the swim), holding depth, the turns in a 1-wide gap
	 * and the coast. Letting the swim go (forward released) costs a little: it takes another dive to start again.
	 */
	private Command swim(BlockSource world, Body b, Params p, Step step) {
		Vec3 aim = swimAim(world, step);
		float yaw = Math.hypot(aim.x() - b.x, aim.z() - b.z) < 0.05 ? lastYaw : yawTo(b, aim);
		// Sprint only as auto-swim holds it, Grim's rules: to start, the eyes under water; to go on, swimming. Held with the
		// eyes out of the water it is sprinting in water (SprintG): the dive from the surface sinks on sneak without it.
		boolean sprint = sprintAllowed(p) && (b.swimming || b.submerged);
		Input best = null;
		double bestScore = Double.MAX_VALUE;
		for (int forward = 0; forward <= 1; forward++) {
			for (int keys = 0; keys < 3; keys++) {
				boolean sneak = keys == 1, jump = keys == 2;
				for (float pitch : SWIM_PITCHES) {
					Input in = new Input(yaw, forward, 0, jump, sneak, sprint, pitch);
					Body probe = b.copy();
					for (int t = 0; t < SWIM_LOOKAHEAD; t++) WalkPhysics.tick(world, p, probe, in);
					double score = probe.pos().add(0, 0.3, 0).distanceTo(aim.add(0, 0.3, 0));
					if (sprint && b.swimming && !probe.swimming) score += 0.3;
					if (score < bestScore) {
						bestScore = score;
						best = in;
					}
				}
			}
		}
		return command(best, null, b.swimming ? "swimming" : "diving", Signal.NONE, 0);
	}

	/** How many cells of water over the node to the air, 24 when there is none in reach. */
	private static int headroom(WalkCells cells, BlockPos node) {
		for (int k = 1; k <= 24; k++) {
			if (!cells.submerged(node.getX(), node.getY() + k, node.getZ())) return k;
		}
		return 24;
	}

	/** Where a swim is headed: the target's middle (a little over the cell's base under water), or past it while the swim goes on straight. */
	private Vec3 swimAim(BlockSource world, Step step) {
		WalkCells cells = new WalkCells(world, forbidden);
		Step last = step;
		for (int i = index + 1; i < Math.min(steps.size(), index + 4); i++) {
			Step n = steps.get(i);
			if (n.move() != Move.SWIM || !n.to().subtract(n.from()).equals(last.to().subtract(last.from()))) break;
			last = n;
		}
		BlockPos to = last.to();
		double feet = cells.submerged(to.getX(), to.getY(), to.getZ()) ? to.getY() + 0.1 : last.feet();
		return new Vec3(to.getX() + 0.5, feet, to.getZ() + 0.5);
	}

	/**
	 * The keys for this tick on a climb, to come to rest at {@code centre}: of the nine forward/back x left/right choices
	 * (turned toward the centre), the one that - pressed this tick and let go after, with jump or sneak held throughout -
	 * the physics brings to rest nearest it, never one that lets go of the climb into a fall. Pressing on until the body is
	 * there, as a held key would, overshoots by the whole coast: in the air the speed falls by only 0.91 a tick.
	 */
	private Input steerClimbing(BlockSource world, Params p, Body b, Vec3 centre, boolean jump, boolean sneak) {
		float yaw = yawTo(b, centre);
		if (Math.hypot(centre.x() - b.x, centre.z() - b.z) < 0.02) yaw = lastYaw;
		Input best = null;
		double bestScore = Double.MAX_VALUE;
		for (int forward = -1; forward <= 1; forward++) {
			for (int strafe = -1; strafe <= 1; strafe++) {
				Input now = new Input(yaw, forward, strafe, jump, sneak, false);
				Input after = new Input(yaw, 0, 0, jump, sneak, false);
				Body probe = b.copy();
				boolean lost = false;
				for (int t = 0; t < COAST_TICKS; t++) {
					WalkPhysics.tick(world, p, probe, t == 0 ? now : after);
					// Off the climb and dropping below where it is now: a fall. (Rising off a climb's top held on jump all the
					// look-ahead long and dropping back onto it is not one.)
					if (!probe.onGround && !WalkPhysics.climbing(world, probe) && probe.y < b.y - 0.5) lost = true;
				}
				double score = Math.hypot(centre.x() - probe.x, centre.z() - probe.z) + (lost ? 10 : 0) + (forward != 0 || strafe != 0 ? 0.01 : 0);
				if (score < bestScore) {
					bestScore = score;
					best = now;
				}
			}
		}
		return best;
	}

	/**
	 * The keys to come to rest at a point on the ground: forward toward it only while a press, let go after, comes to rest
	 * nearer it than letting go now. Pressed until the body is there, it overshoots by the coast, turns round and overshoots
	 * again - rocking around the point instead of stopping on it.
	 */
	private Input approach(BlockSource world, Params p, Body b, Vec3 point) {
		float yaw = Math.hypot(point.x() - b.x, point.z() - b.z) < 0.02 ? lastYaw : yawTo(b, point);
		Input press = new Input(yaw, 1, 0, false, false, false);
		return pressHelps(world, p, b, point, press) ? press : new Input(yaw, 0, 0, false, false, false);
	}

	/** Whether pressing {@code press} this tick and letting go after comes to rest nearer {@code point} than letting go now. */
	private static boolean pressHelps(BlockSource world, Params p, Body b, Vec3 point, Input press) {
		Input off = new Input(press.yaw(), 0, 0, false, press.sneak(), false);
		return restDistance(world, p, b, press, off, point) < restDistance(world, p, b, off, off, point) - 1.0E-3;
	}

	private static double restDistance(BlockSource world, Params p, Body b, Input first, Input then, Vec3 point) {
		Body probe = b.copy();
		for (int t = 0; t < COAST_TICKS; t++) WalkPhysics.tick(world, p, probe, t == 0 ? first : then);
		return Math.hypot(point.x() - probe.x, point.z() - probe.z);
	}

	/**
	 * Over something low across the way at the same height: run in, and jump on the first tick from which the physics says
	 * the jump comes down past it ({@link #simulateHop}) - never one that ends on its top. About to run into it with no
	 * such jump: back up for a longer run (once), else give the move up.
	 */
	private Command hopOver(BlockSource world, WalkCells cells, Body b, Params p, Step step) {
		Vec3 target = step.target();
		int dx = Integer.signum(step.to().getX() - step.from().getX()), dz = Integer.signum(step.to().getZ() - step.from().getZ());
		boolean sprint = sprintAllowed(p);
		float yaw = yawTo(b, new Vec3(target.x(), b.y, target.z()));
		if (!b.onGround) return command(new Input(yaw, hopForward(world, p, b, target, yaw), 0, false, false, sprint), null, "jumping over", Signal.NONE, 0);
		// Up on the obstacle's top: walked off its far side.
		if (b.y > target.y() + 0.05 && b.y > step.from().getY() + 0.05) return command(new Input(yaw, 1, 0, false, false, sprint), null, "stepping off", Signal.NONE, 0);
		BlockPos from = step.from();
		if (phase == Phase.BACKUP) {
			// As far back as the floor allows, up to the planner's longest run-up.
			int back = 0;
			while (back < WalkPlanner.MAX_RUN_UP && cells.cell(from.getX() - dx * (back + 1), from.getY(), from.getZ() - dz * (back + 1)).stand()) back++;
			Vec3 backTo = new Vec3(from.getX() - dx * back + 0.5, b.y, from.getZ() - dz * back + 0.5);
			if (Math.hypot(backTo.x() - b.x, backTo.z() - b.z) < 0.25 && b.horizontalSpeed() < 0.05) phase = Phase.MOVE;
			else return command(approach(world, p, b, backTo), null, "backing up for a run", Signal.NONE, 0);
		}
		if (landsOnWay(simulateHop(world, p, b, yaw, sprint, target), step)) {
			return command(new Input(yaw, 1, 0, true, false, sprint), null, "jumping over", Signal.NONE, 0);
		}
		Body probe = b.copy();
		WalkPhysics.tick(world, p, probe, new Input(yaw, 1, 0, false, false, sprint));
		if (probe.horizontalCollision) {
			Cell behind = cells.cell(from.getX() - dx, from.getY(), from.getZ() - dz);
			if (!backedUp && behind.stand()) {
				backedUp = true;
				phase = Phase.BACKUP;
				return command(halt(b, yaw), null, "backing up for a run", Signal.NONE, 0);
			}
			return giveUp(b, step, "no jump clears it");
		}
		return command(new Input(yaw, 1, 0, false, false, sprint), null, "running up", Signal.NONE, 0);
	}

	/** The jump {@link #hopOver} takes if it jumps now: held back while rising into something, then steered onto the target. */
	static Body simulateHop(BlockSource world, Params p, Body start, float yaw, boolean sprint, Vec3 target) {
		Body b = start.copy();
		WalkPhysics.tick(world, p, b, new Input(yaw, 1, 0, true, false, sprint));
		for (int t = 0; t < 40; t++) {
			if (b.onGround && b.y <= target.y() + 0.05) return b;
			// Come down on the obstacle's top (too slow to clear it): walked on off its far side, as a player would.
			int forward = b.onGround ? 1 : hopForward(world, p, b, target, yaw);
			WalkPhysics.tick(world, p, b, new Input(yaw, forward, 0, false, false, sprint));
			if (b.y < target.y() - 1) return null;
		}
		return null;
	}

	/**
	 * Ticks {@link #hopOver} takes from {@code start} - running toward {@code target}, jumping on the first tick that comes
	 * down on its cell (or the next one on along {@code dx, dz}) at its height - or -1 when no tick does before the run
	 * meets the obstacle. For the planner, which prices a hop by it.
	 */
	static int hopTicks(BlockSource world, Params p, Body start, Vec3 target, int dx, int dz, boolean sprint) {
		Body b = start.copy();
		int tx = Mth.floor(target.x()), tz = Mth.floor(target.z());
		for (int t = 0; t < 40; t++) {
			float yaw = yawTo(b, new Vec3(target.x(), b.y, target.z()));
			Body landing = simulateHop(world, p, b, yaw, sprint, target);
			if (landing != null && Math.abs(landing.y - target.y()) < 0.01) {
				int lx = Mth.floor(landing.x), lz = Mth.floor(landing.z);
				if ((lx == tx && lz == tz) || (lx == tx + dx && lz == tz + dz)) return t + 14;
			}
			WalkPhysics.tick(world, p, b, new Input(yaw, 1, 0, false, false, sprint));
			if (b.horizontalCollision || !b.onGround) return -1;
		}
		return -1;
	}

	/** Whether a jump now lands on the step's target height without the body ever touching the step's face. */
	private static boolean clearsStep(BlockSource world, Params p, Body start, float yaw, boolean sprint, Step step) {
		Body b = start.copy();
		for (int t = 0; t < 16; t++) {
			WalkPhysics.tick(world, p, b, new Input(yaw, 1, 0, t == 0, false, sprint));
			if (b.horizontalCollision) return false;
			if (t > 0 && b.onGround) return Math.abs(b.y - step.feet()) < 0.1;
		}
		return false;
	}

	/**
	 * Where a jump or drop is steered to in the air: its landing cell, or - where the path runs on straight at that height -
	 * the end of that run, so the air is never braked only to run on.
	 */
	/**
	 * Where a jump or drop is steered to land: on through its target to the level walking after it, as long as the way
	 * bends 45 degrees at most - any spot of the cell landed in will do there, so the air is not spent braking for its
	 * middle (pressing back mid-jump, the yaw swinging round as the middle passed under the body).
	 */
	private Vec3 landingAim(Step step) {
		Vec3 aim = step.target();
		Step last = step;
		for (int i = index + 1; i < Math.min(steps.size(), index + 5); i++) {
			Step s = steps.get(i);
			if (!plain(s) || s.move() != Move.WALK || Math.abs(s.feet() - step.feet()) > 0.01 || !gentle(last, s)) break;
			aim = s.target();
			last = s;
		}
		return aim;
	}

	/**
	 * Whether a jump now comes down on the step's target or the level way after it, steered as a player would: forward
	 * held some ticks - over the edge - then let go (a long Jump Boost jump held on all the way overshoots a 1-wide step).
	 */
	private boolean jumpLandsUp(BlockSource world, Params p, Body b, float yaw, boolean sprint, Step step) {
		for (int held = 0; held <= 20; held += 2) {
			Body probe = b.copy();
			WalkPhysics.tick(world, p, probe, new Input(yaw, 1, 0, true, false, sprint));
			for (int t = 0; t < 80 && !probe.onGround && !WalkPhysics.climbing(world, probe); t++) {
				WalkPhysics.tick(world, p, probe, new Input(yaw, t < held ? 1 : 0, 0, false, false, sprint));
			}
			if (landsOnWay(probe, step) || probe.onGround && (landedAhead(probe, step) || onRim(probe, step))) return true;
		}
		return false;
	}

	/**
	 * Whether a body come down stands up on the rim of the step's target, at its height, its middle still over the cell
	 * it left. Soul sand slows the air over it as well, so a jump from against its face comes down there and nowhere
	 * further; held for a miss, the jump was never pressed and the walk stood at the block until the move ran out.
	 */
	private static boolean onRim(Body landing, Step step) {
		return Math.abs(landing.y - step.feet()) <= 0.01 && step.feet() > step.from().getY() + 0.6
			&& Math.abs(landing.x - (step.to().getX() + 0.5)) < 0.5 + WalkPhysics.WIDTH / 2
			&& Math.abs(landing.z - (step.to().getZ() + 0.5)) < 0.5 + WalkPhysics.WIDTH / 2;
	}

	/**
	 * The keys in the air on the way down onto the way: turned toward where the landing goes on to ({@link #landingAim}) -
	 * kept as they are once that is under or behind the body, never swung round after it - and of forward, nothing and
	 * back the first, in that order, that the physics lands on the way. Back only when nothing else does: braking a drop
	 * or a jump for the middle of the cell it lands in was a step back.
	 */
	private Input airSteer(BlockSource world, Params p, Body b, Step step, boolean sprint) {
		Vec3 land = landingAim(step);
		// Coming down on the target cell itself (nothing after it to carry on to, or a mined hole): a straight fall, as
		// near its middle as the physics allows - the speed carried over the edge taken out, no strafing on the way down.
		if (step.move() == Move.MINE_DOWN || step.move() != Move.JUMP && land.distanceToSqr(step.target()) < 1.0E-6) return dropStraight(world, p, b, step);
		double dx = land.x() - b.x, dz = land.z() - b.z;
		float yaw = Math.hypot(dx, dz) < 0.3 || dx * b.vx + dz * b.vz < 0 ? lastYaw : yawTo(b, land);
		for (int forward : new int[] {1, 0, -1}) {
			Input in = new Input(yaw, forward, 0, false, false, sprint);
			Body probe = b.copy();
			for (int t = 0; t < 60 && !probe.onGround && !WalkPhysics.climbing(world, probe); t++) WalkPhysics.tick(world, p, probe, in);
			if (probe.onGround && landedAhead(probe, step) || WalkPhysics.climbing(world, probe) && landsOnWay(probe, step)) return in;
		}
		// Nothing lands on the way by forward alone: the nine forward/back x left/right choices, by where they land.
		return dropStraight(world, p, b, step);
	}

	/**
	 * Whether a body come down on the ground stands on the step's target or on the plain level walking after it - a step's
	 * ends or a diagonal's corner, at its level. Never past a step that needs setting up from its start (a crawl entry, a
	 * climb, a jump): landing in its cell skips what it does first.
	 */
	private boolean landedAhead(Body landing, Step step) {
		BlockPos at = nodeOf(landing);
		if (step.to().equals(at) && Math.abs(landing.y - step.feet()) <= 0.01) return true;
		for (int i = index + 1; i < Math.min(steps.size(), index + 6); i++) {
			Step s = steps.get(i);
			if (!plain(s) || s.move() != Move.WALK || s.crawl() || s.from().getY() != s.to().getY()) break;
			boolean corner = s.from().getX() != s.to().getX() && s.from().getZ() != s.to().getZ() && at.getY() == s.to().getY()
				&& (at.getX() == s.from().getX() && at.getZ() == s.to().getZ() || at.getX() == s.to().getX() && at.getZ() == s.from().getZ());
			if (s.to().equals(at) && Math.abs(landing.y - s.feet()) <= 0.01 || corner) return true;
		}
		return false;
	}

	/**
	 * The keys in a fall meant to come down on the target's middle: of the nine forward/back x left/right choices, the one
	 * that - pressed this tick, let go after - the physics lands nearest it, nothing pressed winning a near tie. The yaw kept
	 * as it is: the fall is steered by the keys, not by turning after the point under the body.
	 */
	private Input dropStraight(BlockSource world, Params p, Body b, Step step) {
		Vec3 target = step.target();
		Input best = null;
		double bestScore = Double.MAX_VALUE;
		for (int forward = -1; forward <= 1; forward++) {
			for (int strafe = -1; strafe <= 1; strafe++) {
				Input now = new Input(lastYaw, forward, strafe, false, false, false);
				Body probe = b.copy();
				WalkPhysics.tick(world, p, probe, now);
				for (int t = 0; t < 60 && !probe.onGround && !WalkPhysics.climbing(world, probe); t++) WalkPhysics.tick(world, p, probe, Input.NONE.withYaw(lastYaw));
				// Only a landing on the way at its height counts: a fall past it - into water, far below - never did.
				boolean onWay = landsOnWay(probe, step) || probe.onGround && landedAhead(probe, step);
				double score = Math.hypot(target.x() - probe.x, target.z() - probe.z) + (forward != 0 || strafe != 0 ? 0.02 : 0) + (onWay ? 0 : 5);
				if (score < bestScore) {
					bestScore = score;
					best = now;
				}
			}
		}
		return best;
	}

	/** Whether the way turns 45 degrees at most from one step to the next, horizontally. */
	private static boolean gentle(Step a, Step n) {
		Vec3 u = Vec3.atLowerCornerOf(a.to().subtract(a.from())).multiply(1, 0, 1), v = Vec3.atLowerCornerOf(n.to().subtract(n.from())).multiply(1, 0, 1);
		if (u.lengthSqr() == 0 || v.lengthSqr() == 0) return false;
		return u.normalize().dot(v.normalize()) > 0.7;
	}

	private Command parkour(BlockSource world, WalkCells cells, Body b, Params p, Step step) {
		Vec3 target = step.target();
		int dx = Integer.signum(step.to().getX() - step.from().getX()), dz = Integer.signum(step.to().getZ() - step.from().getZ());
		boolean sprint = sprintAllowed(p);
		BlockPos from = step.from();
		if (phase == Phase.BACKUP) {
			Vec3 back = new Vec3(from.getX() - dx + 0.5, b.y, from.getZ() - dz + 0.5);
			if (Math.hypot(back.x() - b.x, back.z() - b.z) < 0.25 && b.horizontalSpeed() < 0.05) phase = Phase.MOVE;
			else return command(approach(world, p, b, back), null, "backing up for a run", Signal.NONE, 0);
		}
		float yaw = yawTo(b, new Vec3(target.x(), b.y, target.z()));
		Input run = new Input(yaw, 1, 0, false, false, sprint);
		if (!b.onGround) {
			// Into a climb nothing overshoots it - the wall behind stops the body, and pressing on catches the climb.
			int forward = WalkPhysics.climbable(world, step.to().getX(), step.to().getY(), step.to().getZ()) ? 1 : airForward(b, landingAim(step), p, yaw);
			return command(new Input(yaw, forward, 0, false, false, sprint), null, "parkour", Signal.NONE, 0);
		}
		// Will the jump land? Checked while there is still room to stop.
		double toEdge = (dx != 0 ? (dx > 0 ? from.getX() + 1 - b.x : b.x - from.getX()) : (dz > 0 ? from.getZ() + 1 - b.z : b.z - from.getZ()));
		if (toEdge < 1.6 && nodeOf(b).equals(from) || toEdge < 0.6) {
			Body landing = simulateJump(world, p, b, yaw, sprint, landingAim(step),
				WalkPhysics.climbable(world, step.to().getX(), step.to().getY(), step.to().getZ()));
			if (!landsOnWay(landing, step)) {
				Cell behind = cells.cell(from.getX() - dx, from.getY(), from.getZ() - dz);
				if (!backedUp && behind.stand()) {
					backedUp = true;
					phase = Phase.BACKUP;
					return command(halt(b, yaw), null, "backing up for a run", Signal.NONE, 0);
				}
				long failed = step.key();
				clear();
				return new Command(halt(b, yaw), null, "parkour would fall short", Signal.REPLAN, -1, failed);
			}
		}
		Body probe = b.copy();
		WalkPhysics.tick(world, p, probe, run);
		boolean jump = !probe.onGround;
		return command(new Input(yaw, 1, 0, jump, false, sprint), null, "parkour", Signal.NONE, 0);
	}

	/** Whether a jump's landing is on the step's target at its height, or further on along the path. */
	private boolean landsOnWay(Body landing, Step step) {
		if (landing == null) return false;
		// Into a climb: caught anywhere in its column near the planned height.
		if (WalkPhysics.climbing(world, landing) && WalkPhysics.climbable(world, step.to().getX(), step.to().getY(), step.to().getZ())
			&& Mth.floor(landing.x) == step.to().getX() && Mth.floor(landing.z) == step.to().getZ()
			&& Math.abs(landing.y - step.feet()) < 1.2) return true;
		// On the target, or on a cell further along the path (a jump carried over a short climb lands beyond it), at its height.
		BlockPos at = nodeOf(landing);
		for (int i = index; i < Math.min(steps.size(), index + 4); i++) {
			Step s = steps.get(i);
			if (s.to().equals(at) && Math.abs(landing.y - s.feet()) <= 0.01) return true;
		}
		return false;
	}

	private Command bridge(BlockSource world, Body b, Params p, Step step) {
		BlockPos place = step.place();
		int there = world.state(place.getX(), place.getY(), place.getZ());
		Vec3 target = step.target();
		float yaw = yawTo(b, target);
		if (there >= 0 && !States.replaceable(there)) {
			return command(new Input(yaw, 1, 0, false, true, false), null, "bridging", Signal.NONE, 0);
		}
		if (step.against() == null) {
			// Airplace: nothing to click, so no edge to sneak out to - placed from where the body stands.
			if (waitTicks-- > 0) return command(new Input(yaw, 0, 0, false, true, false), null, "bridging", Signal.NONE, 0);
			waitTicks = PLACE_WAIT;
			return command(new Input(yaw, 0, 0, false, true, false), new Action(ActionKind.PLACE, place, null, Vec3.atCenterOf(place), false), "bridging", Signal.NONE, 0);
		}
		// Out to the edge on sneak (the ledge clip holds the feet on), the eyes past the face to click.
		int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
		double past = dx != 0 ? (b.x - (step.from().getX() + (dx > 0 ? 1 : 0))) * dx : (b.z - (step.from().getZ() + (dz > 0 ? 1 : 0))) * dz;
		if (past < 0.15 && stepTicks < 60) {
			return command(new Input(yaw, 1, 0, false, true, false), null, "bridging", Signal.NONE, 0);
		}
		if (waitTicks > 0) {
			waitTicks--;
			return command(new Input(yaw, 0, 0, false, true, false), null, "bridging", Signal.NONE, 0);
		}
		waitTicks = PLACE_WAIT;
		BlockPos against = place.relative(step.against());
		Vec3 hit = Vec3.atCenterOf(against).add(step.against().getOpposite().getUnitVec3().scale(0.5));
		return command(new Input(yaw, 0, 0, false, true, false), new Action(ActionKind.PLACE, place, step.against(), hit, false), "bridging", Signal.NONE, 0);
	}

	/**
	 * Up a block by jumping and placing it under the feet. Straight up, as the physics has it: on the ground, still over the
	 * column's middle first (momentum counted, {@link #approach}), then the jump with no movement key at all - a jump taken
	 * with a key held or speed left carried the body sideways, and it came down beside the block it placed; in the air,
	 * held over the middle by the keys that land it nearest ({@link #dropStraight}). The block goes in once the feet are
	 * over its top.
	 */
	private Command pillar(BlockSource world, Body b, Params p, Step step) {
		BlockPos place = step.place();
		int there = world.state(place.getX(), place.getY(), place.getZ());
		Vec3 centre = new Vec3(place.getX() + 0.5, b.y, place.getZ() + 0.5);
		boolean placed = there >= 0 && !States.replaceable(there);
		double off = Math.hypot(centre.x() - b.x, centre.z() - b.z);
		if (b.onGround) {
			if (placed) return command(still(), null, "pillaring", Signal.NONE, 0);
			if (off > 0.2 || b.horizontalSpeed() > 0.01) return command(approach(world, p, b, centre), null, "pillaring", Signal.NONE, 0);
			return command(new Input(lastYaw, 0, 0, true, false, false), null, "pillaring", Signal.NONE, 0);
		}
		Input keep = dropStraight(world, p, b, step);
		if (!placed && b.y >= place.getY() + 1.0 && waitTicks <= 0) {
			waitTicks = 4;
			Vec3 hit = step.against() == null ? Vec3.atCenterOf(place) : new Vec3(place.getX() + 0.5, place.getY(), place.getZ() + 0.5);
			return command(keep, new Action(ActionKind.PLACE, place, step.against(), hit, false), "pillaring", Signal.NONE, 0);
		}
		waitTicks--;
		return command(keep, null, "pillaring", Signal.NONE, 0);
	}

	private Command enterCrawl(BlockSource world, Body b, Params p, Step step) {
		BlockPos head = step.to().above();
		int trapdoor = world.state(head.getX(), head.getY(), head.getZ());
		Vec3 from = new Vec3(step.from().getX() + 0.5, b.y, step.from().getZ() + 0.5);
		Vec3 into = step.target();
		if (phase == Phase.WORK) {
			if (step.place() != null && !WalkCells.handTrapdoor(trapdoor)) {
				// Placed from the cell before, against the wall beside the head cell, low on its face: a bottom-half trapdoor.
				if (Math.hypot(from.x() - b.x, from.z() - b.z) > 0.3) return command(approach(world, p, b, from), null, "to the crawl", Signal.NONE, 0);
				if (waitTicks-- > 0) return command(stop(b), null, "placing a trapdoor", Signal.NONE, 0);
				waitTicks = PLACE_WAIT;
				if (++attempts > 4) return giveUp(b, step, "the trapdoor would not place");
				BlockPos against = head.relative(step.against());
				Vec3 hit = Vec3.atCenterOf(against).add(step.against().getOpposite().getUnitVec3().scale(0.5)).add(0, -0.25, 0);
				return command(stop(b), new Action(ActionKind.PLACE, head, step.against(), hit, true), "placing a trapdoor", Signal.NONE, 0);
			}
			phase = Phase.OPEN;
			waitTicks = 0;
			attempts = 0;
		}
		if (phase == Phase.OPEN) {
			if (!WalkCells.handTrapdoor(trapdoor)) return giveUp(b, step, "the trapdoor is gone");
			if (States.open(trapdoor)) {
				phase = Phase.ENTER;
			} else {
				if (waitTicks-- > 0) return command(still(), null, "opening the trapdoor", Signal.NONE, 0);
				waitTicks = TRAPDOOR_WAIT;
				if (++attempts > 4) return giveUp(b, step, "the trapdoor would not open");
				return command(still(), new Action(ActionKind.INTERACT, head, null, trapdoorHit(world, head, trapdoor), true), "opening the trapdoor", Signal.NONE, 0);
			}
		}
		if (phase == Phase.ENTER) {
			if (Math.hypot(into.x() - b.x, into.z() - b.z) > 0.15 || b.horizontalSpeed() > 0.03) {
				return command(approach(world, p, b, into), null, "under the trapdoor", Signal.NONE, 0);
			}
			phase = Phase.CLOSE;
			waitTicks = 0;
			attempts = 0;
		}
		// CLOSE
		if (b.pose == Pose.CRAWLING) return command(still(), null, "crawling", Signal.NONE, 0);
		if (!WalkCells.handTrapdoor(trapdoor)) return giveUp(b, step, "the trapdoor is gone");
		if (waitTicks-- > 0) return command(still(), null, "closing the trapdoor", Signal.NONE, 0);
		waitTicks = TRAPDOOR_WAIT;
		if (++attempts > 4) return giveUp(b, step, "the trapdoor would not close");
		if (!States.open(trapdoor)) return command(still(), null, "closing the trapdoor", Signal.NONE, 0);
		return command(still(), new Action(ActionKind.INTERACT, head, null, trapdoorHit(world, head, trapdoor), true), "closing the trapdoor", Signal.NONE, 0);
	}

	private static String name(int s) {
		return States.door(s) ? "the door" : States.fenceGate(s) ? "the gate" : "the trapdoor";
	}

	/** Gives up the step being walked, as one of its own failures would: the path dropped, the move left out of the next plan. */
	public Command giveUp(Body b, String why) {
		return path == null || index >= steps.size() ? new Command(stop(b), null, why, Signal.REPLAN, -1, 0) : giveUp(b, steps.get(index), why);
	}

	private Command giveUp(Body b, Step step, String why) {
		long failed = step.key();
		clear();
		return new Command(stop(b), null, why, Signal.REPLAN, -1, failed);
	}

	/** The middle of the trapdoor's slab as it is now: where a click lands on it. */
	private static Vec3 trapdoorHit(BlockSource world, BlockPos pos, int state) {
		List<AABB> boxes = WalkPhysics.boxes(state, pos.getX(), pos.getY(), pos.getZ());
		if (boxes.isEmpty()) return Vec3.atCenterOf(pos);
		return boxes.getFirst().getCenter().add(pos.getX(), pos.getY(), pos.getZ());
	}

	// Steering

	/** Where to head: the step's target, or down a straight run of steps to its far end. */
	private Vec3 aim(Step step) {
		Step last = step;
		for (int i = index + 1; i < Math.min(steps.size(), index + 5); i++) {
			if (!continuesStraight(i - 1)) break;
			last = steps.get(i);
		}
		return last.target();
	}

	/** Whether step {@code i + 1} carries on in the same direction as step {@code i}, both plain moves on foot. */
	private boolean continuesStraight(int i) {
		if (i + 1 >= steps.size()) return false;
		Step a = steps.get(i), n = steps.get(i + 1);
		if (!plain(a) || !plain(n) || a.crawl() != n.crawl()) return false;
		return Integer.signum(a.to().getX() - a.from().getX()) == Integer.signum(n.to().getX() - n.from().getX())
			&& Integer.signum(a.to().getZ() - a.from().getZ()) == Integer.signum(n.to().getZ() - n.from().getZ());
	}

	private static boolean plain(Step s) {
		return s.breaks().isEmpty() && s.toggles().isEmpty() && (s.move() == Move.WALK || s.move() == Move.JUMP || s.move() == Move.FALL);
	}

	/** Whether to let go of forward this tick: the drift alone reaches the step's end, and the path turns (or ends) there. */
	private boolean braking(Body b, Step step) {
		// Carried on at speed where the way goes on, or bends 45 degrees at most (a diagonal way's steps alternate).
		if (continuesStraight(index) || plain(step) && step.move() == Move.WALK && bendsGently(index)) return false;
		return braking(b, step.target());
	}

	private static boolean braking(Body b, Vec3 point) {
		double v = b.horizontalSpeed();
		// The geometric tail of the friction: 0.546 a tick on plain ground, the air's 0.91 off it (on a climb too).
		double drift = b.onGround ? v * GROUND_FRICTION / (1 - GROUND_FRICTION) : v * AIR_FRICTION / (1 - AIR_FRICTION);
		double d = Math.hypot(point.x() - b.x, point.z() - b.z);
		// Moving toward the point and the drift covers what is left.
		double toward = v < 1.0E-4 || d < 1.0E-4 ? 0 : (b.vx * (point.x() - b.x) + b.vz * (point.z() - b.z)) / (v * d);
		return toward > 0.7 && d <= drift + 0.05;
	}

	private boolean needsSneak(WalkCells cells, Body b, Step step) {
		if (step.crawl() || b.pose == Pose.CRAWLING) return false;
		Cell to = cells.cell(step.to().getX(), step.to().getY(), step.to().getZ());
		if (to.crouch()) return crouchFor("to", step.to(), to);
		Cell from = cells.cell(step.from().getX(), step.from().getY(), step.from().getZ());
		if (from.crouch()) return crouchFor("from", step.from(), from);
		if (index + 1 < steps.size()) {
			Step n = steps.get(index + 1);
			Cell next = cells.cell(n.to().getX(), n.to().getY(), n.to().getZ());
			return !n.crawl() && centre(b, step) < 1.3 && next.crouch() && crouchFor("next", n.to(), next);
		}
		return false;
	}

	private boolean crouchFor(String which, BlockPos pos, Cell cell) {
		sneakWhy = String.format(Locale.ROOT, "crouch cell (%s %s, feet %.3f room %.3f)", which, pos.toShortString(), cell.feet(), cell.room());
		return true;
	}

	private boolean sprintAllowed(Params p) {
		return mode != Mode.EFFICIENCY && p.canSprint();
	}

	/** Whether the step goes down into a cell the body may drop into: a fall, a ladder, or a step down. */
	private static boolean droppingOn(WalkCells cells, Step step) {
		Cell to = cells.cell(step.to().getX(), step.to().getY(), step.to().getZ());
		// Down from where the feet stand in the cell, not its base: off a raised floor (a slab's top, soul sand's 14/16
		// over a lower floor) the cell's base read the step down as level, and the edge guard sneaked at its rim.
		Cell from = cells.cell(step.from().getX(), step.from().getY(), step.from().getZ());
		double fromFeet = Double.isNaN(from.feet()) ? step.from().getY() : from.feet();
		return to.climb() || step.feet() < fromFeet - 0.01;
	}

	private static boolean wouldLeaveGround(BlockSource world, Body b, Params p, Input in) {
		if (!b.onGround) return false;
		Body probe = b.copy();
		for (int t = 0; t < 2; t++) {
			WalkPhysics.tick(world, p, probe, in);
			if (!probe.onGround && probe.y < b.y - 0.01) return true;
		}
		return !probe.onGround && probe.vy < 0;
	}

	/**
	 * Performance: whether a sprint-jump now gets further along the way than running on - by the physics, not by rule. The
	 * jump is simulated against running for as long as it is in the air: taken only where it is sprinting (no sprint, no
	 * boost - a brush against a wall has already ended it), runs into nothing on the way (a 2- or 3-high tunnel's ceiling
	 * is fine: the head bumps, the boost stays), lands level on a cell the straight run goes on from (room left to brake),
	 * and is ahead of the run when it lands. A jump from low speed is not: in the air the body gains a fifth of what it
	 * does on the ground.
	 */
	private boolean hopLands(BlockSource world, WalkCells cells, Body b, Params p, float yaw) {
		if (!b.onGround || b.jumpCooldown > 0 || b.pose != Pose.STANDING || !b.sprinting || b.horizontalCollision) return false;
		// The level run ahead: plain walking steps at this height, as far as a jump can carry (Jump Boost keeps it up for a
		// score of ticks and lands it eight blocks on - looking only a few steps ahead, no such jump ever landed on the way).
		int end = index;
		while (end < Math.min(steps.size() - 1, index + HOP_REACH) && level(steps.get(end), b)) end++;
		if (end - index < 2) return false;
		Vec3 along = steps.get(Math.min(end, index + 3)).target().subtract(b.x, b.y, b.z).multiply(1, 0, 1);
		if (along.lengthSqr() < 1.0E-6) return false;
		along = along.normalize();
		Body hop = b.copy(), run = b.copy();
		Input run1 = new Input(yaw, 1, 0, false, false, true);
		for (int t = 0; t < 80; t++) {
			WalkPhysics.tick(world, p, hop, t == 0 ? new Input(yaw, 1, 0, true, false, true) : run1);
			WalkPhysics.tick(world, p, run, run1);
			if (hop.horizontalCollision || !hop.sprinting) return false;
			if (t > 0 && hop.onGround) {
				if (Math.abs(hop.y - b.y) > 0.01) return false;
				if ((hop.x - run.x) * along.x() + (hop.z - run.z) * along.z() < 0.05) return false;
				BlockPos at = nodeOf(hop);
				// Onto a cell of the level run where it bends 45 degrees at most: never onto the end of the run, a sharp turn
				// or a jump's take-off, where the landing's speed would carry it past.
				for (int i = index; i < end; i++) {
					if (steps.get(i).to().equals(at)) return bendsGently(i);
				}
				return false;
			}
		}
		return false;
	}

	/** A plain walk on the level: no climb, drop or jump, nothing mined, placed or clicked. */
	private static boolean level(Step s, Body b) {
		return plain(s) && s.move() == Move.WALK && !s.crawl() && Math.abs(s.feet() - b.y) < 0.01 && s.from().getY() == s.to().getY();
	}

	private static boolean level(Step s, Body b, int y) {
		return plain(s) && s.move() == Move.WALK && !s.crawl() && s.from().getY() == y && s.to().getY() == y;
	}

	/** Whether the way turns 45 degrees at most from step {@code i} to the next. */
	private boolean bendsGently(int i) {
		if (i + 1 >= steps.size()) return false;
		Step a = steps.get(i), n = steps.get(i + 1);
		Vec3 u = Vec3.atLowerCornerOf(a.to().subtract(a.from())).multiply(1, 0, 1), v = Vec3.atLowerCornerOf(n.to().subtract(n.from())).multiply(1, 0, 1);
		if (u.lengthSqr() == 0 || v.lengthSqr() == 0) return false;
		return u.normalize().dot(v.normalize()) > 0.7;
	}

	/**
	 * In the air on the way down to {@code target}: forward (1), nothing (0) or back (-1), whichever lands the body's
	 * middle nearest the target's, along the yaw. The landing tick is where the fall alone reaches the target's height
	 * (gravity and drag tick by tick); each choice adds its 0.02 a tick (0.026 sprinting forward) under the air's 0.91
	 * drag. Forward wins ties: speed kept is never lost.
	 */
	/**
	 * In the air over something in the way: forward only once it no longer runs into it - still rising, a press this tick
	 * that the physics stops against a block waits a tick, as a player jumping a low wall waits to clear its top - then
	 * {@link #airForward} onto the target. Pressed at once, the body meets the obstacle's face below its top and comes down
	 * on top of it.
	 */
	static int hopForward(BlockSource world, Params p, Body b, Vec3 target, float yaw) {
		if (b.vy > 0) {
			Body probe = b.copy();
			WalkPhysics.tick(world, p, probe, new Input(yaw, 1, 0, false, false, false));
			if (probe.horizontalCollision) return 0;
		}
		// Still over it - something solid under the body above the floor it is to land on: on, or it comes down on top.
		if (b.y > target.y() + 0.05 && !WalkPhysics.empty(world, new AABB(b.x - 0.3, target.y() + 0.01, b.z - 0.3, b.x + 0.3, b.y, b.z + 0.3))) return 1;
		return airForward(b, target, p, yaw);
	}

	static int airForward(Body b, Vec3 target, Params p, float yaw) {
		float r = yaw * (float) (Math.PI / 180.0);
		double ux = -Mth.sin(r), uz = Mth.cos(r);
		double along = (target.x() - b.x) * ux + (target.z() - b.z) * uz;
		double v = b.vx * ux + b.vz * uz;
		double y = b.y, vy = b.vy;
		double[] travel = new double[3], speed = {v, v, v};
		double[] accel = {(b.sprinting ? 0.025999999 : 0.02) * 0.98, 0, -0.02 * 0.98};
		for (int t = 0; t < 80; t++) {
			for (int i = 0; i < 3; i++) {
				speed[i] += accel[i];
				travel[i] += speed[i];
				speed[i] *= 0.91;
			}
			y += vy;
			vy = (vy - p.gravity()) * 0.98;
			if (vy < 0 && y <= target.y()) break;
		}
		int best = 1;
		double bestError = Math.abs(travel[0] - along);
		if (Math.abs(travel[1] - along) < bestError - 0.05) {
			best = 0;
			bestError = Math.abs(travel[1] - along);
		}
		if (Math.abs(travel[2] - along) < bestError - 0.05) best = -1;
		return best;
	}

	/**
	 * The jump the parkour step makes from here: run on, jump on the last tick on the ground, then steer the air onto the
	 * target ({@link #airForward}). Null if it never lands.
	 */
	static Body simulateJump(BlockSource world, Params p, Body start, float yaw, boolean sprint, Vec3 target, boolean intoClimb) {
		Body b = start.copy();
		boolean airborne = false;
		for (int t = 0; t < 60; t++) {
			Input run = new Input(yaw, airborne && !intoClimb ? airForward(b, target, p, yaw) : 1, 0, false, false, sprint);
			boolean jump = false;
			if (b.onGround && !airborne) {
				Body probe = b.copy();
				WalkPhysics.tick(world, p, probe, run);
				jump = !probe.onGround;
			}
			WalkPhysics.tick(world, p, b, jump ? new Input(yaw, 1, 0, true, false, sprint) : run);
			airborne |= !b.onGround;
			// Down on a floor, or caught by a ladder or vines on the way (no floor needed to stop there).
			if (airborne && (b.onGround || WalkPhysics.climbing(world, b))) return b;
			if (b.y < start.y - 6) return null;
		}
		return null;
	}

	// Helpers

	/**
	 * The cell to plan from: the one the feet are in, or - overhanging an edge, the feet over air - the cell under the body
	 * it stands on, nearest its middle.
	 */
	public static BlockPos startNode(BlockSource world, Set<Block> forbidden, Body b) {
		BlockPos node = nodeOf(b);
		WalkCells cells = new WalkCells(world, forbidden);
		if (cells.cell(node.getX(), node.getY(), node.getZ()).usable()) return node;
		// Under water: the surface cell over it.
		for (int y = node.getY() + 1; y <= node.getY() + 6 && cells.isWater(world.state(node.getX(), y - 1, node.getZ())); y++) {
			if (cells.cell(node.getX(), y, node.getZ()).usable() && cells.cell(node.getX(), y, node.getZ()).water()) return new BlockPos(node.getX(), y, node.getZ());
		}
		BlockPos best = node;
		double bestD = Double.MAX_VALUE;
		// Up on something narrower than a cell's middle (an open trapdoor's edge, a fence post) a block or so above a
		// floor: the cell under it, which the walk steps or drops down into.
		for (int x = Mth.floor(b.x - 0.3); x <= Mth.floor(b.x + 0.3); x++) {
			for (int z = Mth.floor(b.z - 0.3); z <= Mth.floor(b.z + 0.3); z++) {
				for (int y = node.getY() - 1; y >= node.getY() - 2; y--) {
					Cell c = cells.cell(x, y, z);
					if (!c.usable() || b.y - c.feet() > 1.6 || b.y < c.feet()) continue;
					double d = Mth.square(x + 0.5 - b.x) + Mth.square(z + 0.5 - b.z) + 4;
					if (d < bestD) {
						bestD = d;
						best = new BlockPos(x, y, z);
					}
				}
			}
		}
		for (int x = Mth.floor(b.x - 0.3); x <= Mth.floor(b.x + 0.3); x++) {
			for (int z = Mth.floor(b.z - 0.3); z <= Mth.floor(b.z + 0.3); z++) {
				for (int y = node.getY(); y >= node.getY() - 1; y--) {
					Cell c = cells.cell(x, y, z);
					if (!c.usable() || Math.abs(c.feet() - b.y) > 0.6) continue;
					double d = Mth.square(x + 0.5 - b.x) + Mth.square(z + 0.5 - b.z);
					if (d < bestD) {
						bestD = d;
						best = new BlockPos(x, y, z);
					}
				}
			}
		}
		return best;
	}

	/** The cell the feet are in ({@link WalkCells}' rounding). */
	public static BlockPos nodeOf(Body b) {
		return BlockPos.containing(b.x, Math.floor(b.y + 0.5 - 1.0E-6), b.z);
	}

	private static double centre(Body b, Step s) {
		return Math.hypot(s.to().getX() + 0.5 - b.x, s.to().getZ() + 0.5 - b.z);
	}

	static float yawTo(Body b, Vec3 point) {
		double dx = point.x() - b.x, dz = point.z() - b.z;
		if (dx * dx + dz * dz < 1.0E-6) return 0;
		return (float) Mth.wrapDegrees(Math.toDegrees(Math.atan2(dz, dx)) - 90);
	}

	/**
	 * Standing still: no keys, sneak held on the ground so whatever speed is left never carries the feet off an edge - but
	 * not on scaffolding, which sneaking sinks through.
	 */
	private Input stop(Body b) {
		return halt(b, lastYaw);
	}

	/**
	 * Standing still: the keys let go - and sneak held only where the coast would carry the body off the ground, its edge
	 * clipping the slide. Never otherwise: the sneaking pose is read from the last tick's key, so a needless sneak held the
	 * next move back at an edge (a walk off a ledge stopped at its rim).
	 */
	private Input halt(Body b, float yaw) {
		// In water sneak sinks: swim up instead, and stay at the surface.
		if (swimming) return new Input(yaw, 0, 0, true, false, false);
		Input off = new Input(yaw, 0, 0, false, false, false);
		if (!b.onGround || onScaffolding(world, b) || params == null) return off;
		Body probe = b.copy();
		for (int t = 0; t < 12; t++) {
			WalkPhysics.tick(world, params, probe, off);
			if (!probe.onGround) {
				sneakWhy = "halt at an edge (" + status + ")";
				return new Input(yaw, 0, 0, false, true, false);
			}
		}
		return off;
	}

	/** Whether the feet are on or in scaffolding. */
	private static boolean onScaffolding(BlockSource world, Body b) {
		int x = Mth.floor(b.x), z = Mth.floor(b.z);
		return WalkPhysics.isScaffolding(world, x, Mth.floor(b.y - 0.01), z) || WalkPhysics.isScaffolding(world, x, Mth.floor(b.y), z);
	}

	/** Standing still with sneak let go: a trapdoor clicked while sneaking would take the held block instead of opening. */
	private Input still() {
		return new Input(lastYaw, 0, 0, false, false, false);
	}

	private Command command(Input in, Action action, String what, Signal signal, int from) {
		status = what;
		if (in.forward() != 0 || in.strafe() != 0 || in.jump()) lastYaw = in.yaw();
		return new Command(in, action, what, signal, from, 0);
	}
}
