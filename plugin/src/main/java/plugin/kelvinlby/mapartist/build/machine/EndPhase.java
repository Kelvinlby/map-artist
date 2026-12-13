package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity;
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
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.HashSet;
import java.util.Map;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * FINAL_VERIFY, LOCK_MAP, DELIVER, CLEANUP, RESTORE (build-state-machine.md §4.1), the cancel (§6.2) and the RESTORE
 * part of FAILED / CANCELLED.
 */
final class EndPhase {
	private static final int DATA_TIMEOUT = 600;

	private EndPhase() {}

	static void tick(Run r) {
		switch (r.record.state) {
			case FINAL_VERIFY -> finalVerify(r);
			case LOCK_MAP -> lockMap(r);
			case DELIVER -> deliver(r);
			case CLEANUP -> {
				// RECOVER ran as BUILD's recovery pass, before FINAL_VERIFY (BuildPhase.startRecovery): nothing is left here
				r.restoreStage = 0;
				r.go(State.RESTORE);
			}
			case RESTORE -> {
				if (restore(r)) {
					r.outcome = State.DONE;
					r.go(State.DONE);
					r.machine.finishOutcome(r);
				}
			}
			default -> { }
		}
	}

	private static void finalVerify(Run r) {
		TaskRecord rec = r.record;
		if (rec.mapId == null) {
			r.go(State.FETCH_MAP);
			return;
		}
		if (!MapView.complete(rec.mapId)) {
			if (r.stageTicks > DATA_TIMEOUT) r.pause("no complete map data at FINAL_VERIFY", null);
			return;
		}
		byte[] map = MapView.colors(rec.mapId);
		if (map == null) return;
		BuildPlanner planner = r.planner();
		int t = planner.firstMismatchTrip(map, new HashSet<>(rec.defects));
		if (t < planner.trips().size()) {
			// e.g. a crash rollback undid finished trips: build again from the first wrong one
			LOG.warn("MapArtist: FINAL_VERIFY found wrong pixels in trip {}; building from there", t);
			rec.tripIndex = t;
			rec.loadIndex = 0;
			rec.holdRow = -1;
			rec.verifiedTrips.removeIf(v -> v >= t);
			r.pixelsVerified = -1;
			r.clearTrip();
			r.go(State.NEXT_TRIP);
			return;
		}
		if (!rec.defects.isEmpty() && rec.task.settings.onDefect == BuildSettings.OnDefect.FAIL) {
			r.fail(rec.defects.size() + " defects");
			return;
		}
		rec.finalVerifiedThisSession = true;
		r.go(State.LOCK_MAP);
	}

	private static void lockMap(Run r) {
		TaskRecord rec = r.record;
		if (!rec.finalVerifiedThisSession) {
			// a disconnect since FINAL_VERIFY: a rollback may have undone trips, never lock an unchecked map
			r.go(State.FINAL_VERIFY);
			return;
		}
		if (r.stage == 0) {
			if (Inventory.count(PreparePhase.GLASS_PANE) > 0) {
				r.stage = 1;
				return;
			}
			BlockPos chest = rec.task.restockChests.get(PreparePhase.GLASS_PANE);
			if (chest == null) {
				r.pause("supply: " + PreparePhase.GLASS_PANE, PreparePhase.GLASS_PANE);
				return;
			}
			Status s = r.drive("pane", () -> Containers.withdraw(chest, Map.of(PreparePhase.GLASS_PANE, 1)));
			if (s == Status.DONE) {
				if (Inventory.count(PreparePhase.GLASS_PANE) > 0) r.stage = 1;
				else r.pause("supply: " + PreparePhase.GLASS_PANE, PreparePhase.GLASS_PANE);
			} else if (s == Status.FAILED) {
				r.pause("supply: " + PreparePhase.GLASS_PANE, PreparePhase.GLASS_PANE);
			}
			return;
		}
		Status s = r.drive("lock", () -> Containers.lockMap(rec.task.cartographyTable, Inventory.MAP));
		if (s == Status.DONE) {
			Integer id = r.finished instanceof Containers.MapLock lock ? lock.lockedMapId() : null;
			if (id == null) id = MapView.mapIdIn(Inventory.MAP);
			if (id == null || id.equals(rec.mapId)) {
				r.pause("station: cartography table (no locked map came out)", null);
				return;
			}
			rec.productMapId = id;
			LOG.info("MapArtist: map {} locked as {}", rec.mapId, id);
			r.go(State.DELIVER);
		} else if (s == Status.FAILED) {
			Activity a = r.finished;
			if (a.missingItem() != null) r.pause("supply: " + a.missingItem(), a.missingItem());
			else r.pause("station: cartography table (" + a.failure() + ")", null);
		}
	}

