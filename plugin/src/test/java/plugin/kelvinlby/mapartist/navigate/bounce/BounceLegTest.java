package plugin.kelvinlby.mapartist.navigate.bounce;

import org.junit.jupiter.api.Test;
import plugin.kelvinlby.mapartist.navigate.walk.BlockSource;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The runway: straight, flat, clear floor toward the goal, ending at the first obstacle, hole or unloaded column. */
class BounceLegTest {
	static final int FLOOR = -60; // feet Y; floor blocks at -61

	/** Stone floor everywhere in the loaded square |x|, |z| <= 200, air above, plus the given blocks. */
	static BlockSource world(Map<String, Integer> blocks) {
		return new BlockSource() {
			@Override
			public int state(int x, int y, int z) {
				if (Math.abs(x) > 200 || Math.abs(z) > 200) return States.UNKNOWN;
				Integer s = blocks.get(x + "," + y + "," + z);
				if (s != null) return s;
				return y < FLOOR ? States.STONE : States.AIR;
			}

			@Override public boolean loaded(int x, int z) { return Math.abs(x) <= 200 && Math.abs(z) <= 200; }
			@Override public int bottomY() { return -64; }
			@Override public int topY() { return 320; }
		};
	}

	@Test
	void openFloorRunsToShortOfTheGoal() {
		double r = BounceLeg.runway(world(Map.of()), 0.5, 0.5, 0.5, -99.5, FLOOR);
		assertEquals(100 - BounceLeg.SHORT_OF_GOAL, r, 0.01);
	}

	@Test
	void endsBeforeAWall() {
		Map<String, Integer> b = new HashMap<>();
		b.put("0," + (FLOOR + 1) + ",-50", States.STONE); // head height, in the way
		double r = BounceLeg.runway(world(b), 0.5, 0.5, 0.5, -99.5, FLOOR);
		assertTrue(r > 45 && r < 50, "runway " + r);
	}

	@Test
	void endsBeforeAHole() {
		Map<String, Integer> b = new HashMap<>();
		b.put("0," + (FLOOR - 1) + ",-30", States.AIR);
		double r = BounceLeg.runway(world(b), 0.5, 0.5, 0.5, -99.5, FLOOR);
		assertTrue(r > 25 && r < 30, "runway " + r);
	}

	@Test
	void endsAtUnloadedChunks() {
		double r = BounceLeg.runway(world(Map.of()), 0.5, 0.5, 0.5, -299.5, FLOOR);
		assertTrue(r > 195 && r < 201, "runway " + r);
	}

	@Test
	void sideBlocksOutsideTheBoxDoNotCount() {
		Map<String, Integer> b = new HashMap<>();
		for (int z = -100; z <= 0; z++) b.put("2," + FLOOR + "," + z, States.STONE); // a wall two blocks to the side
		double r = BounceLeg.runway(world(b), 0.5, 0.5, 0.5, -99.5, FLOOR);
		assertEquals(100 - BounceLeg.SHORT_OF_GOAL, r, 0.01);
	}
}
