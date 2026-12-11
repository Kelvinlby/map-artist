package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;
import plugin.kelvinlby.mapartist.build.plan.ColumnReq;
import plugin.kelvinlby.mapartist.build.plan.Load;
import plugin.kelvinlby.mapartist.build.plan.MapGeometry;
import plugin.kelvinlby.mapartist.build.plan.Trip;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * VERIFY (build-state-machine.md §5.6): 10 ticks after the last row, compare the map with the blueprint on every pixel
 * the trip finalized. All match: next trip. Round 1 of mismatches: hold the trip again. Rounds 2-3: fix the band
 * columns involved (each pixel's column and the one north of it) as a load, then hold again. After that: defects.
 * Earlier trips' pixels are compared too; a change there cannot be repaired (I1/I2 violation): defect event and a
 * pause until someone looks (toggle the module to go on).
 */
final class VerifyStep {
	private static final int SETTLE_TICKS = 10, DATA_TIMEOUT = 400, MAX_ROUNDS = 3;

	private VerifyStep() {}

	static void tick(Run r) {
		TaskRecord rec = r.record;
		if (r.stageTicks < SETTLE_TICKS) return;
		byte[] map = rec.mapId == null ? null : MapView.colors(rec.mapId);
		if (map == null) {
			if (r.stageTicks > DATA_TIMEOUT) r.pause("no map data at VERIFY", null);
			return;
		}
		BuildPlanner planner = r.planner();
		Trip trip = r.trip();
		if (trip == null) {
			r.go(State.NEXT_TRIP);
			return;
		}
		Set<Integer> defects = new HashSet<>(rec.defects);

		// earlier trips: their pixels are out of reach of every standing row of this trip
		List<Integer> changed = new ArrayList<>();
		for (int t : rec.verifiedTrips) {
			if (t >= trip.index()) continue;
			for (int i : planner.mismatches(planner.trips().get(t), map)) if (!defects.contains(i)) changed.add(i);
		}
		if (!changed.isEmpty()) {
			rec.defects.addAll(changed);
			r.pixelsVerified = -1;
			r.save();
			r.emit("defect", "finished pixels changed outside a hold (map held elsewhere, or another copy)", pixels(changed));
			if (rec.task.settings.onDefect == BuildSettings.OnDefect.FAIL) r.fail("finished pixels changed");
			else r.pause("defect: finished pixels changed outside a hold", null);
			return;
		}

		List<Integer> bad = new ArrayList<>();
		for (int i : planner.mismatches(trip, map)) if (!defects.contains(i)) bad.add(i);
		if (bad.isEmpty()) {
			tripVerified(r, trip);
			return;
		}
		int round = ++r.verifyRounds;
		if (round == 1) {
			// the band passed AUDIT: assume the hold was short or missed a setback, and hold again
			rec.counters.reHolds++;
			rec.holdRow = trip.firstRow();
			r.go(State.TO_LANE);
			return;
		}
		if (round <= MAX_ROUNDS) {
			Load fix = fixLoad(r, trip, bad);
			if (fix != null) {
				r.load = fix;
				r.loadStocked = false;
				r.pending = null;
				r.audit = null;
				r.auditRounds = 0;
				r.editFailures = 0;
				r.fixing = true;
				rec.holdRow = -1;
				r.go(State.SERVICE_STOP);
			} else {
				rec.holdRow = trip.firstRow();
				r.go(State.TO_LANE);
			}
			return;
		}
		rec.defects.addAll(bad);
		r.emit("defect", "pixels still wrong after " + MAX_ROUNDS + " rounds", pixels(bad));
		if (rec.task.settings.onDefect == BuildSettings.OnDefect.FAIL) {
			r.fail("defects in trip " + trip.index());
			return;
		}
		tripVerified(r, trip);
	}

	private static void tripVerified(Run r, Trip trip) {
		TaskRecord rec = r.record;
		if (!rec.verifiedTrips.contains(trip.index())) rec.verifiedTrips.add(trip.index());
		rec.tripIndex = trip.index() + 1;
		rec.loadIndex = 0;
		rec.holdRow = -1;
		r.verifyRounds = 0;
		r.pixelsVerified = -1;
		r.clearTrip();
		r.go(State.NEXT_TRIP);
	}

	/** The band columns behind the wrong pixels (each pixel's column and the one north of it), as one load. */
	private static Load fixLoad(Run r, Trip trip, List<Integer> bad) {
		BuildPlanner planner = r.planner();
		Map<Integer, ColumnReq> req = planner.requirements(trip, r.ctx().world);
		Set<Integer> keys = new LinkedHashSet<>();
		for (int i : bad) {
			int px = i & 127, py = i >> 7;
			keys.add(MapGeometry.key(px, py));
			keys.add(MapGeometry.key(px, py - 1));
		}
		List<ColumnEdit> edits = new ArrayList<>();
		Map<String, Integer> withdraw = new LinkedHashMap<>();
		int minX = 127, maxX = 0, maxY = -1;
		for (int k : keys) {
			ColumnReq want = req.get(k);
			if (want == null) continue;
			edits.add(new ColumnEdit(k, want, false));
			if (!want.any()) {
				String item = r.record.task.palette.get(want.color());
				if (item != null) withdraw.merge(item, 2, Integer::sum);
			}
			minX = Math.min(minX, MapGeometry.px(k));
			maxX = Math.max(maxX, MapGeometry.px(k));
			maxY = Math.max(maxY, MapGeometry.py(k));
		}
		if (edits.isEmpty()) return null;
		edits.sort((a, b) -> MapGeometry.py(a.key()) != MapGeometry.py(b.key())
			? Integer.compare(MapGeometry.py(a.key()), MapGeometry.py(b.key())) : Integer.compare(a.key(), b.key()));
		withdraw.merge(r.record.task.filler, 16, Integer::sum);
		return new Load(-1, List.copyOf(edits), withdraw, (minX + maxX) / 2, maxY + 2);
	}

	private static Map<String, Object> pixels(List<Integer> idx) {
		List<int[]> xy = new ArrayList<>();
		for (int i : idx) xy.add(new int[] {i & 127, i >> 7});
		return Map.of("count", idx.size(), "pixels", xy);
	}
}
