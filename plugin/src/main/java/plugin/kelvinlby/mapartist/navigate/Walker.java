package plugin.kelvinlby.mapartist.navigate;

import com.zenith.event.client.ClientBotTick;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.dimension.DimensionData;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.geysermc.mcprotocollib.protocol.data.game.entity.Effect;
import org.geysermc.mcprotocollib.protocol.data.game.entity.attribute.AttributeType;
import org.geysermc.mcprotocollib.protocol.data.game.entity.metadata.Pose;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.interact.BlockBreaker;
import plugin.kelvinlby.mapartist.interact.BlockPlacer;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.interact.Tools;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.BlockSource;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;
import plugin.kelvinlby.mapartist.navigate.walk.WalkController;
import plugin.kelvinlby.mapartist.navigate.walk.WalkEngine;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPhysics;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.EVENT_BUS;
import static com.zenith.Globals.INPUTS;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The walking navigator (Singularity's Navigator walk, ported to ZenithProxy): a {@link WalkController} walks the path
 * a {@link WalkEngine} plans over the live chunk cache, one command per bot tick. The command's keys go out as an
 * {@link InputRequest} faced along the planned yaw; its blocks are mined ({@link BlockBreaker}), placed
 * ({@link BlockPlacer}) or clicked open, with the keys turned to walk the same way while the look is on the block.
 *
 * <p>One walk at a time: {@link #walkTo} replaces any walk under way (its future completes {@code CANCELLED}).
 *
 * <p>Block-precise: a walk completes {@code ARRIVED} only once the bot has come to rest with its feet in the goal block
 * (the goal's column for a column goal). With {@link Options#hold} it then holds that block - sneaking on a ladder,
 * kept at the top of its block in water, walked back if pushed out - until the next {@link #walkTo}, {@link #cancel} or
 * {@link #release}; holding keeps this walker's input priority, so idle movers such as AntiAFK stay off meanwhile.
 */
public final class Walker {
	/**
	 * Input and inventory request priority: above ZenithProxy's idle and background movers (AntiAFK 5000, SpawnPatrol 6000,
	 * its own pathfinder 7000), below what must be able to override a walk (Click 9000, AutoEat 11000, AutoArmor 12000,
	 * AutoTotem 13000).
	 */
	public static final int INPUT_PRIORITY = 8000;
	public static final int INVENTORY_PRIORITY = 8000;
	/** Ticks run before ZenithProxy's input manager reads the tick's requests. */
	private static final int TICK_PRIORITY = 0;
	/** Cells a first plan searches at most, and how long it may take; a later plan's limit (the walk goes on meanwhile). */
	private static final int WALK_NODES = 150_000;
	private static final long WALK_MILLIS = 2_000, REPLAN_MILLIS = 700;

	/** How a walk ended. */
	public enum Outcome { ARRIVED, FAILED, CANCELLED }

	public record Result(Outcome outcome, String message) {}

	/**
	 * What a walk may do on the way.
	 *
	 * @param mine       blocks in the way may be mined
	 * @param place      blocks may be bridged and pillared with {@code scaffold}, and trapdoors placed for a crawl
	 * @param interact   doors, fence gates and trapdoors may be opened and shut
	 * @param inventory  items may be swapped in from the main inventory (else only the hotbar is used)
	 * @param scaffold   the blocks placed for bridges and pillars
	 * @param avoid      blocks never walked into or onto (water and lava stand for all of their fluid)
	 * @param noFall     drops are never harmful (a NoFall module is on)
	 * @param stuckMillis how long the walk may be without any path before it fails
	 * @param hold       once arrived, keep the bot in the goal block until the next walk, cancel or release
	 */
	public record Options(Mode mode, boolean mine, boolean place, boolean interact, boolean inventory, Set<Block> scaffold,
						  Set<Block> avoid, boolean noFall, long stuckMillis, boolean hold) {
		public static final Set<Block> DEFAULT_SCAFFOLD = Set.of(BlockRegistry.COBBLESTONE, BlockRegistry.STONE, BlockRegistry.DIRT,
			BlockRegistry.NETHERRACK, BlockRegistry.COBBLED_DEEPSLATE, BlockRegistry.ANDESITE, BlockRegistry.DIORITE, BlockRegistry.GRANITE,
			BlockRegistry.END_STONE, BlockRegistry.BLACKSTONE, BlockRegistry.BASALT, BlockRegistry.TUFF);
		public static final Options DEFAULT = new Options(Mode.BALANCED, true, true, true, true, DEFAULT_SCAFFOLD, Set.of(), false, 15_000, true);
		/** Walking only: nothing mined, placed or clicked. */
		public static final Options WALK_ONLY = new Options(Mode.BALANCED, false, false, false, false, Set.of(), Set.of(), false, 15_000, true);
	}

	/**
	 * Something that may carry the bot part of a walk's way before the walk itself (an elytra bounce): asked once per
	 * walk; null walks all the way.
	 */
	public interface Flight {
		Leg leg(WalkPlanner.Goal goal, Options options);

		/**
		 * A leg that leaves at least the last {@code onFoot} blocks before the goal to the walk (it aims that far short of
		 * the goal); null walks all the way. By default a flight that cannot do that walks.
		 */
		default Leg leg(WalkPlanner.Goal goal, Options options, double onFoot) {
			return onFoot > 0 ? null : leg(goal, options);
		}
	}

	/** A leg run before the walk, one tick at a time on the walker's tick; the walk goes on from wherever it ends. */
	public interface Leg {
		/** One tick; true once over (the bot on the ground, at rest). */
		boolean tick();

		/** The walk was cancelled or replaced: let go now. */
		void abort();

		String status();
	}

	private volatile Flight flight;
	private Leg leg;
	private Trip trip;
	/** The block this walk last started mining (reported once to {@link #onMine}). */
	private Trip minedTrip;
	private BlockPos mined;

	/** Told of each block a walk starts mining: its position, its state then, and the walk's options. */
	@FunctionalInterface
	public interface MineListener {
		void mining(BlockPos pos, int state, Options options);
	}

	/** Told of every block a walk starts mining (the build puts back what container walks dig out of the band). May be null. */
	public static volatile MineListener onMine;

	private static void mining(BlockPos pos, int state, Options options) {
		MineListener l = onMine;
		if (l == null) return;
		try {
			l.mining(pos, state, options);
		} catch (RuntimeException e) {
			LOG.warn("Walker: mine listener failed", e);
		}
	}
	private WalkEngine engine;
	private BlockSource world;
	private DimensionData engineDimension;
	private WalkController controller;
	private long generation;
	private final LongOpenHashSet failedMoves = new LongOpenHashSet();
	private WalkPhysics.Params params;
	private long lostSince;
	private long tick, replanTick;
	private boolean asked;
	private int joinTicks;
	private String status = "idle";
	/** Arrived and holding the goal block (the trip's future is complete). */
	private boolean holding;
	/** The last ticks of the walk, one line each: what it did and why (for debugging). */
	private final java.util.ArrayDeque<String> trace = new java.util.ArrayDeque<>();
	private static final int TRACE_LINES = 200;

	/** {@code onFoot}: the last blocks always walked (0: a leg may go all the way); see {@link Flight#leg(WalkPlanner.Goal, Options, double)}. */
	private record Trip(WalkPlanner.Goal goal, Options options, double onFoot, CompletableFuture<Result> future) {}

	/** How often a walk asks the {@link Flight} again on the way (ticks): a start in a cramped spot may bounce once clear. */
	private static final int FLIGHT_ASK_TICKS = 20;
	/** The last block action (mine, place, click) of the walk, as a tick: no leg starts within a second of one. */
	private long lastActionTick = -1000;

	public Walker() {
		EVENT_BUS.subscribe(this, of(ClientBotTick.class, TICK_PRIORITY, this::onTick));
	}

	// API

	/** Installs (or with null removes) the {@link Flight} asked at the start of every walk. */
	public void flight(Flight flight) {
		this.flight = flight;
	}

	/** Walks to the block {@code x, y, z} (feet in that block), or anywhere in column {@code x, z} when {@code y} is null. */
	public synchronized CompletableFuture<Result> walkTo(int x, Integer y, int z, Options options) {
		return walkTo(new WalkPlanner.Goal(x, y, z), options);
	}

	public synchronized CompletableFuture<Result> walkTo(WalkPlanner.Goal goal, Options options) {
		return walkTo(goal, options, 0);
	}

	/**
	 * A walk whose last {@code onFoot} blocks are always walked: the {@link Flight} may carry the bot only up to that far
	 * short of the goal (walks to pick up drops, which a bounce would slide past: far away it bounces, near the drop it
	 * walks).
	 */
	public synchronized CompletableFuture<Result> walkTo(int x, Integer y, int z, Options options, double onFoot) {
		return walkTo(new WalkPlanner.Goal(x, y, z), options, onFoot);
	}

	private CompletableFuture<Result> walkTo(WalkPlanner.Goal goal, Options options, double onFoot) {
		finish(Outcome.CANCELLED, "replaced by a new walk");
		holding = false;
		trip = new Trip(goal, options, onFoot, new CompletableFuture<>());
		leg = askFlight();
		controller = new WalkController(forbidden());
		controller.setGoal(goal, options.mode());
		generation++;
		failedMoves.clear();
		params = null;
		lostSince = 0;
		asked = false;
		joinTicks = 0;
		status = "walking";
		LOG.info("Walker: walking to {}", describe(goal));
		trace("start: walk to " + describe(goal));
		return trip.future();
	}

	/** Stops the walk under way, or lets go of the block held after one. */
	public synchronized void cancel() {
		finish(Outcome.CANCELLED, "cancelled");
	}

	/** Lets go of the block held after a walk (nothing when walking or idle). */
	public synchronized void release() {
		if (holding) finish(Outcome.CANCELLED, "released");
	}

	/** Whether a walk is under way (not counting holding the block after one). */
	public synchronized boolean active() {
		return trip != null && !holding;
	}

	/** Whether the walker is holding the bot in the block it walked to. */
	public synchronized boolean holding() {
		return holding;
	}

	public synchronized WalkPlanner.Goal goal() {
		return trip == null ? null : trip.goal();
	}

	public synchronized String status() {
		return status;
	}

	/** The targets of the steps still ahead. */
	public synchronized List<Vec3> route() {
		List<Vec3> points = new ArrayList<>();
		if (controller == null) return points;
		List<WalkPlanner.Step> steps = controller.steps();
		for (int i = controller.index(); i < steps.size(); i++) points.add(steps.get(i).target());
		return points;
	}

	/** The last ticks of walking, oldest first: keys, look, body and step, one line a tick. */
	public synchronized List<String> trace() {
		return List.copyOf(trace);
	}

	private void trace(String line) {
		trace.addLast(tick + " " + line);
		while (trace.size() > TRACE_LINES) trace.removeFirst();
	}

	/** Stops the walk and the planner thread for good (plugin shutdown). */
	public synchronized void shutdown() {
		cancel();
		if (engine != null) engine.shutdown();
		engine = null;
	}

	private void finish(Outcome outcome, String message) {
		if (leg != null) {
			Leg l = leg;
			leg = null;
			try {
				l.abort();
			} catch (RuntimeException e) {
				LOG.warn("Walker: leg abort failed", e);
			}
		}
		if (trip == null) return;
		trace("end: " + outcome + " " + message);
		Trip done = trip;
		trip = null;
		controller = null;
		if (holding) {
			// The walk's future completed on arrival; this only lets go of the block
			holding = false;
			status = message;
			return;
		}
		status = outcome == Outcome.ARRIVED ? "arrived" : message;
		LOG.info("Walker: {} ({})", outcome, message);
		done.future().complete(new Result(outcome, message));
	}

	// Tick

	private synchronized void onTick(ClientBotTick event) {
		tick++;
		if (trip == null) return;
		try {
			tickWalk();
		} catch (Exception e) {
			LOG.error("Walker: tick failed", e);
			finish(Outcome.FAILED, "error: " + e);
		}
	}

	private void tickWalk() {
		if (leg != null) {
			boolean over;
			try {
				over = leg.tick();
			} catch (RuntimeException e) {
				LOG.warn("Walker: leg failed, walking from here", e);
				over = true;
			}
			status = leg.status();
			if (!over) {
				trace("leg: " + status);
				return;
			}
			LOG.info("Walker: leg over ({}), walking on to {}", status, describe(trip.goal()));
			trace("leg over: " + status);
			leg = null;
			joinTicks = 0;
			lostSince = 0;
		}
		ensureEngine();
		if (++joinTicks < 3) {
			status = "waiting";
			return;
		}
		if (!holding && tick % FLIGHT_ASK_TICKS == 0 && tick - lastActionTick > 20 && BOT.isOnGround() && controller.hasPath()) {
			// asked again on the way: the straight line to the goal may be clear now (out of the yard, past a wall)
			Leg l = askFlight();
			if (l != null) {
				LOG.info("Walker: a leg on the way to {}", describe(trip.goal()));
				trace("leg on the way");
				leg = l;
				// the path walked so far is dropped: the walk plans again from wherever the leg ends
				controller = new WalkController(forbidden());
				controller.setGoal(trip.goal(), trip.options().mode());
				generation++;
				asked = false;
				return;
			}
		}
		WalkPhysics.Body body = body();
		WalkPhysics.Params now = paramsNow();
		// An effect, the hunger bar or the step height changed what the path was priced for: the rest of it is planned
		// again while it is walked on (every jump is checked against the physics anyway)
		if (params != null && physicsChanged(params, now)) controller.refresh();
		params = now;

		WalkEngine.Result result = engine.poll();
		if (result != null && result.generation() == generation) accept(result);

		WalkController.Command c = controller.tick(world, body, now);
		if (c.action() != null && c.action().kind() == WalkController.ActionKind.PLACE && Hotbar.find(placeItem(c.action().trapdoor()), trip.options().inventory()) < 0) {
			// Out of blocks to place: the move is given up at once and the way planned again with what is left
			c = controller.giveUp(body, "no block to place");
		}
		if (c.failed() != 0) failedMoves.add(c.failed());
		if (c.action() != null) lastActionTick = tick;
		if (c.signal() == WalkController.Signal.ARRIVED) {
			if (!trip.options().hold()) {
				stopMoving();
				finish(Outcome.ARRIVED, "arrived at " + describe(trip.goal()));
				return;
			}
			if (!holding) {
				holding = true;
				LOG.info("Walker: ARRIVED at {}, holding it", describe(trip.goal()));
				trace("arrived, holding");
				trip.future().complete(new Result(Outcome.ARRIVED, "arrived at " + describe(trip.goal())));
			}
			status = "holding " + describe(trip.goal());
			apply(c, body);
			return;
		}
		if (c.signal() == WalkController.Signal.REPLAN) request(c.replanFrom(), body, now);
		status = c.status();

		if (controller.hasPath() || holding) lostSince = 0; // Held: walked back for as long as it takes
		else if (lostSince == 0) lostSince = System.currentTimeMillis();
		else if (System.currentTimeMillis() - lostSince > trip.options().stuckMillis()) {
			stopMoving();
			finish(Outcome.FAILED, "no way: " + status);
			return;
		}
		apply(c, body);
	}

	/** The {@link Flight}'s leg for the trip from here, or null (no flight, or it walks). */
	private Leg askFlight() {
		Flight f = flight;
		if (f == null || trip == null) return null;
		try {
			return trip.onFoot() > 0 ? f.leg(trip.goal(), trip.options(), trip.onFoot()) : f.leg(trip.goal(), trip.options());
		} catch (RuntimeException e) {
			LOG.warn("Walker: flight hook failed, walking", e);
			return null;
		}
	}

	private void ensureEngine() {
		DimensionData dim = CACHE.getChunkCache().getCurrentDimension();
		if (engine != null && dim == engineDimension) return;
		if (engine != null) engine.shutdown();
		engineDimension = dim;
		world = WalkWorld.current();
		engine = new WalkEngine(world);
		generation++;
		if (controller != null) controller.clear();
	}

	private void accept(WalkEngine.Result result) {
		WalkPlanner.Path path = result.path();
		if (path.empty()) {
			// No way from where the bot stands: the path walked so far (a partial one that ended short) is dropped, so the
			// stuck timer runs and the walk fails instead of re-planning from the end of it for ever. A later leg: walk on
			if (result.from() < 0) {
				status = "no way: " + path.status();
				controller.clear();
			}
			return;
		}
		controller.accept(path, result.from());
	}

	private void request(int from, WalkPhysics.Body body, WalkPhysics.Params now) {
		// Asked from the player at most every few ticks: the planner answers the newest request anyway
		if (from < 0 && asked && tick - replanTick < 5) return;
		boolean first = !asked;
		BlockPos start;
		boolean crawling;
		if (from < 0 || from >= controller.steps().size()) {
			from = -1;
			start = WalkController.startNode(world, forbidden(), body);
			crawling = body.pose == WalkPhysics.Pose.CRAWLING;
			replanTick = tick;
			asked = true;
		} else {
			WalkPlanner.Step step = controller.steps().get(from);
			start = step.to();
			crawling = step.crawl();
		}
		Options o = trip.options();
		// A continuation starts after the steps still to walk: the blocks they place are spoken for
		int scaffold = o.place() ? Math.max(0, Hotbar.count(placeItem(false), o.inventory()) - placementsAhead(from)) : 0;
		engine.offer(new WalkPlanner.Request(start, crawling, trip.goal(), o.mode(), now, o.mine(), o.place(), o.interact(),
			forbidden(), Tools.breakTime(), scaffold, o.place() ? handTrapdoor(o.inventory()) : null, falls(),
			new LongOpenHashSet(failedMoves), generation, WALK_NODES, first ? WALK_MILLIS : REPLAN_MILLIS, WalkPhysics.MAX_AIR), from);
	}

	/**
	 * Plays the tick: the keys faced along the command's yaw; with a block to mine, place or click, the look on the block
	 * and the keys turned to push the same way in the world.
	 */
	private void apply(WalkController.Command c, WalkPhysics.Body body) {
		WalkPhysics.Input in = c.input();
		WalkController.Action action = c.action();
		Input.Builder keys = Input.builder();
		Rotations.Rotation look = null;
		if (action != null) {
			BlockPos pos = action.pos();
			switch (action.kind()) {
				case BREAK -> {
					if (trip != minedTrip || !pos.equals(mined)) {
						minedTrip = trip;
						mined = pos;
						mining(pos, WalkWorld.current().state(pos.getX(), pos.getY(), pos.getZ()), trip.options());
					}
					if (BlockBreaker.prepare(this, pos, INVENTORY_PRIORITY) && BlockBreaker.inReach(pos)) {
						look = BlockBreaker.aim(pos);
						BlockBreaker.click(keys, pos);
					}
				}
				case PLACE -> {
					if (BlockPlacer.prepare(this, placeItem(action.trapdoor()), trip.options().inventory(), INVENTORY_PRIORITY) == 1) {
						BlockPlacer.Placement p = BlockPlacer.against(pos, action.against(), action.hit());
						if (BlockPlacer.inReach(p)) {
							look = p.rotation();
							BlockPlacer.click(keys, p);
						}
					}
				}
				case INTERACT -> {
					look = Rotations.to(action.hit());
					BlockPlacer.use(keys, pos);
				}
			}
		}
		int forward = in.forward(), strafe = in.strafe();
		float yaw = in.yaw(), pitch = in.pitch();
		if (look != null) {
			int[] k = reframe(forward, strafe, in.yaw(), look.yaw());
			forward = k[0];
			strafe = k[1];
			yaw = look.yaw();
			pitch = look.pitch();
		} else if (forward == 0 && strafe == 0 && !in.jump() && !BOT.isTouchingWater()) {
			// Nothing pressed: the look stays where it is (no needless turning)
			yaw = BOT.getYaw();
			pitch = BOT.getPitch();
		}
		// Never sprint touching water with the eyes out of it and not swimming (Grim's SprintG)
		boolean sprint = in.sprint() && !(BOT.isTouchingWater() && !body.submerged && !BOT.isSwimming());
		keys.pressingForward(forward > 0).pressingBack(forward < 0).pressingLeft(strafe > 0).pressingRight(strafe < 0)
			.jumping(in.jump()).sneaking(in.sneak()).sprinting(sprint);
		INPUTS.submit(InputRequest.builder().owner(this).input(keys.build()).yaw(yaw).pitch(pitch).priority(INPUT_PRIORITY).build());
		int i = controller.index();
		trace(String.format(java.util.Locale.ROOT, "%s | f%d s%d%s%s%s yaw %.1f/%.1f%s | %s | step %d %s",
			c.status(), forward, strafe, in.jump() ? " jump" : "", in.sneak() ? " sneak[" + controller.sneakWhy() + "]" : "", sprint ? " sprint" : "",
			yaw, pitch, action != null ? " " + action.kind() + " " + action.pos().toShortString() : "", body,
			i, i < controller.steps().size() ? describe(controller.steps().get(i)) : "-"));
	}

	private static String describe(WalkPlanner.Step s) {
		return s.move() + " " + s.from().toShortString() + " -> " + s.to().toShortString() + String.format(java.util.Locale.ROOT, " feet %.2f", s.feet())
			+ (s.crawl() ? " crawl" : "") + (s.breaks().isEmpty() ? "" : " breaks " + s.breaks()) + (s.place() != null ? " place " + s.place().toShortString() : "");
	}

	private void stopMoving() {
		INPUTS.submit(InputRequest.builder().owner(this).input(Input.builder().build()).priority(INPUT_PRIORITY).build());
	}

	/**
	 * The keys ({@code forward}, {@code strafe} with left positive) that under {@code toYaw} push nearest the way the
	 * given keys push under {@code fromYaw}: the walk goes on while the look is on a block.
	 */
	static int[] reframe(int forward, int strafe, float fromYaw, float toYaw) {
		if (forward == 0 && strafe == 0) return new int[] {0, 0};
		double[] want = push(forward, strafe, fromYaw);
		int bf = 0, bs = 0;
		double best = 0.3; // Nothing pressed rather than a push more than ~72 degrees off
		for (int f = -1; f <= 1; f++) {
			for (int s = -1; s <= 1; s++) {
				if (f == 0 && s == 0) continue;
				double[] v = push(f, s, toYaw);
				double dot = v[0] * want[0] + v[1] * want[1];
				if (dot > best) {
					best = dot;
					bf = f;
					bs = s;
				}
			}
		}
		return new int[] {bf, bs};
	}

	/** The unit world direction keys push under a yaw (Entity.moveRelative). */
	private static double[] push(int forward, int strafe, float yaw) {
		double l = Math.sqrt(forward * forward + strafe * strafe);
		double ix = strafe / l, iz = forward / l;
		double r = Math.toRadians(yaw), s = Math.sin(r), c = Math.cos(r);
		return new double[] {ix * c - iz * s, iz * c + ix * s};
	}

	// What the planner reads

	/** The bot's movement state, as the walking physics reads it. */
	private WalkPhysics.Body body() {
		WalkPhysics.Body b = new WalkPhysics.Body();
		b.x = BOT.getX();
		b.y = BOT.getY();
		b.z = BOT.getZ();
		b.vx = BOT.getVelocity().getX();
		b.vy = BOT.getVelocity().getY();
		b.vz = BOT.getVelocity().getZ();
		b.onGround = BOT.isOnGround();
		b.horizontalCollision = BOT.isHorizontalCollision();
		b.sprinting = BOT.isSprinting();
		b.sneakInput = BOT.isSneaking();
		Pose pose = BOT.getPose();
		b.inSneakingPose = pose == Pose.SNEAKING;
		b.pose = pose == Pose.SNEAKING ? WalkPhysics.Pose.CROUCHING : pose == Pose.SWIMMING ? WalkPhysics.Pose.CRAWLING : WalkPhysics.Pose.STANDING;
		b.swimming = BOT.isSwimming();
		b.submerged = WalkPhysics.eyesUnderWater(world, b);
		b.air = WalkPhysics.MAX_AIR;
		return b;
	}

	/** The bot's movement attributes and effects now (the sprint's own 30% taken back out of the speed). */
	private static WalkPhysics.Params paramsNow() {
		double speed = BOT.getAttributeValue(AttributeType.Builtin.MOVEMENT_SPEED, 0.1f);
		if (BOT.isSprinting()) speed /= 1.3;
		var player = CACHE.getPlayerCache().getThePlayer();
		var effects = player.getPotionEffectMap();
		double jumpBoost = effects.containsKey(Effect.JUMP_BOOST) ? 0.1 * (effects.get(Effect.JUMP_BOOST).getAmplifier() + 1) : 0;
		boolean canSprint = player.getFood() > 6 && !effects.containsKey(Effect.BLINDNESS);
		return new WalkPhysics.Params(speed, BOT.getAttributeValue(AttributeType.Builtin.JUMP_STRENGTH, 0.42f), jumpBoost,
			BOT.getAttributeValue(AttributeType.Builtin.GRAVITY, 0.08f), BOT.getAttributeValue(AttributeType.Builtin.STEP_HEIGHT, 0.6f),
			BOT.getAttributeValue(AttributeType.Builtin.SNEAKING_SPEED, 0.3f), canSprint);
	}

	private static boolean physicsChanged(WalkPhysics.Params a, WalkPhysics.Params b) {
		return Math.abs(a.jumpVelocity() - b.jumpVelocity()) > 0.01
			|| Math.abs(a.walkSpeed() - b.walkSpeed()) > a.walkSpeed() * 0.03 || a.canSprint() != b.canSprint()
			|| Math.abs(a.stepHeight() - b.stepHeight()) > 0.01 || Math.abs(a.gravity() - b.gravity()) > 0.001
			|| Math.abs(a.sneakSpeed() - b.sneakSpeed()) > 0.01;
	}

	/** Which drops hurt the bot now: its fall attributes, or none with NoFall. */
	private WalkPlanner.Falls falls() {
		return new WalkPlanner.Falls(BOT.getAttributeValue(AttributeType.Builtin.SAFE_FALL_DISTANCE, 3f),
			BOT.getAttributeValue(AttributeType.Builtin.FALL_DAMAGE_MULTIPLIER, 1f), trip.options().noFall());
	}

	private Set<Block> forbidden() {
		return trip == null ? Set.of() : trip.options().avoid();
	}

	private Predicate<ItemStack> placeItem(boolean trapdoor) {
		if (trapdoor) return BlockPlacer.places(Walker::handTrapdoorBlock);
		Set<Block> scaffold = trip.options().scaffold();
		return BlockPlacer.places(scaffold::contains);
	}

	private static boolean handTrapdoorBlock(Block b) {
		return b.blockTags().contains(BlockTags.TRAPDOORS) && b != BlockRegistry.IRON_TRAPDOOR;
	}

	/** A trapdoor a hand opens, carried: placed to crawl into a tunnel. */
	private static Block handTrapdoor(boolean inventory) {
		int slot = Hotbar.find(BlockPlacer.places(Walker::handTrapdoorBlock), inventory);
		return slot < 0 ? null : Hotbar.blockOf(Hotbar.stack(slot));
	}

	/** Bridges and pillars on the path from the step being walked through step {@code from} (none planning from the player). */
	private int placementsAhead(int from) {
		if (from < 0 || controller == null) return 0;
		List<WalkPlanner.Step> steps = controller.steps();
		int count = 0;
		for (int i = controller.index(); i <= from && i < steps.size(); i++) {
			WalkPlanner.Move move = steps.get(i).move();
			if (move == WalkPlanner.Move.BRIDGE || move == WalkPlanner.Move.PILLAR) count++;
		}
		return count;
	}

	static String describe(WalkPlanner.Goal goal) {
		return goal.y() == null ? goal.x() + ", " + goal.z() : goal.x() + ", " + goal.y() + ", " + goal.z();
	}

}
