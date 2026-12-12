package plugin.kelvinlby.mapartist.build.edit;

import org.junit.jupiter.api.Test;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SweepTest {
	private static final int FEET = 64;

	@Test
	void aboveTheHeadAndBelowTheFeetAlwaysGo() {
		assertTrue(Sweep.allowed(new BlockPos(0, FEET + 2, 5), FEET, 0.5, Set.of()));
		assertTrue(Sweep.allowed(new BlockPos(0, FEET - 1, 5), FEET, 0.5, Set.of()));
		assertTrue(Sweep.allowed(new BlockPos(0, FEET + 3, 0), FEET, 0.5, Set.of(BlockPos.asLong(0, 0, 0))));
	}

	@Test
	void bodyHeightIsTheFeetAndHeadRows() {
		assertFalse(Sweep.bodyHeight(new BlockPos(0, FEET - 1, 0), FEET));
		assertTrue(Sweep.bodyHeight(new BlockPos(0, FEET, 0), FEET));
		assertTrue(Sweep.bodyHeight(new BlockPos(0, FEET + 1, 0), FEET));
		assertFalse(Sweep.bodyHeight(new BlockPos(0, FEET + 2, 0), FEET));
	}

	@Test
	void bodyHeightOnlyNorthOfTheBody() {
		// bot at z 10.5: its body spans 10.2..10.8, so row 9 is behind it, rows 10 and south are not
		assertTrue(Sweep.allowed(new BlockPos(3, FEET, 9), FEET, 10.5, Set.of()));
		assertTrue(Sweep.allowed(new BlockPos(3, FEET + 1, 9), FEET, 10.5, Set.of()));
		assertFalse(Sweep.allowed(new BlockPos(3, FEET, 10), FEET, 10.5, Set.of()));
		assertFalse(Sweep.allowed(new BlockPos(3, FEET, 11), FEET, 10.5, Set.of()));
		// bot at z 10.1: its body still reaches into row 9
		assertFalse(Sweep.allowed(new BlockPos(3, FEET, 9), FEET, 10.1, Set.of()));
		assertTrue(Sweep.allowed(new BlockPos(3, FEET, 8), FEET, 10.1, Set.of()));
	}

	@Test
	void bodyHeightNeverOnTheRoute() {
		// walking north from (0.5, 10.5) to (0.5, 2.5): the cells it passes stay free even behind it
		Set<Long> route = Sweep.routeCells(List.of(new Vec3(0.5, FEET, 10.5), new Vec3(0.5, FEET, 2.5)));
		assertFalse(Sweep.allowed(new BlockPos(0, FEET, 5), FEET, 10.5, route));
		assertTrue(Sweep.allowed(new BlockPos(2, FEET, 5), FEET, 10.5, route));
		assertTrue(Sweep.allowed(new BlockPos(0, FEET + 2, 5), FEET, 10.5, route));
	}

	@Test
	void routeCellsCoverTheBodyWidth() {
		// a diagonal step from (0.5, 0.5) to (1.5, 1.5) brushes the two corner cells
		Set<Long> cells = Sweep.routeCells(List.of(new Vec3(0.5, 0, 0.5), new Vec3(1.5, 0, 1.5)));
		for (long c : new long[] {BlockPos.asLong(0, 0, 0), BlockPos.asLong(1, 0, 1), BlockPos.asLong(1, 0, 0), BlockPos.asLong(0, 0, 1)})
			assertTrue(cells.contains(c));
		assertFalse(cells.contains(BlockPos.asLong(2, 0, 2)));
		assertFalse(cells.contains(BlockPos.asLong(-1, 0, 0)));
		// a lone point (standing at a goal) covers its own cell
		assertEquals(Set.of(BlockPos.asLong(4, 0, 7)), Sweep.routeCells(List.of(new Vec3(4.5, 0, 7.5))));
	}

	@Test
	void stageFillsAnEmptySlotWithTheItemWantedMost() {
		String[] held = {"a", null, "?"};
		Sweep.Stage s = Sweep.stage(held, Map.of("a", 5, "b", 3, "c", 7), k -> true);
		assertEquals(new Sweep.Stage("c", 1), s);
	}

	@Test
	void stageReplacesOnlyAnItemWantedLess() {
		String[] held = {"a", "b", "d"};
		// d is wanted by nothing nearby: c takes its slot
		assertEquals(new Sweep.Stage("c", 2), Sweep.stage(held, Map.of("a", 5, "b", 3, "c", 2), k -> true));
		// every slot holds an item wanted at least as much as c: nothing moves
		assertNull(Sweep.stage(new String[] {"a", "b"}, Map.of("a", 5, "b", 3, "c", 3), k -> true));
		// all wanted items are in: nothing moves
		assertNull(Sweep.stage(held, Map.of("a", 1, "d", 1), k -> true));
	}

	@Test
	void stageSkipsItemsNotCarried() {
		assertEquals(new Sweep.Stage("b", 0), Sweep.stage(new String[] {null}, Map.of("a", 9, "b", 1), k -> !k.equals("a")));
		assertNull(Sweep.stage(new String[] {null}, Map.of("a", 9), k -> false));
	}
}
