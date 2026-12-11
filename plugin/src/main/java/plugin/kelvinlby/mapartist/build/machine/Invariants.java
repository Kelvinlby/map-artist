package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.control.ControlLock;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.MapView;

import java.util.Map;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The invariants the machine checks every tick (build-state-machine.md §3). I6 (stand still) is submitted by
 * {@link BuildMachine#tick()} itself, after everything else had its chance to submit a walk or a click.
 */
final class Invariants {
	/** Ticks the map may be out of the inventory (a click in flight) before it counts as lost. */
	private static final int MAP_MISSING_TICKS = 100;

	private Invariants() {}

	/**
	 * I1: hotbar 8 is selected only in HOLD on the planned block (and for the one use in CREATE_MAP). Anywhere else it
	 * is undone the same tick. Runs in PAUSED and while restoring too.
	 */
	static void selection(Run r) {
		if (Game.selected() != 8) return;
		State st = r.record.state;
		if (st == State.HOLD && HoldStep.mapAllowed(r)) return;
		if (st == State.CREATE_MAP && r.createMapUse) return;
		if (r.record.productMapId != null && st.ordinal() >= State.DELIVER.ordinal()) return; // a locked map never changes
		Game.deselectMap(r.machine);
		if (r.ticks % 20 == 0) LOG.warn("MapArtist: hotbar 8 selected outside HOLD in {}; deselecting", st);
	}

	/** I3 (control lock) and I2 (the map in hotbar 8, nowhere else). */
	static void enforce(Run r) {
		TaskRecord rec = r.record;
		if (rec.controlLocked) ControlLock.enforce();
		if (rec.mapId == null || rec.productMapId != null || r.resuming || r.service != null) return;
		State st = rec.state;
		boolean build = st.ordinal() >= State.NEXT_TRIP.ordinal() && st.ordinal() <= State.FINAL_VERIFY.ordinal();
		if (!build || !(st == State.HOLD || r.atSafePoint())) return;
		int[] slots = MapView.slotsWith(rec.mapId);
		if (slots.length == 1 && slots[0] == Inventory.MAP) {
			r.mapMissingTicks = 0;
			return;
		}
		if (slots.length == 0) {
			if (rec.deathPos != null) return; // the service layer is recovering the drops, map first
			if (++r.mapMissingTicks > MAP_MISSING_TICKS) mapLost(r);
			return;
		}
		r.mapMissingTicks = 0;
		if (slots.length > 1 && r.ticks % 200 == 0)
			r.warn("more than one item with the map id in the inventory", Map.of("slots", slots));
		// moved (AutoEat, a click) or copied: put it back in hotbar 8 before anything else, then carry on
		LOG.info("MapArtist: map not (only) in hotbar 8, arranging");
		if (st == State.HOLD) HoldStep.abort(r);
		r.abortActivity();
		r.serviceReentry = BuildMachine.reentry(st);
		r.service = Containers.arrange();
	}

	/** §6.2 map lost: per settings.onMapLost, start again with a new map (RESTART) or fail. */
	static void mapLost(Run r) {
		TaskRecord rec = r.record;
		LOG.warn("MapArtist: map {} lost", rec.mapId);
		if (rec.task.settings.onMapLost == BuildSettings.OnMapLost.FAIL) {
			r.fail("map lost");
			return;
		}
		r.warn("map lost: starting again with a new map", Map.of("mapId", rec.mapId));
		rec.mapId = null;
		rec.verifiedTrips.clear();
		rec.defects.clear();
		rec.tripIndex = 0;
		rec.loadIndex = 0;
		rec.holdRow = -1;
		r.mapMissingTicks = 0;
		r.pixelsVerified = -1;
		r.clearTrip();
		r.resuming = false;
		r.go(State.FETCH_MAP);
	}
}
