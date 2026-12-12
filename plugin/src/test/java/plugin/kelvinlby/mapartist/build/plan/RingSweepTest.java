package plugin.kelvinlby.mapartist.build.plan;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ring by ring: short trips and full recycling keep the blocks standing (and the stock the depot needs) low. */
class RingSweepTest {
	/** Most blocks standing at once over the whole build, executing it trip by trip with full recycling. */
	static int maxStanding(BuildPlanner p) {
		MapSim.World w = new MapSim.World(MapSim.palette());
		int max = 0;
		for (Trip t : p.trips()) {
			for (int k : p.dyingColumns(t, w)) w.cols.remove(k);
			p.requirements(t, w).forEach(w::apply);
			int blocks = 0;
			for (int[] c : w.cols.values()) blocks += c[0] >= 2 ? c[0] - 1 : c[0] == 1 && c[1] != MapSim.GRASS ? 1 : 0;
			max = Math.max(max, blocks);
		}
		return max;
	}

	@ParameterizedTest
	@CsvSource({"random,800,1800", "dither,800,2800", "smooth,800,2000", "flat,800,1800"})
	void ringsKeepTheStockLow(String kind, int maxBlocks, int maxStock) {
		BuildPlanner p = new BuildPlanner(MapSim.blueprint(kind, 1), MapSim.palette(), MapSim.FILLER);
		for (Trip t : p.trips()) assertTrue(t.rows() <= BuildPlanner.RING_ROWS, "trip " + t.index() + " has " + t.rows() + " rows");
		int standing = maxStanding(p);
		int stock = p.peakStock().values().stream().mapToInt(Integer::intValue).sum();
		System.out.printf("%s: trips %d, blocks standing at most %d, stock %d%n", kind, p.trips().size(), standing, stock);
		assertTrue(standing <= maxBlocks, "standing " + standing);
		assertTrue(stock <= maxStock, "stock " + stock);
	}

	@Test
	void sunkBlocksAreMinedBack() {
		BuildPlanner p = new BuildPlanner(MapSim.blueprint("random", 1), MapSim.palette(), MapSim.FILLER);
		String white = MapSim.palette().get(8);
		// a color block in place of the ground: placed, so dead it is mined back
		Surface sunk = new Surface(1, 8, List.of("minecraft:dirt", white));
		assertTrue(p.holdsPlaced(sunk));
		assertEquals(List.of(white), p.deadOps(sunk).mined());
		// the ground itself and a hole hold nothing; the hole is still worth a visit for its dirt
		Surface grass = new Surface(1, MapSim.GRASS, List.of("minecraft:dirt", "minecraft:grass_block"));
		assertFalse(p.holdsPlaced(grass));
		assertFalse(p.recyclable(grass));
		Surface hole = new Surface(0, 10, List.of("minecraft:dirt"));
		assertFalse(p.holdsPlaced(hole));
		assertTrue(p.recyclable(hole));
		// a stack on a sunk block: all of it comes out
		Surface tall = new Surface(3, 8, List.of("minecraft:dirt", white, MapSim.FILLER, white));
		assertEquals(List.of(white, MapSim.FILLER, white), p.deadOps(tall).mined());
		// on grass, only what is above it
		Surface onGrass = new Surface(2, 8, List.of("minecraft:dirt", "minecraft:grass_block", white));
		assertEquals(List.of(white), p.deadOps(onGrass).mined());
	}

	@Test
	void grassIsMinedBeforeABlockGoesOnIt() {
		BuildPlanner p = new BuildPlanner(MapSim.blueprint("random", 1), MapSim.palette(), MapSim.FILLER);
		String white = MapSim.palette().get(8), grass = "minecraft:grass_block";
		// on the ground: a placed grass block at level 2 under a column raised to level 3 comes out first
		Surface s = new Surface(2, 1, List.of("minecraft:dirt", grass, grass));
		BuildPlanner.Ops ops = p.columnOps(s, new ColumnReq(3, 8));
		assertEquals(1, ops.mined().size());
		assertEquals(2, ops.places().size());
		// the ground's own grass at level 1 stays (it is the platform, not a chest's block)
		ops = p.columnOps(new Surface(1, 1, List.of("minecraft:dirt", grass)), new ColumnReq(2, 8));
		assertEquals(0, ops.mined().size());
		// with airplace: a grass block right under the new one comes out, one further down stays
		p.airplace(true);
		ops = p.columnOps(new Surface(1, 1, List.of("minecraft:air", grass)), new ColumnReq(2, 8));
		assertEquals(1, ops.mined().size());
		assertEquals(List.of(white), ops.places());
		ops = p.columnOps(new Surface(0, 1, List.of(grass)), new ColumnReq(2, 8));
		assertEquals(0, ops.mined().size());
	}

	@Test
	void nothingIsLeftAfterTheRecoveryPass() {
		BuildPlanner p = new BuildPlanner(MapSim.blueprint("dither", 2), MapSim.palette(), MapSim.FILLER);
		MapSim.World w = new MapSim.World(MapSim.palette());
		for (Trip t : p.trips()) {
			for (int k : p.dyingColumns(t, w)) w.cols.remove(k);
			p.requirements(t, w).forEach(w::apply);
		}
		List<Integer> left = p.leftStanding(w, k -> true);
		assertFalse(left.isEmpty());
		Trip last = p.trips().getLast();
		List<Load> loads = p.loads(new Trip(p.trips().size(), last.lastRow(), last.lastRow()), Map.of(), left, w, Map.of());
		for (Load l : loads) {
			assertTrue(p.peakSlots(l, w) <= BuildPlanner.BLOCK_SLOTS);
			for (ColumnEdit e : l.edits()) if (e.dead()) w.cols.remove(e.key());
		}
		assertTrue(p.leftStanding(w, k -> true).isEmpty(), "blocks left on the platform");
	}
}
