package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.edit.Audit;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;
import plugin.kelvinlby.mapartist.build.plan.ColumnReq;
import plugin.kelvinlby.mapartist.build.plan.Load;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.build.service.ServiceLayer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * One task's runtime: the persisted {@link TaskRecord} plus everything recomputed after a restart (context, planner,
 * the trip's loads, the activity under way). Only touched on the tick thread or under the machine's lock.
 */
final class Run {
	final BuildMachine machine;
	final TaskRecord record;

	private BuildContext ctx;
	private ServiceLayer services;
	private boolean servicesStarted;

	/** The step under way in the current state, and its key (a different key aborts it). */
	private Activity activity;
	private String activityKey;
	/** The step that finished on the last {@link #drive} call (to read its result). */
	Activity finished;

	/** A service need being handled as an interrupt, and the state to go back to afterwards. */
	Activity service;
	State serviceReentry;
	/** COLLECT was entered mid-EDIT because drops were getting old: go back to EDIT after it, not to AUDIT. */
	boolean collectThenEdit;
	/** COLLECT was entered on the way to (or at) the depot: back to SERVICE_STOP after it. */
	boolean collectThenDepot;
	/** Recovery pass: rounds of column loads planned so far; the stray phase under way; strays done. */
	int recoveryRounds;
	boolean strayPhase, straysDone;
	/** The box the stray phase's COLLECT searches (the strays' positions, plus a margin). */
	plugin.kelvinlby.mapartist.navigate.geom.BlockPos[] strayBox;
	/** This depot stop already went back for drops once (no collect-depot loop). */
	boolean depotCollected;
	/** COLLECT cleared columns over trapped drops this many times for the current load (at most 2). */
	int uncoverRounds;

	/** Sub-step of the current state, reset on every state change; ticks spent in it. */
	int stage;
	long stageTicks;
	long ticks;

	// pause / resume
	boolean resuming;
	int resumeStage;
	long resumeTicks;
	long pausedAtMs;
	/** Ticks since the client came online (0 = not yet ticked since the join). */
	long onlineTicks;
	/** Last position counted into metersWalked; NaN after a gap. */
	double walkX = Double.NaN, walkZ;

	// trip scope (recomputed at NEXT_TRIP / resume)
	Map<Integer, ColumnReq> req;
	/**
	 * This trip's columns (x, z packed as in {@link BuildPhase#keepBand}): every column a pixel it finalizes depends on.
	 * Container walks never place in them and put back what they dig out of them (DugMender). Null: no trip under way.
	 */
	volatile java.util.Set<Long> passColumns;
	/** Blocks container walks dug out of {@link #passColumns}, not yet put back (guarded by itself). */
	final List<plugin.kelvinlby.mapartist.build.edit.DugMender.Dug> dug = new java.util.ArrayList<>();
	List<Load> loads;
	/** The load being worked: one of {@link #loads}, or a VERIFY fix load. */
	Load load;
	/** Columns of the load not edited yet (an interrupted editor's remaining ones, or AUDIT's mismatches). */
	List<ColumnEdit> pending;
	Audit audit;
	int auditRounds, editFailures, verifyRounds;
	/** RESTOCK took the current load's withdrawal already (a later RESTOCK of it takes only the extra items). */
	boolean loadStocked;
	/** VERIFY sent the bot back to fix band columns: after that load, hold the trip again. */
	boolean fixing;
	/** Extra items to withdraw at the next RESTOCK (an edit ran out of them). */
	final Map<String, Integer> extraWithdraw = new HashMap<>();
	/** EDIT: how often this trip an edit stopped for want of each item (a guard against a restock that never brings it). */
	final Map<String, Integer> missingRuns = new HashMap<>();
	/** Last known restock chest contents, item id -> count (from peeks and transfers). */
	final Map<String, Integer> chestStock = new HashMap<>();
	/**
	 * The last surface seen of each column (MapGeometry key): the band and the dead columns behind it are mostly out of
	 * view from the depot (view distance), so trips and loads are planned against what the bot last saw there, which is
	 * what it built itself. Kept for the session; a column never seen falls back to the planner's default.
	 */
	final Map<Integer, plugin.kelvinlby.mapartist.build.plan.Surface> seen = new HashMap<>();
	/** Supply last requested (to avoid repeating the same request every load). */
	Map<String, Integer> lastSupply = Map.of();

	// ending
	/** Outcome to report once RESTORE is done: DONE, FAILED or CANCELLED, and why. */
	State outcome = State.DONE;
	String outcomeReason;
	boolean cancelRequested;
	/** For a cancel: the unlocked map still has to go to the product chest. */
	boolean cancelDeliver;

	/** Last health seen (damage detection in HOLD). */
	float lastHealth = -1;
	int pixelsVerified = -1;

