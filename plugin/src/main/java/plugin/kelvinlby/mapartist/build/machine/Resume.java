package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.build.Activity.Status;
import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.control.ControlLock;
import plugin.kelvinlby.mapartist.build.control.ModuleGuard;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.build.service.Need;
import plugin.kelvinlby.mapartist.build.service.ServiceLayer;

import java.util.HashSet;
import java.util.List;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * RESUME (build-state-machine.md §7), run while the task is PAUSED and its cause has cleared (online again, supply
 * recheck, module enabled, ZenithProxy restart):
 * <ol>
 *   <li>wait until online, in the overworld, alive; re-apply the control lock and the task's module settings;</li>
 *   <li>pick the phase from the facts: not locked yet -> VALIDATE, no map yet -> PREPARE (idempotent), a locked map
 *       -> RENAME / DELIVER (or FINAL_VERIFY when the unlocked map is back after a rollback);</li>
 *   <li>the map must be in the inventory (after a death the service layer recovers it, else map lost) and in hotbar 8;</li>
 *   <li>progress comes from the map bytes: wait for the full map, resume at the first trip with a wrong pixel,
 *       recorded defects excluded. The same trip with its loads done holds all its rows again; otherwise its loads
 *       start from 0, recomputed from the world.</li>
 * </ol>
 */
final class Resume {
	private static final int SETTLE_TICKS = 20, MAP_DATA_TIMEOUT = 600, RECOVER_TIMEOUT = 6 * 60 * 20;

	private Resume() {}

	static void tick(Run r) {
		TaskRecord rec = r.record;
		r.resumeTicks++;
		switch (r.resumeStage) {
			case 0 -> {
				if (r.onlineTicks < SETTLE_TICKS || !Game.online() || !Game.overworld() || !Game.alive()) return;
				if (rec.controlLocked) ControlLock.lock(rec.task.taskId);
				if (rec.savedModules != null) rec.savedModules = ModuleGuard.apply(rec.savedModules);
				r.clearTrip();
				r.verifyRounds = 0;
				r.mapMissingTicks = 0;
				r.resumeStage = 1;
				r.resumeTicks = 0;
			}
			case 1 -> decide(r);
			case 2 -> recover(r);
			case 3 -> arrange(r);
			default -> fromMap(r);
		}
	}

	private static void decide(Run r) {
		TaskRecord rec = r.record;
		if (!rec.controlLocked && rec.savedModules == null) {
			done(r, State.VALIDATE);
			return;
		}
		if (rec.savedModules == null) {
			done(r, State.GUARD_MODULES);
			return;
		}
		if (rec.mapId == null) {
			done(r, State.EQUIP); // DUMP_INVENTORY ran; EQUIP .. CREATE_MAP check before acting
			return;
		}
		r.planner();
		if (rec.productMapId != null) {
			if (MapView.slotsWith(rec.productMapId).length > 0) done(r, rec.renameDone ? State.DELIVER : State.RENAME);
			else if (MapView.slotsWith(rec.mapId).length > 0) {
				rec.productMapId = null; // the lock was rolled back
				done(r, State.FINAL_VERIFY);
			} else done(r, State.CLEANUP);
			return;
		}
		int[] slots = MapView.slotsWith(rec.mapId);
		if (slots.length == 0 && rec.mapHandedOver) {
			done(r, State.DUMP_INVENTORY); // an account swap left the map in the product chest: PREPARE fetches it
			return;
		}
		if (slots.length == 0) {
			if (rec.deathPos != null) {
				r.resumeStage = 2;
				r.resumeTicks = 0;
			} else {
				Invariants.mapLost(r);
			}
			return;
		}
		r.resumeStage = slots.length == 1 && slots[0] == Inventory.MAP ? 4 : 3;
		r.resumeTicks = 0;
	}

	/** After a death: let the service layer recover the drops (map first). */
	private static void recover(Run r) {
		TaskRecord rec = r.record;
		if (MapView.slotsWith(rec.mapId).length > 0 && r.service == null) {
			r.resumeStage = 1;
			return;
		}
		if (r.resumeTicks > RECOVER_TIMEOUT || (rec.deathPos == null && r.service == null)) {
			r.abortService();
			Invariants.mapLost(r);
			return;
		}
		ServiceLayer services = r.services();
		services.observe();
		if (r.service == null) {
			Need need = services.due(ServiceLayer.At.ANY);
			if (need == null) return;
			r.service = services.handle(need);
		}
		Status s = r.service.tick();
		if (s == Status.RUNNING) return;
		var a = r.service;
		r.service = null;
		if (s == Status.FAILED) LOG.warn("MapArtist: recovery step failed: {}", a.failure());
	}

	private static void arrange(Run r) {
		Status s = r.drive("resume-arrange", Containers::arrange);
		if (s == Status.RUNNING) return;
		int[] slots = MapView.slotsWith(r.record.mapId);
		if (slots.length != 1 || slots[0] != Inventory.MAP) r.warn("map not in hotbar 8 after arranging", null);
		r.resumeStage = 4;
		r.resumeTicks = 0;
	}

	private static void fromMap(Run r) {
		TaskRecord rec = r.record;
		if (!MapView.complete(rec.mapId)) {
			if (r.resumeTicks > MAP_DATA_TIMEOUT) {
				r.resuming = false;
				r.pausedAtMs = System.currentTimeMillis();
				rec.pausedReason = "no map data after resume";
			}
			return;
		}
		byte[] map = MapView.colors(rec.mapId);
		if (map == null) return;
		BuildPlanner planner = r.planner();
		List<Trip> trips = planner.trips();
		int t = planner.firstMismatchTrip(map, new HashSet<>(rec.defects));
		rec.verifiedTrips.removeIf(v -> v >= t);
		r.pixelsVerified = -1;
		if (t >= trips.size()) {
			if (rec.task.settings.cleanup == BuildSettings.Cleanup.RECOVER && rec.tripIndex <= trips.size()) {
				// every trip held, the recovery pass not finished: run it (again; it reads what still stands)
				rec.tripIndex = trips.size();
				rec.holdRow = -1;
				done(r, State.NEXT_TRIP);
				return;
			}
			done(r, State.FINAL_VERIFY);
			return;
		}
		if (t != rec.tripIndex) LOG.info("MapArtist: map bytes say trip {} (task.json said {})", t, rec.tripIndex);
		if (t == rec.tripIndex && rec.holdRow >= 0) {
			rec.holdRow = trips.get(t).firstRow(); // loads were done: hold every row again
		} else {
			rec.tripIndex = t;
			rec.holdRow = -1;
		}
		rec.loadIndex = 0;
		done(r, State.NEXT_TRIP);
	}

	private static void done(Run r, State target) {
		if (r.record.pausedItem != null && target.ordinal() > State.SURVEY.ordinal() && target.ordinal() < State.RESTORE.ordinal()) {
			// a supply pause: the operator may have put the item into any restock chest, so read them all again first
			r.record.afterSurvey = target;
			target = State.SURVEY;
		}
		r.machine.resumed(r, target);
	}
}
