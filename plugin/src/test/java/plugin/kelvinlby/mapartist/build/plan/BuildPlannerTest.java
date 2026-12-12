package plugin.kelvinlby.mapartist.build.plan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildPlannerTest {
	static final int HOLD = 16;

	/** Result of executing a plan trip by trip in the test world. */
	record Exec(int wrong, int trips, int loads, int maxPeak, long maxReqMs, long maxLoadsMs, MapSim map) {}

	static Exec execute(BuildPlanner planner, boolean recycle) {
		MapSim.World world = new MapSim.World(MapSim.palette());
		MapSim map = new MapSim();
		int loads = 0, maxPeak = 0;
		long maxReq = 0, maxLoads = 0;
		Map<String, Integer> carried = new HashMap<>();
		for (Trip trip : planner.trips()) {
			long t0 = System.nanoTime();
			Map<Integer, ColumnReq> req = planner.requirements(trip, world);
			long t1 = System.nanoTime();
			List<Integer> dying = recycle ? planner.dyingColumns(trip, world) : List.of();
			List<Load> ls = planner.loads(trip, req, dying, world, carried);
			long t2 = System.nanoTime();
			maxReq = Math.max(maxReq, (t1 - t0) / 1_000_000);
			maxLoads = Math.max(maxLoads, (t2 - t1) / 1_000_000);
			Set<Integer> covered = new HashSet<>();
			for (Load load : ls) {
				int peak = planner.peakSlots(load, world);
				maxPeak = Math.max(maxPeak, peak);
				for (ColumnEdit e : load.edits()) {
					if (e.dead()) world.cols.remove(e.key()); // mined back, the ground put back
					else world.apply(e.key(), e.want());
					covered.add(e.key());
				}
				loads++;
			}
			// tight reuse: no column a later row does not need is left standing, however far behind the band
			if (recycle) assertTrue(planner.dyingColumns(trip, world).isEmpty(), "trip " + trip.index() + " left dead columns standing");
			for (Map.Entry<Integer, ColumnReq> e : req.entrySet()) {
				Surface s = world.at(MapGeometry.px(e.getKey()), MapGeometry.py(e.getKey()));
				assertTrue(BuildPlanner.satisfied(s, e.getValue()), "trip " + trip.index() + " left key " + e.getKey() + " unedited");
				int lv = e.getValue().level();
				assertTrue(lv >= 0 && lv <= 3 && (e.getValue().any() || lv >= 1), "level out of range");
			}
			for (int k = trip.firstRow(); k <= trip.lastRow(); k++)
				for (int i = 0; i < HOLD; i++) map.update(world, MapGeometry.PX, k);
		}
		byte[] bp = planner.blueprint();
		int wrong = 0;
		for (int i = 0; i < 16384; i++) if (map.colors[i] != bp[i]) wrong++;
		return new Exec(wrong, planner.trips().size(), loads, maxPeak, maxReq, maxLoads, map);
	}

	static BuildPlanner planner(String kind, long seed) {
		return new BuildPlanner(MapSim.blueprint(kind, seed), MapSim.palette(), MapSim.FILLER);
	}

	@Test
	void geometryMatchesTheSimulator() {
		assertEquals(126, MapGeometry.b(64));
		assertEquals(127, MapGeometry.c(64));
		assertEquals(108, MapGeometry.b(0));
		assertEquals(110, MapGeometry.c(0));
		for (int x = 0; x < 128; x++) {
			int w = MapGeometry.c(x) - MapGeometry.b(x);
			assertTrue(w >= 1 && w <= 3, "ring width at " + x);
		}
		assertEquals(64 + 128 * 3, MapGeometry.key(64, 2));
		assertEquals(-1, MapGeometry.py(MapGeometry.key(5, -1)));
		assertEquals(5, MapGeometry.px(MapGeometry.key(5, -1)));
	}

	@ParameterizedTest
	@CsvSource({"random,1,45,56", "random,2,45,56", "dither,1,43,54", "dither,3,43,54", "smooth,1,50,64", "flat,1,37,37", "flat,4,37,37"})
	void buildsEveryPixel(String kind, long seed, int minTrips, int maxTrips) {
		BuildPlanner p = planner(kind, seed);
		int rows = 0;
		for (Trip t : p.trips()) rows += t.rows();
		assertEquals(147, rows);
		Exec e = execute(p, true);
		System.out.printf("%s/%d: trips %d, loads %d, peak slots %d, requirements %d ms, loads %d ms%n",
			kind, seed, e.trips(), e.loads(), e.maxPeak(), e.maxReqMs(), e.maxLoadsMs());
		assertEquals(0, e.wrong(), "wrong pixels");
		assertTrue(e.trips() >= minTrips && e.trips() <= maxTrips, "trips " + e.trips());
		assertTrue(e.maxPeak() <= BuildPlanner.BLOCK_SLOTS, "peak slots " + e.maxPeak());
		assertEquals(p.trips().size(), p.firstMismatchTrip(e.map().colors, Set.of()));
	}

	@Test
	void eightTicksLeaveWrongPixels() {
		BuildPlanner p = planner("random", 1);
		MapSim.World world = new MapSim.World(MapSim.palette());
		MapSim map = new MapSim();
		for (Trip trip : p.trips()) {
			p.requirements(trip, world).forEach(world::apply);
			for (int k = trip.firstRow(); k <= trip.lastRow(); k++)
				for (int i = 0; i < 8; i++) map.update(world, MapGeometry.PX, k);
		}
		assertTrue(p.firstMismatchTrip(map.colors, Set.of()) < p.trips().size());
	}

	@Test
	void firstMismatchTripFindsTheEarliestBadTrip() {
		BuildPlanner p = planner("dither", 2);
		byte[] map = p.blueprint();
		assertEquals(p.trips().size(), p.firstMismatchTrip(map, Set.of()));
		Trip t = p.trips().get(17);
		int pixel = p.finalizedPixels(t)[5];
		map[pixel] ^= 1;
		assertEquals(17, p.firstMismatchTrip(map, Set.of()));
		assertArrayEquals(new int[]{pixel}, p.mismatches(t, map));
		assertEquals(p.trips().size(), p.firstMismatchTrip(map, Set.of(pixel)));
		int later = p.finalizedPixels(p.trips().get(30))[0];
		map[later] ^= 1;
		assertEquals(17, p.firstMismatchTrip(map, Set.of()));
		assertEquals(30, p.firstMismatchTrip(map, Set.of(pixel)));
	}

	@Test
	void finalizedPixelsPartitionTheMap() {
		BuildPlanner p = planner("random", 3);
		boolean[] seen = new boolean[16384];
		for (Trip t : p.trips())
			for (int i : p.finalizedPixels(t)) {
				assertFalse(seen[i]);
				seen[i] = true;
			}
		for (boolean s : seen) assertTrue(s);
	}

	@Test
	void requirementsAreFreeOnASatisfiedWorld() {
		BuildPlanner p = planner("dither", 5);
		MapSim.World world = new MapSim.World(MapSim.palette());
		Trip t = p.trips().get(10);
		Map<Integer, ColumnReq> req = p.requirements(t, world);
		req.forEach(world::apply);
		assertEquals(req, p.requirements(t, world), "an already built trip must keep its heights");
		for (Load l : p.loads(t, req, List.of(), world, Map.of())) assertTrue(l.withdraw().isEmpty());
	}

	@Test
	void loadsWithdrawWhatTheyPlace() {
		BuildPlanner p = planner("random", 6);
		MapSim.World world = new MapSim.World(MapSim.palette());
		Trip t = p.trips().get(20);
		Map<Integer, ColumnReq> req = p.requirements(t, world);
		List<Load> loads = p.loads(t, req, List.of(), world, Map.of());
		assertTrue(loads.size() > 1, "random art needs several loads per trip");
		Map<String, Integer> colorsPlaced = new HashMap<>();
		for (Load l : loads) {
			Set<Integer> seen = new HashSet<>();
			for (ColumnEdit e : l.edits()) {
				assertTrue(seen.add(e.key()));
				if (!e.want().any() && !BuildPlanner.satisfied(world.at(MapGeometry.px(e.key()), MapGeometry.py(e.key())), e.want()))
					colorsPlaced.merge(MapSim.palette().get(e.want().color()), 1, Integer::sum);
			}
			int slots = 0;
			for (int v : l.withdraw().values()) slots += (v + 63) / 64;
			assertTrue(slots <= BuildPlanner.BLOCK_SLOTS);
		}
		Map<String, Integer> withdrawn = new HashMap<>();
		for (Load l : loads) l.withdraw().forEach((k, v) -> withdrawn.merge(k, v, Integer::sum));
		colorsPlaced.forEach((k, v) -> assertTrue(withdrawn.getOrDefault(k, 0) >= v, k));
		assertEquals(req.size(), loads.stream().mapToInt(l -> l.edits().size()).sum(), "every required column in one load");
	}

	@Test
	void peakStockAndDemand() {
		BuildPlanner p = planner("dither", 1);
		Map<String, Integer> peak = p.peakStock();
		assertTrue(peak.containsKey(MapSim.FILLER));
		Map<String, Integer> all = p.demand(0, p.trips().size());
		int total = all.values().stream().mapToInt(Integer::intValue).sum();
		assertEquals(16384, total);
		for (String item : all.keySet()) assertTrue(peak.getOrDefault(item, 0) > 8, item);
	}

	@Test
	void validateRejectsUnbuildableBytes() {
		byte[] bp = MapSim.blueprint("random", 1);
		assertTrue(BuildPlanner.validate(bp, MapSim.palette()).isEmpty());
		bp[0] = (byte) (5 * 4 + 3);
		bp[1] = 0;
		bp[2] = (byte) (12 * 4 + 1);
		bp[3] = (byte) (63 * 4 + 1);
		assertEquals(4, BuildPlanner.validate(bp, MapSim.palette()).size());
		bp = MapSim.blueprint("random", 1);
		bp[0] = (byte) (12 * 4 + 2);
		Map<Integer, String> pal = new HashMap<>(MapSim.palette());
		pal.put(12, "minecraft:oak_slab");
		assertTrue(BuildPlanner.validate(bp, pal).isEmpty());
	}

	@Test
	void deterministic() {
		assertEquals(planner("dither", 9).trips(), planner("dither", 9).trips());
	}

	@Test
	void airplacedFallingColorGetsASupportOverAir() {
		BuildPlanner p = planner("dither", 1);
		p.airplace(true);
		int sand = MapSim.palette().keySet().iterator().next();
		String sandItem = MapSim.palette().get(sand);
		Surface empty = new Surface(BuildPlanner.EMPTY, 0, List.of());
		// not falling: one block, straight into the air
		assertEquals(List.of(sandItem), p.columnOps(empty, new ColumnReq(2, sand)).places());
		p.falls(sandItem::equals);
		// falling over air: a support (filler) under it first
		assertEquals(java.util.Arrays.asList(null, sandItem), p.columnOps(empty, new ColumnReq(2, sand)).places());
		// level 0 stands on the floor: no support
		assertEquals(List.of(sandItem), p.columnOps(empty, new ColumnReq(0, sand)).places());
		// a block already under it holds it up
		Surface low = new Surface(1, sand == 1 ? 2 : 1, null);
		assertEquals(List.of(sandItem), p.columnOps(low, new ColumnReq(2, sand)).places());
		// the peak stock counts filler for those supports
		BuildPlanner q = planner("dither", 1);
		q.airplace(true);
		int plain = q.peakStock().getOrDefault(MapSim.FILLER, 0);
		q.falls(sandItem::equals);
		assertTrue(q.peakStock().getOrDefault(MapSim.FILLER, 0) > plain, "filler for supports under falling blocks");
	}
}