	// per-state scratch (reset where the state starts)
	/** CREATE_MAP: the one allowed selection of hotbar 8 outside HOLD is under way. */
	boolean createMapUse;
	/** RESTOCK / PLAN: container transfers to make in order, and the next one. */
	List<Map.Entry<plugin.kelvinlby.mapartist.navigate.geom.BlockPos, Map<String, Integer>>> transfers;
	int transferIndex;

	/** HANDOVER (account swap): completed when the account has given the task back; whether carried blocks are the task's. */
	java.util.concurrent.CompletableFuture<Void> handover;
	boolean handoverBlocks;
	/** SERVICE_STOP: the need being handled, and how many were handled in this stop. */
	plugin.kelvinlby.mapartist.build.service.Need depotNeed;
	int depotHandled;
	/** Remaining demand from this trip on (surplus test, recycling), per trip. */
	Map<String, Integer> remainingDemand;
	/** HOLD: server ticks counted with the map selected, and the server time at the last counted tick. */
	double holdCount, holdPrevTime;
	boolean holdPrevSelected;
	/** Ticks the map has been missing from the inventory (I2), and failed walks in a row. */
	int mapMissingTicks, walkFails;
	/** RESTORE: sub-step (0 return kit, 1 modules, 2 control lock). */
	int restoreStage;
	boolean outcomeEmitted;
	/** PLAN: tools and totems seen in the dump chest. */
	int dumpTotems = -1, dumpPickaxes = -1;

	Run(BuildMachine machine, TaskRecord record) {
		this.machine = machine;
		this.record = record;
		if (record.task != null && record.task.platform != null) {
			plugin.kelvinlby.mapartist.build.Cell cell = record.task.cell();
			// every block placed outside the map's columns is recorded for the recovery pass (TaskRecord.strays)
			plugin.kelvinlby.mapartist.interact.BlockPlacer.onPlace = pos -> {
				if (cell.sampled(pos.getX(), pos.getZ())) return;
				synchronized (record) {
					if (!record.strays.contains(pos)) record.strays.add(pos);
				}
			};
			// what a container walk's fallback digs out of this trip's columns is put back once it is out (DugMender);
			// only those walks may mine and place during a task, so a walk that may place is one of them
			plugin.kelvinlby.mapartist.navigate.Walker.onMine = (pos, state, options) -> {
				java.util.Set<Long> pass = passColumns;
				if (!options.place() || pass == null || !pass.contains(BuildPhase.xz(pos.getX(), pos.getZ()))) return;
				if (state < 0 || plugin.kelvinlby.mapartist.navigate.walk.States.isAir(state)) return;
				String block = plugin.kelvinlby.mapartist.navigate.walk.States.name(state);
				synchronized (dug) {
					if (dug.stream().noneMatch(d -> d.pos().equals(pos))) dug.add(new plugin.kelvinlby.mapartist.build.edit.DugMender.Dug(pos, block));
				}
			};
			plugin.kelvinlby.mapartist.build.io.Containers.mender(new plugin.kelvinlby.mapartist.build.io.Containers.Mender() {
				@Override
				public boolean due() {
					return plugin.kelvinlby.mapartist.build.edit.DugMender.due(dug);
				}

				@Override
				public plugin.kelvinlby.mapartist.build.Activity start() {
					return new plugin.kelvinlby.mapartist.build.edit.DugMender(ctx(), dug);
				}
			});
			int cx = cell.centerX(), cz = cell.centerZ();
			// the platform: the cell with its north strip and a margin, the lane and the stations south of it
			plugin.kelvinlby.mapartist.build.io.Drops.platform((x, z) -> x >= cx - 80 && x <= cx + 80 && z >= cz - 80 && z <= cz + 210);
			plugin.kelvinlby.mapartist.build.io.Drops.restore(record.drops);
		}
		if (record.task != null && record.task.settings != null) {
			int worn = plugin.kelvinlby.mapartist.build.io.Inventory.wornAt(record.task.settings.toolReserve);
			// every mining, the walker's too, keeps tools above the reserve with a burst's margin (I4); a worn tool goes
			// to the xp bath at once (ServiceLayer TOOL_CRITICAL)
			plugin.kelvinlby.mapartist.interact.Tools.allowed = st -> {
				int d = plugin.kelvinlby.mapartist.build.io.Items.durability(st);
				return d < 0 || d > worn;
			};
		}
		// walks of the working states may start with an elytra bounce (not while preparing, restoring or paused); walks
		// to drops keep their last Collector.ON_FOOT blocks on foot (Walker.walkTo with onFoot)
		MapArtistPlugin.WALKER.flight(new plugin.kelvinlby.mapartist.build.service.ElytraTravel(() -> {
			State st = record.state;
			return st.ordinal() > State.EQUIP.ordinal() && st.ordinal() < State.RESTORE.ordinal();
		}));
		if (record.task != null && record.task.palette != null)
			plugin.kelvinlby.mapartist.build.io.Items.colorKeyed(record.task.palette.values(),
				java.util.List.of(record.task.filler == null ? "minecraft:resin_block" : record.task.filler, BuildPlanner.DIRT));
		// a task saved before chest spots existed: take them from the config (its old chests were tied to palette order)
		if (record.task != null && (record.task.chestSpots == null || record.task.chestSpots.isEmpty()))
			record.task.chestSpots = plugin.kelvinlby.mapartist.build.Yard.chestSpots(MapArtistPlugin.CONFIG.get().platform);
		// stock as last read (a restart keeps it: the chests are read again only at SURVEY)
		if (record.chests != null)
			for (plugin.kelvinlby.mapartist.build.TaskRecord.ChestRead c : record.chests) c.items.forEach((k, n) -> chestStock.merge(k, n, Integer::sum));
	}

