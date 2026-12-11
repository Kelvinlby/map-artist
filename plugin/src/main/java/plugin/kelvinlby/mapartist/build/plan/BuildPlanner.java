package plugin.kelvinlby.mapartist.build.plan;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The agent-level plan of its own task (build-state-machine.md §5.1): a port of {@code plan_adaptive}, {@code solve_trip},
 * {@code inventory_plan} (doc/tools/mapart_sim.py) and {@code solve_costaware}, {@code split_loads},
 * {@code recycle_targets}, {@code plan_peak} (doc/tools/statemachine_sim.py). Pure: no Minecraft classes, no I/O.
 * Deterministic: the same blueprint always gives the same trips.
 */
public final class BuildPlanner {
	/** Block slots for building blocks (§3). */
	public static final int BLOCK_SLOTS = 33;

	/**
	 * @param blueprint 16384 packed bytes, {@code x + 128 * y}
	 * @param palette   map color id -> item id
	 * @param filler    filler item id
	 */
	public BuildPlanner(byte[] blueprint, Map<Integer, String> palette, String filler) {
		throw new UnsupportedOperationException("TODO plan");
	}

	/** Problems with the blueprint (shade 3, color 0, WATER without HIGH, a color missing from the palette); empty when fine. */
	public static List<String> validate(byte[] blueprint, Map<Integer, String> palette) {
		throw new UnsupportedOperationException("TODO plan");
	}

	/** All trips, in order; their rows cover every standing row the plan needs. */
	public List<Trip> trips() { throw new UnsupportedOperationException("TODO plan"); }

	/**
	 * The trip's requirements with cost-aware heights chosen against the world as it is now: among the levels that
	 * satisfy every chain, the assignment with the fewest edits. Keyed by pixel key (py may be -1).
	 */
	public Map<Integer, ColumnReq> requirements(Trip trip, SurfaceView world) { throw new UnsupportedOperationException("TODO plan"); }

	/** Pixel indexes ({@code x + 128 * y}) whose final write happens during this trip's rows. */
	public int[] finalizedPixels(Trip trip) { throw new UnsupportedOperationException("TODO plan"); }

	/**
	 * Columns that die when this trip starts (no standing row of this or a later trip needs them) and are in reach of
	 * this trip's band. The recycle policy decides which to mine.
	 */
	public List<Integer> dyingColumns(Trip trip) { throw new UnsupportedOperationException("TODO plan"); }

	/**
	 * Split the trip's edits (requirements vs. world, plus the dead columns chosen for recycling) into loads that fit
	 * {@link #BLOCK_SLOTS}, ordered along the arc, alternating west and east of the lane.
	 * @param carried item id -> count the bot carries now
	 */
	public List<Load> loads(Trip trip, Map<Integer, ColumnReq> req, List<Integer> recycle, SurfaceView world,
							Map<String, Integer> carried) { throw new UnsupportedOperationException("TODO plan"); }

	/** Remaining demand per item id over trips {@code from .. from+count-1} (estimates, from the plan with full recycling). */
	public Map<String, Integer> demand(int fromTrip, int count) { throw new UnsupportedOperationException("TODO plan"); }

	/** Peak stock needed per item id for the whole build: a dry run of this executor with full recycling (§4.1 PLAN). */
	public Map<String, Integer> peakStock() { throw new UnsupportedOperationException("TODO plan"); }

	/**
	 * The first trip with a pixel whose map byte differs from the blueprint, ignoring {@code defects} (pixel indexes);
	 * {@code trips().size()} when all match. Resume (§7) starts here.
	 */
	public int firstMismatchTrip(byte[] map, Set<Integer> defects) { throw new UnsupportedOperationException("TODO plan"); }

	/** Pixel indexes of the given trip's finalized pixels whose map byte differs from the blueprint. */
	public int[] mismatches(Trip trip, byte[] map) { throw new UnsupportedOperationException("TODO plan"); }

	public byte[] blueprint() { throw new UnsupportedOperationException("TODO plan"); }
}
