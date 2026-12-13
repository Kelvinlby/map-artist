package plugin.kelvinlby.mapartist.build.machine;

import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.event.client.ClientOnlineEvent;
import com.zenith.event.server.ServerRestartingEvent;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.Redact;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.TaskRunner;
import plugin.kelvinlby.mapartist.build.control.ControlLock;
import plugin.kelvinlby.mapartist.build.control.ModuleGuard;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.TaskStore;
import plugin.kelvinlby.mapartist.build.io.TickClock;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.build.service.Need;
import plugin.kelvinlby.mapartist.build.service.ServiceLayer;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.EVENT_BUS;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The build state machine (build-state-machine.md §4-§7): one task, driven by {@link #tick()} on every
 * {@code ClientBotTick}. Owns the TaskRecord, persists it, resumes from task.json at startup and after reconnects.
 * While a task runs (not PAUSED) it submits an InputRequest every tick at Walker.INPUT_PRIORITY (I6) and keeps the
 * map deselected outside HOLD (I1).
 * <p>
 * The states live in {@link PreparePhase}, {@link BuildPhase}, {@link HoldStep}, {@link VerifyStep}, {@link EndPhase};
 * {@link Resume} is the §7 procedure run while PAUSED; {@link Invariants} checks I1-I3 and I6.
 * <p>
 * <b>Module enabled setting:</b> MapArtistModule calls {@link #setEnabled}. Disabling the module pauses a running task
 * ({@code PAUSED(manual)}: map deselected, walk cancelled, AntiAFK allowed); enabling it resumes it (§7 RESUME, from
 * the map bytes). The task, the control lock and the module settings stay in place while disabled. A task can be
 * started while the module is disabled; it waits PAUSED(manual) until enabled.
 * <p>
 * <b>Pauses:</b> {@code offline} resumes on the next {@code ClientOnlineEvent}; {@code manual} (module disabled) on
 * enable; {@code control released} on {@link #relockControl()}; {@code defect: ...} (finished pixels changed outside
 * a hold) only by toggling the module off and on; {@code server restarting...} rechecks after 5 minutes; every other
 * reason (supply, station, product chest full, errors) rechecks every 30 s by resuming, which retries the step.
 * <p>
 * <b>Endings:</b> FAILED and CANCELLED are terminal at once (a new task may be started), and the machine then runs the
 * RESTORE part (kit back, modules restored, control unlocked) while {@link #restorePending}. A new task started
 * before that finishes takes over the saved module settings and the lock. The {@code failed}/{@code cancelled} event
 * is sent when the restore is done.
 */
public final class BuildMachine implements TaskRunner {
	private static final long RECHECK_MS = 30_000, RESTART_RECHECK_MS = 5 * 60_000;
	/** Pause reason while the account is swapped: resumes once the swap is over and the (new) account is online. */
	public static final String ACCOUNT_SWAP = "account swap";

	private final TaskStore store;
	private TickClock clock;
	private boolean clockBroken;
	private final List<Consumer<TaskEvent>> listeners = new CopyOnWriteArrayList<>();
	private Run run;
	private boolean enabled;
	private String lastError;

	public BuildMachine() {
		TaskStore s = null;
		try {
			s = new TaskStore(TaskStore.FILE);
		} catch (RuntimeException e) {
			LOG.error("MapArtist: no task store, tasks will not survive a restart", e);
		}
		store = s;
		EVENT_BUS.subscribe(this,
			of(ClientDisconnectEvent.class, this::onDisconnect),
			of(ClientOnlineEvent.class, this::onOnline),
			of(ServerRestartingEvent.class, this::onServerRestarting));
	}

	// ------------------------------------------------------------------ TaskRunner

	/** Called on every ClientBotTick by MapArtistModule. */
	public synchronized void tick() {
		Run r = run;
		tickClock();
		if (r == null) return;
		r.ticks++;
		r.onlineTicks++;
		r.stageTicks++;
		TaskRecord rec = r.record;
		if (rec.state.terminal() && !restorePending(rec) && !r.cancelDeliver) return;
		countWalked(r);
		try {
			Invariants.selection(r);
		} catch (RuntimeException e) {
			error(r, "I1", e);
		}
		boolean working = true;
		try {
			State st = rec.state;
			if (st.terminal()) {
				EndPhase.ending(r);
			} else if (st == State.PAUSED) {
				working = r.resuming;
				tickPaused(r);
			} else {
				tickRunning(r);
			}
			Invariants.enforce(r);
		} catch (RuntimeException e) {
			error(r, rec.state.name(), e);
		}
		if (store != null && rec.state != State.PAUSED) {
			try {
				store.saveIfDue(rec);
			} catch (RuntimeException e) {
				logOnce("TaskStore.saveIfDue", e);
			}
		}
		if (working && Game.online()) {
			try {
				Game.standStill(this);
			} catch (RuntimeException e) {
				logOnce("stand still", e);
			}
		}
	}

	/** Adds the horizontal distance moved since the last tick to {@code counters.metersWalked}; jumps (teleport, respawn) are skipped. */
	private static void countWalked(Run r) {
		if (r.record.state.terminal() || r.onlineTicks < 5 || !Game.online()) {
			r.walkX = Double.NaN;
			return;
		}
		double x = BOT.getX(), z = BOT.getZ();
		if (!Double.isNaN(r.walkX)) {
			double d = Math.hypot(x - r.walkX, z - r.walkZ);
			if (d < 4) r.record.counters.metersWalked += d;
		}
		r.walkX = x;
		r.walkZ = z;
	}

	/** Plugin shutdown: write the task record one last time. */
	public synchronized void shutdown() {
		if (run != null) save(run);
	}

	/** Load task.json at plugin start; a stored non-terminal task resumes once online. */
	public synchronized void loadStored() {
		if (store == null) return;
		TaskRecord rec;
		try {
			rec = store.load();
		} catch (RuntimeException e) {
			LOG.error("MapArtist: could not load the stored task", e);
			return;
		}
		if (rec == null || rec.task == null) return;
		if (rec.task.settings == null) rec.task.settings = new BuildSettings();
		Run r = new Run(this, rec);
		run = r;
		LOG.info("MapArtist: stored task {} in state {}", rec.task.taskId, rec.state);
		if (rec.state.terminal()) {
			r.outcome = rec.state;
			r.outcomeReason = "restored after a restart";
			r.outcomeEmitted = !restorePending(rec);
			return;
		}
		if (rec.controlLocked) {
			try {
				ControlLock.lock(rec.task.taskId); // as early as possible: no login may take control
			} catch (RuntimeException e) {
				LOG.error("MapArtist: could not re-apply the control lock", e);
			}
		}
		if (rec.state == State.HANDOVER) {
			rec.state = State.PAUSED; // a restart mid-handover: what is left is given back by the next RESTORE
			rec.pausedReason = ACCOUNT_SWAP;
			rec.pausedItem = null;
		}
		if (rec.state != State.PAUSED || rec.pausedReason == null) {
			rec.state = State.PAUSED;
			rec.pausedReason = "offline";
			rec.pausedItem = null;
		}
		r.pausedAtMs = System.currentTimeMillis();
		save(r);
	}

	@Override
	public synchronized void start(BuildTask task) {
		if (task == null) throw new IllegalArgumentException("no task");
		if (task.taskId == null || task.taskId.isBlank()) throw new IllegalArgumentException("taskId missing");
		if (task.palette == null || task.platform == null || task.restockChests == null || task.chestSpots == null)
			throw new IllegalArgumentException("palette, platform and chest spots are required");
		task.blueprintBytes(); // IllegalArgumentException when malformed
		if (task.settings == null) task.settings = new BuildSettings();
		if (task.filler == null) throw new IllegalArgumentException("filler missing");
		Run old = run;
		if (old != null && !old.record.state.terminal())
			throw new IllegalStateException("task " + old.record.task.taskId + " is " + old.record.state);
		TaskRecord rec = new TaskRecord();
		rec.task = task;
		rec.state = State.VALIDATE;
		rec.counters.startedAtMs = System.currentTimeMillis();
		if (old != null) {
			old.abortActivity();
			old.abortService();
			old.stopServices();
			if (restorePending(old.record)) {
				// the old task's restore is not done: the new one takes over what it saved and the lock
				rec.savedModules = old.record.savedModules;
				rec.controlLocked = old.record.controlLocked;
				rec.originalItems = old.record.originalItems;
				rec.leverOn = old.record.leverOn;
				old.record.savedModules = null;
				old.record.controlLocked = false;
				finishOutcome(old);
			}
		}
		Run r = new Run(this, rec);
		run = r;
		if (!enabled) {
			rec.state = State.PAUSED;
			rec.pausedReason = "manual";
			r.pausedAtMs = System.currentTimeMillis();
		}
		LOG.info("MapArtist: task {} started", task.taskId);
		save(r);
	}

	@Override
	public synchronized void cancel() {
		Run r = run;
		if (r == null || r.record.state.terminal()) return;
		LOG.info("MapArtist: cancel requested for task {}", r.record.task.taskId);
		var f = r.handover;
		r.handover = null;
		EndPhase.beginCancel(r);
		if (f != null) f.complete(null);
	}

	@Override
	public synchronized java.util.concurrent.CompletableFuture<Void> handover() {
		Run r = run;
		var done = java.util.concurrent.CompletableFuture.<Void>completedFuture(null);
		if (r == null || r.record.state.terminal()) return done;
		TaskRecord rec = r.record;
		if (rec.state == State.HANDOVER && r.handover != null) return r.handover;
		boolean paused = rec.state == State.PAUSED;
		if (!enabled || !Game.online() || !restorePending(rec)) {
			// nothing to give back, or no ticks to do it with (module off) (offline: the account keeps what it carries; the next one restarts the map if needed)
			if (!paused) pause(r, ACCOUNT_SWAP, null);
			else {
				r.resuming = false;
				rec.pausedReason = ACCOUNT_SWAP;
				rec.pausedItem = null;
				save(r);
			}
			if (!Game.online() && rec.mapId != null) LOG.warn("MapArtist: account swap while offline: the map stays with the old account");
			return done;
		}
		LOG.info("MapArtist: handing task {} over for an account swap (was {})", rec.task.taskId, stateName(rec.state));
		if (rec.state == State.HOLD) HoldStep.abort(r);
		r.abortActivity();
		r.abortService();
		r.resuming = false;
		r.createMapUse = false;
		// before DUMP_INVENTORY ran, the blocks carried are the account's own: they go nowhere
		r.handoverBlocks = paused || rec.state.ordinal() > State.DUMP_INVENTORY.ordinal();
		r.handover = new java.util.concurrent.CompletableFuture<>();
		go(r, State.HANDOVER);
		return r.handover;
	}

	/** End of HANDOVER: the task waits PAUSED(account swap) for the next account; {@code problem} is reported when not null. */
	void handoverDone(Run r, String problem) {
		TaskRecord rec = r.record;
		if (problem != null) emit(r, "warning", "handover: " + problem, null);
		rec.loadIndex = 0;
		rec.holdRow = -1;
		// the next account dumps and records its own items at its PREPARE
		if (!restorePending(rec)) rec.originalItems = new java.util.ArrayList<>();
		r.clearTrip();
		r.restoreStage = 0;
		var f = r.handover;
		r.handover = null;
		rec.state = State.TO_LANE; // any running state: pause() records the pause from there
		pause(r, ACCOUNT_SWAP, null);
		if (f != null) f.complete(null);
	}

	@Override
	public synchronized void releaseControl() {
		Run r = run;
		if (r == null || !r.record.controlLocked) return;
		try {
			ControlLock.unlock();
		} catch (RuntimeException e) {
			LOG.error("MapArtist: unlock failed", e);
		}
		r.record.controlLocked = false;
		if (!r.record.state.terminal()) pause(r, "control released", null);
		else save(r);
	}

	/**
	 * The opposite of {@link #releaseControl()}: lock control again and resume a task paused by the release.
	 * Not on TaskRunner yet (contract change requested); no-op otherwise.
	 */
	public synchronized void relockControl() {
		Run r = run;
		if (r == null || r.record.state != State.PAUSED || !"control released".equals(r.record.pausedReason)) return;
		r.record.controlLocked = true;
		try {
			ControlLock.lock(r.record.task.taskId);
		} catch (RuntimeException e) {
			LOG.error("MapArtist: lock failed", e);
		}
		startResume(r);
	}

	/** The module's enabled state: off pauses the task (PAUSED manual), on resumes it. */
	public synchronized void setEnabled(boolean on) {
		enabled = on;
		Run r = run;
		if (r == null || r.record.state.terminal()) return;
		if (!on) {
			if (r.record.state != State.PAUSED) pause(r, "manual", null);
			else {
				r.resuming = false;
				r.record.pausedReason = "manual";
				r.record.pausedItem = null;
				save(r);
			}
		} else if (r.record.state == State.PAUSED) {
			startResume(r);
		}
	}

	@Override
	public synchronized TaskStatus status() {
		Run r = run;
		if (r == null) return null;
		TaskRecord rec = r.record;
		int trips = 0, verified = 0;
		if (r.hasPlanner()) {
			try {
				BuildPlanner p = r.planner();
				trips = p.trips().size();
				if (r.pixelsVerified < 0) {
					int n = 0;
					for (int t : rec.verifiedTrips) if (t >= 0 && t < trips) n += p.finalizedPixels(p.trips().get(t)).length;
					r.pixelsVerified = n;
				}
				verified = r.pixelsVerified;
			} catch (RuntimeException e) {
				logOnce("status", e);
			}
		}
		Paused paused = rec.state == State.PAUSED ? new Paused(Redact.text(rec.pausedReason), rec.pausedItem) : null;
		// status.task.trip is 1-based once the build loop started (protocol), 0 before
		int trip = trips > 0 && rec.state.ordinal() >= State.NEXT_TRIP.ordinal() ? Math.min(trips, rec.tripIndex + 1) : 0;
		return new TaskStatus(rec.task.taskId, stateName(rec.state), trip, trips, rec.loadIndex,
			r.loads == null ? 0 : r.loads.size(), rec.holdRow, verified, rec.defects.size(), rec.mapId, paused,
			Math.round(rec.counters.metersWalked));
	}

	@Override
	public synchronized InventoryStatus inventory() {
		if (!Game.online()) return null;
		try {
			InventoryStatus inv = Inventory.summary();
			Run r = run;
			if (inv == null || r == null || r.record.state.terminal()) return inv;
			Map<String, Integer> chests = r.chestStock.isEmpty() ? null : new java.util.TreeMap<>(r.chestStock);
			Map<String, Integer> needed = r.remainingDemand == null ? null : new java.util.TreeMap<>(r.remainingDemand);
			return inv.withTask(chests, needed);
		} catch (RuntimeException e) {
			return null;
		}
	}

	@Override
	public void addListener(Consumer<TaskEvent> listener) {
		listeners.add(listener);
	}

	/** {@code status.task.state}: the top-level name, or {@code PREPARE.<step>} / {@code BUILD.<step>}. */
	public static String stateName(State s) {
		int o = s.ordinal();
		if (o >= State.LOCK_CONTROL.ordinal() && o <= State.CREATE_MAP.ordinal()) return "PREPARE." + s.name();
		if (o >= State.NEXT_TRIP.ordinal() && o <= State.VERIFY.ordinal()) return "BUILD." + s.name();
		return s.name();
	}

	/** RESTORE still has work: module settings saved or the control lock on. */
	public static boolean restorePending(TaskRecord rec) {
		return rec.savedModules != null || rec.controlLocked;
	}

	// ------------------------------------------------------------------ per tick

	private void tickRunning(Run r) {
		if (r.onlineTicks < 5) return; // just joined: let the inventory and position settle
		plugin.kelvinlby.mapartist.build.io.Drops.scan();
		r.record.drops = plugin.kelvinlby.mapartist.build.io.Drops.export(); // saved with the record (every 5 s)
		State st = r.record.state;
		if (servicesActive(st)) {
			ServiceLayer services = r.services();
			services.observe();
			if (r.service != null) {
				tickService(r);
				return;
			}
			if (services.emergency() && (st == State.HOLD || r.atSafePoint()) && !(st == State.CREATE_MAP && r.createMapUse)) {
				Need need = services.due(ServiceLayer.At.ANY);
				if (need != null) {
					interrupt(r, need);
					return;
				}
			}
		}
		dispatch(r);
	}

	private static void dispatch(Run r) {
		switch (r.record.state) {
			case VALIDATE, LOCK_CONTROL, GUARD_MODULES, DUMP_INVENTORY, EQUIP, SURVEY, FETCH_MAP, PLAN, CREATE_MAP -> PreparePhase.tick(r);
			case NEXT_TRIP, SERVICE_STOP, RESTOCK, TO_BAND, EDIT, COLLECT, AUDIT, TO_LANE -> BuildPhase.tick(r);
			case HOLD -> HoldStep.tick(r);
			case VERIFY -> VerifyStep.tick(r);
			case FINAL_VERIFY, LOCK_MAP, RENAME, DELIVER, CLEANUP, RESTORE -> EndPhase.tick(r);
			case HANDOVER -> Handover.tick(r);
			default -> { }
		}
	}

	private static boolean servicesActive(State st) {
		return st.ordinal() >= State.FETCH_MAP.ordinal() && st.ordinal() <= State.CLEANUP.ordinal();
	}

	/** An EMERGENCY need: stop the step (deselecting first in HOLD) and handle it; then go back to a re-entry state. */
	void interrupt(Run r, Need need) {
		State st = r.record.state;
		LOG.info("MapArtist: {} interrupts {}", need, st);
		if (st == State.HOLD) HoldStep.abort(r);
		r.abortActivity();
		r.serviceReentry = reentry(st);
		r.service = r.services().handle(need);
		tickService(r);
	}

	/** Where to go back to after an interrupt in a state. */
	static State reentry(State st) {
		return switch (st) {
			case HOLD -> State.TO_LANE;
			case EDIT, COLLECT -> State.TO_BAND;
			default -> st;
		};
	}

	private void tickService(Run r) {
		var a = r.service;
		var s = a.tick();
		if (s == plugin.kelvinlby.mapartist.build.Activity.Status.RUNNING) return;
		r.service = null;
		if (s == plugin.kelvinlby.mapartist.build.Activity.Status.FAILED) {
			if (a.missingItem() != null) pause(r, "supply: " + a.missingItem(), a.missingItem());
			else pause(r, a.failure() == null ? "service failed" : a.failure(), null);
			return;
		}
		State back = r.serviceReentry == null ? r.record.state : r.serviceReentry;
		r.serviceReentry = null;
		go(r, back);
	}

	private void tickPaused(Run r) {
		if (r.resuming) {
			Resume.tick(r);
			return;
		}
		String reason = r.record.pausedReason == null ? "" : r.record.pausedReason;
		if (reason.equals("manual") || reason.equals("control released") || reason.startsWith("defect")) return;
		if (reason.equals("offline")) {
			startResume(r);
			return;
		}
		if (reason.equals(ACCOUNT_SWAP)) {
			var swap = MapArtistPlugin.ACCOUNTS;
			if ((swap == null || !swap.swapping()) && Game.online()) startResume(r);
			return;
		}
		long wait = reason.startsWith("server restarting") ? RESTART_RECHECK_MS : RECHECK_MS;
		if (System.currentTimeMillis() - r.pausedAtMs >= wait) startResume(r);
	}

	private void startResume(Run r) {
		if (!enabled) {
			r.record.pausedReason = "manual";
			return;
		}
		r.resuming = true;
		r.resumeStage = 0;
		r.resumeTicks = 0;
		LOG.info("MapArtist: resuming task {} (was paused: {})", r.record.task.taskId, r.record.pausedReason);
	}

	/** Called by {@link Resume} when it knows where to go on. */
	void resumed(Run r, State target) {
		r.resuming = false;
		String was = r.record.pausedReason;
		r.record.pausedReason = null;
		r.record.pausedItem = null;
		try {
			if (r.record.savedModules != null) ModuleGuard.antiAfk(false);
		} catch (RuntimeException e) {
			logOnce("antiAfk", e);
		}
		emit(r, "resumed", was, Map.of("state", stateName(target)));
		go(r, target);
	}

	// ------------------------------------------------------------------ transitions

	void go(Run r, State state) {
		r.abortActivity();
		State from = r.record.state;
		r.record.state = state;
		if (state != State.PAUSED) {
			r.record.pausedReason = null;
			r.record.pausedItem = null;
		}
		r.stage = 0;
		r.stageTicks = 0;
		r.createMapUse = false;
		if (from != state) LOG.info("MapArtist: {} -> {}", stateName(from), stateName(state));
		save(r);
	}

	void pause(Run r, String reason, String item) {
		if (r.record.state == State.HANDOVER && r.handover != null) {
			handoverDone(r, reason); // a step of the handover failed: the swap goes on
			return;
		}
		if (r.record.state.terminal()) {
			LOG.warn("MapArtist: pause '{}' ignored in {}", reason, r.record.state);
			return;
		}
		r.abortActivity();
		r.abortService();
		r.resuming = false;
		r.createMapUse = false;
		boolean offline = "offline".equals(reason);
		if (!offline) {
			try {
				Game.deselectMap(this);
				MapArtistPlugin.WALKER.cancel();
			} catch (RuntimeException e) {
				logOnce("pause", e);
			}
		}
		r.record.state = State.PAUSED;
		r.record.pausedReason = reason;
		r.record.pausedItem = item;
		r.stage = 0;
		r.stageTicks = 0;
		r.pausedAtMs = System.currentTimeMillis();
		LOG.info("MapArtist: PAUSED ({})", reason);
		save(r);
		emit(r, "paused", reason, item == null ? null : Map.of("item", item));
		if (item != null) emit(r, "supply", reason, Map.of(item, 64));
		if (!offline && r.record.savedModules != null) {
			try {
				ModuleGuard.antiAfk(true); // paused and idle: keep the AFK kick away
			} catch (RuntimeException e) {
				logOnce("antiAfk", e);
			}
		}
	}

	void fail(Run r, String reason) {
		if (r.record.state.terminal()) return;
		r.abortActivity();
		r.abortService();
		try {
			Game.deselectMap(this);
		} catch (RuntimeException e) {
			logOnce("fail", e);
		}
		r.outcome = State.FAILED;
		r.outcomeReason = reason;
		r.record.state = State.FAILED;
		r.record.pausedReason = null;
		r.record.pausedItem = null;
		r.restoreStage = 0;
		LOG.warn("MapArtist: task {} FAILED: {}", r.record.task.taskId, reason);
		save(r);
		if (!restorePending(r.record)) finishOutcome(r);
	}

	/** Sends done / failed / cancelled once the task has ended and RESTORE is done. */
	void finishOutcome(Run r) {
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.keep = null; // no band to keep once the task is over
		plugin.kelvinlby.mapartist.interact.BlockPlacer.onPlace = null;
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.noPlace = null;
		plugin.kelvinlby.mapartist.navigate.Walker.onMine = null;
		plugin.kelvinlby.mapartist.build.io.Containers.mender(null);
		if (r.outcomeEmitted) return;
		r.outcomeEmitted = true;
		r.stopServices();
		Map<String, Object> detail = new java.util.LinkedHashMap<>();
		if (r.record.productMapId != null) detail.put("productMapId", r.record.productMapId);
		if (r.record.mapId != null) detail.put("mapId", r.record.mapId);
		detail.put("defects", List.copyOf(r.record.defects));
		emit(r, r.outcome.name().toLowerCase(java.util.Locale.ROOT), r.outcomeReason, detail);
	}

	void save(Run r) {
		if (store == null) return;
		try {
			store.save(r.record);
		} catch (RuntimeException e) {
			logOnce("TaskStore.save", e);
		}
	}

	void emit(Run r, String kind, String reason, Object detail) {
		// the log keeps the whole text; the API gets it without positions
		LOG.info("MapArtist: event {} {} {}", kind, reason, detail == null ? "" : detail);
		TaskEvent ev = new TaskEvent(r.record.task.taskId, kind, Redact.text(reason), Redact.detail(detail));
		for (Consumer<TaskEvent> l : listeners) {
			try {
				l.accept(ev);
			} catch (RuntimeException e) {
				LOG.warn("MapArtist: task event listener failed", e);
			}
		}
	}

	/** An exception from a part: never kills the tick. Logged, then the task pauses with the reason (rechecked every 30 s). */
	private void error(Run r, String where, RuntimeException e) {
		String msg = where + ": " + e;
		if (!msg.equals(lastError)) LOG.error("MapArtist: error in {}", where, e);
		lastError = msg;
		if (r.record.state.terminal()) return;
		if (r.record.state == State.PAUSED) {
			r.resuming = false;
			r.pausedAtMs = System.currentTimeMillis();
			r.record.pausedReason = "error: " + e.getMessage();
			return;
		}
		if (r.record.state == State.HOLD) HoldStep.abort(r);
		pause(r, "error: " + e.getMessage(), null);
	}

	private void logOnce(String where, RuntimeException e) {
		String msg = where + ": " + e;
		if (!msg.equals(lastError)) LOG.warn("MapArtist: {} failed", where, e);
		lastError = msg;
	}

	// ------------------------------------------------------------------ clock, store

	TaskStore store() {
		return store;
	}

	/** The tick clock, or null when it cannot be made (holds then count client ticks). */
	TickClock clock() {
		if (clock == null && !clockBroken) {
			try {
				clock = new TickClock();
			} catch (RuntimeException e) {
				clockBroken = true;
				LOG.warn("MapArtist: no TickClock, holds count client ticks", e);
			}
		}
		return clock;
	}

	private void tickClock() {
		TickClock c = clock();
		if (c == null) return;
		try {
			c.tick();
		} catch (RuntimeException e) {
			logOnce("TickClock.tick", e);
		}
	}

	/** Estimated server game time, or NaN without a clock. */
	double serverTime() {
		TickClock c = clock();
		if (c == null) return Double.NaN;
		try {
			return c.serverTime();
		} catch (RuntimeException e) {
			logOnce("TickClock.serverTime", e);
			return Double.NaN;
		}
	}

	// ------------------------------------------------------------------ events

	private synchronized void onDisconnect(ClientDisconnectEvent event) {
		Run r = run;
		if (r == null) return;
		r.onlineTicks = 0;
		r.record.finalVerifiedThisSession = false;
		if (clock != null) {
			try {
				clock.reset();
			} catch (RuntimeException e) {
				logOnce("TickClock.reset", e);
			}
		}
		if (r.record.state.terminal()) {
			r.abortActivity();
			return;
		}
		if (r.record.state == State.HANDOVER) {
			handoverDone(r, "disconnected before the task was given back");
			return;
		}
		if (r.record.state != State.PAUSED) {
			pause(r, "offline", null);
		} else {
			r.abortActivity();
			r.abortService();
			if (r.resuming) {
				r.resuming = false;
				r.record.pausedReason = enabled ? "offline" : "manual";
				save(r);
			}
		}
	}

	private synchronized void onOnline(ClientOnlineEvent event) {
		Run r = run;
		if (r == null) return;
		r.onlineTicks = 0;
		if (r.record.state.terminal() && !restorePending(r.record)) return;
		try {
			Game.deselectMap(this); // I1: the server restored the slot selected at logout
		} catch (RuntimeException e) {
			logOnce("deselect on join", e);
		}
		if (r.record.state == State.PAUSED && !enabled) r.record.pausedReason = "manual";
	}

	private synchronized void onServerRestarting(ServerRestartingEvent event) {
		Run r = run;
		if (r == null || r.record.state.terminal()) return;
		if (r.record.state == State.HOLD) HoldStep.abort(r);
		try {
			Game.deselectMap(this);
		} catch (RuntimeException e) {
			logOnce("deselect on restart warning", e);
		}
		// the service layer raises an EMERGENCY need for it and waits in place; the map is already deselected
	}

	/** For the phases: the trip at an index. */
	static Trip trip(Run r, int index) {
		List<Trip> trips = r.planner().trips();
		return index >= 0 && index < trips.size() ? trips.get(index) : null;
	}
}