	// context and parts (created on first use: the parts may not be available yet)

	BuildContext ctx() {
		if (ctx == null) {
			ctx = new BuildContext(record, machine.store(), MapArtistPlugin.WALKER, new WorldView(record.task.cell()), machine.clock(),
				(kind, reason, detail) -> machine.emit(this, kind, reason, detail));
			Cell cell = record.task.cell();
			plugin.kelvinlby.mapartist.build.io.Containers.avoid(cell::sampled); // container walks stay off the map
		}
		return ctx;
	}

	BuildPlanner planner() {
		BuildContext c = ctx();
		if (c.planner == null) {
			c.planner = new BuildPlanner(record.task.blueprintBytes(), record.task.palette, record.task.filler);
			c.planner.airplace(record.task.settings.airplace);
			c.planner.keys(plugin.kelvinlby.mapartist.build.io.Items::key);
			c.planner.falls(item -> plugin.kelvinlby.mapartist.interact.PlaceEngine.falls(
				com.zenith.mc.block.BlockRegistry.REGISTRY.get(item.startsWith("minecraft:") ? item.substring(10) : item)));
			pixelsVerified = -1;
		}
		return c.planner;
	}

	boolean hasPlanner() {
		return ctx != null && ctx.planner != null;
	}

	ServiceLayer services() {
		if (services == null) services = new ServiceLayer(ctx());
		if (!servicesStarted) {
			services.start();
			servicesStarted = true;
		}
		return services;
	}

	void stopServices() {
		if (services != null && servicesStarted) {
			servicesStarted = false;
			try {
				services.stop();
			} catch (RuntimeException e) {
				LOG.warn("MapArtist: ServiceLayer.stop failed", e);
			}
		}
	}

	Trip trip() {
		List<Trip> trips = planner().trips();
		return record.tripIndex < trips.size() ? trips.get(record.tripIndex) : null;
	}

	// activities

	/**
	 * Ticks the activity {@code key}, creating it with {@code factory} when it is not the one under way. On DONE or
	 * FAILED it is kept in {@link #finished} and the next call with the same key starts a new one.
	 */
	Activity.Status drive(String key, Supplier<Activity> factory) {
		if (activity == null || !key.equals(activityKey)) {
			abortActivity();
			activity = factory.get();
			activityKey = key;
		}
		Activity a = activity;
		Activity.Status s = a.tick();
		if (s != Activity.Status.RUNNING) {
			finished = a;
			activity = null;
			activityKey = null;
			if (s == Activity.Status.FAILED) LOG.info("MapArtist: {} failed: {}", key, a.failure());
		}
		return s;
	}

	Activity activity() {
		return activity;
	}

	/** True when nothing is under way or the step under way is between atomic steps. */
	boolean atSafePoint() {
		return activity == null || activity.atSafePoint();
	}

	void abortActivity() {
		Activity a = activity;
		activity = null;
		activityKey = null;
		if (a == null) return;
		if (a instanceof plugin.kelvinlby.mapartist.build.edit.ColumnEditor editor) {
			try {
				pending = editor.remaining();
			} catch (RuntimeException e) {
				LOG.warn("MapArtist: ColumnEditor.remaining failed", e);
			}
		}
		try {
			a.abort();
		} catch (RuntimeException e) {
			LOG.warn("MapArtist: abort failed", e);
		}
	}

	void abortService() {
		Activity a = service;
		service = null;
		if (a == null) return;
		try {
			a.abort();
		} catch (RuntimeException e) {
			LOG.warn("MapArtist: service abort failed", e);
		}
	}

	/** Drop everything recomputed per trip (after resume, a new trip, map restart). */
	void clearTrip() {
		req = null;
		loads = null;
		load = null;
		pending = null;
		audit = null;
		auditRounds = 0;
		editFailures = 0;
		fixing = false;
		extraWithdraw.clear();
		missingRuns.clear();
	}

	// transitions (delegated to the machine)

	void go(State state) {
		machine.go(this, state);
	}

	void pause(String reason, String item) {
		machine.pause(this, reason, item);
	}

	void fail(String reason) {
		machine.fail(this, reason);
	}

	void emit(String kind, String reason, Object detail) {
		machine.emit(this, kind, reason, detail);
	}

	void warn(String reason, Object detail) {
		emit("warning", reason, detail);
	}

	void save() {
		machine.save(this);
	}
}
