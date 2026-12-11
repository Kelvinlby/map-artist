package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.Set;

/**
 * COLLECT (§5.3): walk over every item entity in the box that the entity cache shows, nearest first, skipping item
 * types not in {@code wanted} (null = all). Pickup box is the hitbox grown by 1 / 0.5 / 1, so walk to the drop's block.
 * Stops early when the inventory is full. Also used by death recovery (map first: put the map id's item first).
 */
public final class Collector implements Activity {
	public Collector(BuildContext ctx, BlockPos min, BlockPos max, Set<String> wanted) { throw new UnsupportedOperationException("TODO edit"); }

	@Override public Status tick() { throw new UnsupportedOperationException("TODO edit"); }
	@Override public void abort() { throw new UnsupportedOperationException("TODO edit"); }
}
