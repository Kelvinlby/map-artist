package plugin.kelvinlby.mapartist.build.io;

import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.plan.Surface;
import plugin.kelvinlby.mapartist.build.plan.SurfaceView;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.List;

/**
 * Block states near the bot from ZenithProxy's chunk cache, read with map surface semantics (build-state-machine.md
 * §5.4, the rules of {@code MapItem.update}): surface = the top block whose map color is not NONE, searched down from
 * {@code G+4} to {@code G-1}; a block holding a fluid whose top face is not sturdy counts as the fluid's color.
 */
public final class WorldView implements SurfaceView {
	public WorldView(Cell cell) { throw new UnsupportedOperationException("TODO io"); }

	@Override
	public Surface at(int px, int py) { throw new UnsupportedOperationException("TODO io"); }

	public boolean loaded(int x, int z) { throw new UnsupportedOperationException("TODO io"); }

	/** The map color id the item's block gives when placed on the UP face (default state, logs axis=y), or null for a non-block. 0 = NONE. */
	public static Integer mapColor(String itemId) { throw new UnsupportedOperationException("TODO io"); }

	/** Block id at a position ({@code minecraft:stone}), or null when not loaded. */
	public static String block(BlockPos pos) { throw new UnsupportedOperationException("TODO io"); }

	/** The lever's {@code powered} at pos, or null when there is no lever. */
	public static Boolean leverPowered(BlockPos pos) { throw new UnsupportedOperationException("TODO io"); }

	/** Item entities whose position is inside the box (inclusive block bounds), nearest to the bot first. */
	public static List<Drop> drops(BlockPos min, BlockPos max) { throw new UnsupportedOperationException("TODO io"); }

	public record Drop(int entityId, double x, double y, double z, String item, int count) {}
}
