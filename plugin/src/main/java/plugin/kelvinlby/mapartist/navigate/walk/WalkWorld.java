package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.cache.data.chunk.Chunk;

import static com.zenith.Globals.CACHE;

/**
 * The walking planner's view of the world: ZenithProxy's chunk cache, read live (the planner thread reads it while the
 * client thread writes, as ZenithProxy's own pathfinder does).
 */
public final class WalkWorld implements BlockSource {
	private final int bottomY, topY;

	public WalkWorld(int bottomY, int topY) {
		this.bottomY = bottomY;
		this.topY = topY;
	}

	/** A view of the dimension the player is in now. */
	public static WalkWorld current() {
		var dim = CACHE.getChunkCache().getCurrentDimension();
		if (dim == null) return new WalkWorld(-64, 320);
		return new WalkWorld(dim.minY(), dim.minY() + dim.height());
	}

	@Override
	public int state(int x, int y, int z) {
		Chunk chunk = chunkAt(x, z);
		if (chunk == null) return States.UNKNOWN;
		if (y < bottomY || y >= topY) return States.AIR;
		try {
			return chunk.getBlockStateId(x & 15, y, z & 15);
		} catch (RuntimeException e) {
			return States.UNKNOWN; // The chunk changed under the read
		}
	}

	@Override
	public boolean loaded(int x, int z) {
		return chunkAt(x, z) != null;
	}

	@Override
	public int bottomY() {
		return bottomY;
	}

	@Override
	public int topY() {
		return topY;
	}

	private static Chunk chunkAt(int x, int z) {
		return CACHE.getChunkCache().get(x >> 4, z >> 4);
	}
}
