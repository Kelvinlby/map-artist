package plugin.kelvinlby.mapartist.interact;

import org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

/** Block faces as the protocol names them. */
public final class Faces {
	private Faces() {
	}

	/** The block's face toward the eyes (the axis with the largest offset from the block's middle). */
	public static Direction toward(BlockPos pos, Vec3 eyes) {
		double dx = eyes.x() - (pos.getX() + 0.5), dy = eyes.y() - (pos.getY() + 0.5), dz = eyes.z() - (pos.getZ() + 0.5);
		double ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
		if (ay >= ax && ay >= az) return dy > 0 ? Direction.UP : Direction.DOWN;
		if (ax >= az) return dx > 0 ? Direction.EAST : Direction.WEST;
		return dz > 0 ? Direction.SOUTH : Direction.NORTH;
	}

	/** The middle of a block face. */
	public static Vec3 middle(BlockPos pos, Direction face) {
		return point(pos, face, 0.5, 0.5);
	}

	/**
	 * A point on a block face at (u, v) in 0..1 across it: u along X (Z for the X faces), v along Y (Z for the Y faces).
	 */
	public static Vec3 point(BlockPos pos, Direction face, double u, double v) {
		double x, y, z;
		switch (face) {
			case UP, DOWN -> {
				x = u;
				z = v;
				y = face == Direction.UP ? 1 : 0;
			}
			case EAST, WEST -> {
				z = u;
				y = v;
				x = face == Direction.EAST ? 1 : 0;
			}
			default -> {
				x = u;
				y = v;
				z = face == Direction.SOUTH ? 1 : 0;
			}
		}
		return new Vec3(pos.getX() + x, pos.getY() + y, pos.getZ() + z);
	}

	/**
	 * The point of a face nearest the eyes, kept 0.05 inside its edges: the litematica printer's hit on a face, so it
	 * counts as reached when any part of the face is.
	 */
	public static Vec3 nearest(BlockPos pos, Direction face, Vec3 eyes) {
		double ex = eyes.x() - pos.getX(), ey = eyes.y() - pos.getY(), ez = eyes.z() - pos.getZ();
		double u, v;
		switch (face) {
			case UP, DOWN -> {
				u = ex;
				v = ez;
			}
			case EAST, WEST -> {
				u = ez;
				v = ey;
			}
			default -> {
				u = ex;
				v = ey;
			}
		}
		return point(pos, face, clamp(u), clamp(v));
	}

	/** The unit normal of a face. */
	public static Vec3 normal(Direction face) {
		return switch (face) {
			case UP -> new Vec3(0, 1, 0);
			case DOWN -> new Vec3(0, -1, 0);
			case EAST -> new Vec3(1, 0, 0);
			case WEST -> new Vec3(-1, 0, 0);
			case SOUTH -> new Vec3(0, 0, 1);
			default -> new Vec3(0, 0, -1);
		};
	}

	/** The neighbour of a block across a face. */
	public static BlockPos across(BlockPos pos, Direction face) {
		Vec3 n = normal(face);
		return new BlockPos(pos.getX() + (int) n.x(), pos.getY() + (int) n.y(), pos.getZ() + (int) n.z());
	}

	private static double clamp(double t) {
		return Math.max(0.05, Math.min(0.95, t));
	}
}
