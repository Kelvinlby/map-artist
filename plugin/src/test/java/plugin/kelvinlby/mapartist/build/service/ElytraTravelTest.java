package plugin.kelvinlby.mapartist.build.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ElytraTravelTest {
	@Test
	void aimStopsTheLastStretchShortOfTheGoal() {
		// 50 blocks east: aim 8 short, at 42
		assertArrayEquals(new double[] {42, 0}, ElytraTravel.aimShort(0, 0, 50, 0, 8), 1e-9);
		// on the line, diagonally: 3-4-5 triangle scaled by 10, 10 short leaves 40 of 50
		assertArrayEquals(new double[] {24, 32}, ElytraTravel.aimShort(0, 0, 30, 40, 10), 1e-9);
		// the goal no farther than the stretch: no aim (the walk walks all the way)
		assertNull(ElytraTravel.aimShort(0, 0, 5, 0, 8));
	}
}