	private static void deliver(Run r) {
		TaskRecord rec = r.record;
		if (rec.productMapId == null) {
			r.go(State.FINAL_VERIFY);
			return;
		}
		if (r.activity() == null) {
			int[] slots = MapView.slotsWith(rec.productMapId);
			if (slots.length == 0) {
				if (rec.mapId != null && MapView.slotsWith(rec.mapId).length > 0) {
					// the lock was undone (rollback): the map may be older too
					rec.productMapId = null;
					r.go(State.FINAL_VERIFY);
				} else {
					r.go(State.CLEANUP); // delivered
				}
				return;
			}
		}
		Status s = r.drive("deliver", () -> Containers.put(rec.task.productChest, MapView.slotsWith(rec.productMapId)[0]));
		if (s == Status.DONE) {
			if (MapView.slotsWith(rec.productMapId).length == 0) r.go(State.CLEANUP);
			else r.pause("product chest full", null);
		} else if (s == Status.FAILED) {
			r.pause("product chest full (" + r.finished.failure() + ")", null);
		}
	}

	// ------------------------------------------------------------------ RESTORE

	/**
	 * RESTORE: kit back (ServiceLayer.returnKit), module settings restored, control unlocked, in that order. Each part
	 * is tried once; a failing kit return is reported and skipped so that control is always given back. True when done.
	 */
	static boolean restore(Run r) {
		TaskRecord rec = r.record;
		if (r.restoreStage == 0) {
			if (rec.savedModules == null && !rec.controlLocked) return true;
			Status s;
			try {
				s = r.drive("return-kit", () -> r.services().returnKit());
			} catch (RuntimeException e) {
				LOG.error("MapArtist: returning the kit failed", e);
				s = Status.FAILED;
			}
			if (s == Status.RUNNING) return false;
			if (s == Status.FAILED) r.warn("could not return the kit: " + (r.finished == null ? "error" : r.finished.failure()), null);
			r.restoreStage = 1;
		}
		if (r.restoreStage == 1) {
			try {
				if (rec.savedModules != null) ModuleGuard.restore(rec.savedModules);
			} catch (RuntimeException e) {
				LOG.error("MapArtist: restoring module settings failed", e);
			}
			rec.savedModules = null;
			r.save();
			r.restoreStage = 2;
		}
		try {
			if (rec.controlLocked) ControlLock.unlock();
		} catch (RuntimeException e) {
			LOG.error("MapArtist: unlocking control failed", e);
		}
		rec.controlLocked = false;
		r.save();
		return true;
	}

	/** Ending of a FAILED or CANCELLED task: the cancel's delivery of the unlocked map, then RESTORE, then the event. */
	static void ending(Run r) {
		if (r.onlineTicks < 5) return;
		if (r.cancelDeliver) {
			TaskRecord rec = r.record;
			Integer id = rec.productMapId != null && MapView.slotsWith(rec.productMapId).length > 0 ? rec.productMapId : rec.mapId;
			int[] slots = id == null ? new int[0] : MapView.slotsWith(id);
			if (slots.length == 0) {
				r.cancelDeliver = false;
			} else {
				int slot = slots[0];
				Status s = r.drive("cancel-deliver", () -> Containers.put(rec.task.productChest, slot));
				if (s == Status.RUNNING) return;
				if (s == Status.FAILED) r.warn("could not deliver the map on cancel: " + r.finished.failure(), null);
				r.cancelDeliver = false;
			}
		}
		if (restore(r)) r.machine.finishOutcome(r);
	}

	/** §6.2 Cancel: deselect, stop, CANCELLED; the unlocked map goes to the product chest if settings.deliverOnCancel. */
	static void beginCancel(Run r) {
		TaskRecord rec = r.record;
		r.abortActivity();
		r.abortService();
		r.resuming = false;
		try {
			Game.deselectMap(r.machine);
			MapArtistPlugin.WALKER.cancel();
		} catch (RuntimeException e) {
			LOG.warn("MapArtist: cancel cleanup failed", e);
		}
		r.outcome = State.CANCELLED;
		r.outcomeReason = "cancelled";
		r.cancelDeliver = rec.task.settings.deliverOnCancel && rec.mapId != null && rec.controlLocked;
		r.restoreStage = 0;
		rec.state = State.CANCELLED;
		rec.pausedReason = null;
		rec.pausedItem = null;
		r.save();
		if (!BuildMachine.restorePending(rec) && !r.cancelDeliver) r.machine.finishOutcome(r);
	}
}
