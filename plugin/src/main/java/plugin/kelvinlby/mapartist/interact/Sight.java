package plugin.kelvinlby.mapartist.interact;

import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import static com.zenith.Globals.BOT;
import static com.zenith.feature.player.World.getBlockStateId;

/** Line of sight and the player's body, for clicks on blocks. */
public final class Sight {
	private Sight() {
	}

	/**
	 * Whether the straight line from {@code from} to {@code to} passes through no collision box of a block other than
	 * the ignored ones (a click there reaches its block).
	 */
	public static boolean clear(Vec3 from, Vec3 to, BlockPos... ignore) {
		double len = from.distanceTo(to);
		int steps = (int) Math.ceil(len / 0.05);
		Vec3 d = to.subtract(from);
		outer:
		for (int i = 1; i < steps; i++) {
			Vec3 p = from.add(d.scale((double) i / steps));
			if (p.distanceTo(to) < 0.08) break;
			BlockPos bp = BlockPos.containing(p.x(), p.y(), p.z());
			for (BlockPos ig : ignore) if (ig.equals(bp)) continue outer;
			int s = getBlockStateId(bp.getX(), bp.getY(), bp.getZ());
			double lx = p.x() - bp.getX(), ly = p.y() - bp.getY(), lz = p.z() - bp.getZ();
			for (AABB b : States.boxes(s, bp.getX(), bp.getY(), bp.getZ())) {
				if (lx > b.minX() && lx < b.maxX() && ly > b.minY() && ly < b.maxY() && lz > b.minZ() && lz < b.maxZ()) return false;
			}
		}
		return true;
	}

	/** Whether the block cell overlaps the bot's body (a block placed there would be refused). */
	public static boolean inBody(BlockPos pos) {
		double x = BOT.getX(), y = BOT.getY(), z = BOT.getZ();
		AABB body = new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.8, z + 0.3);
		return body.intersects(new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 1));
	}

	/** Whether the block is in the column the bot stands in (breaking it could drop the bot). */
	public static boolean underBot(BlockPos pos) {
		return (int) Math.floor(BOT.getX()) == pos.getX() && (int) Math.floor(BOT.getZ()) == pos.getZ();
	}
}
