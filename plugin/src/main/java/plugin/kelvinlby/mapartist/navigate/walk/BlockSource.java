package plugin.kelvinlby.mapartist.navigate.walk;

/**
 * Block states as the walking planner and its physics read them, by ZenithProxy state id: the live world in game
 * ({@link WalkWorld}), a map of states in tests. Safe to read from any thread.
 */
public interface BlockSource {
	/** The state id at a block, or {@link States#UNKNOWN} where the chunk is not loaded (nothing is known there). */
	int state(int x, int y, int z);

	/** Whether the chunk holding block column {@code x, z} is loaded. */
	boolean loaded(int x, int z);

	int bottomY();

	/** One above the highest block. */
	int topY();
}
