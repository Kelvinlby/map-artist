package plugin.kelvinlby.mapartist.navigate.geom;

import java.util.List;

/** The six block faces, as Minecraft's {@code Direction}. */
public enum Direction {
	DOWN(0, -1, 0),
	UP(0, 1, 0),
	NORTH(0, 0, -1),
	SOUTH(0, 0, 1),
	WEST(-1, 0, 0),
	EAST(1, 0, 0);

	/** North, east, south, west: the horizontal faces in vanilla's order. */
	public static final List<Direction> HORIZONTAL = List.of(NORTH, EAST, SOUTH, WEST);

	private final int x, y, z;

	Direction(int x, int y, int z) {
		this.x = x;
		this.y = y;
		this.z = z;
	}

	public int getStepX() {
		return x;
	}

	public int getStepY() {
		return y;
	}

	public int getStepZ() {
		return z;
	}

	public Direction getOpposite() {
		return switch (this) {
			case DOWN -> UP;
			case UP -> DOWN;
			case NORTH -> SOUTH;
			case SOUTH -> NORTH;
			case WEST -> EAST;
			case EAST -> WEST;
		};
	}

	public Vec3 getUnitVec3() {
		return new Vec3(x, y, z);
	}

	/** The face pointing nearest along the vector. */
	public static Direction getNearest(double dx, double dy, double dz) {
		Direction best = NORTH;
		double bestDot = Double.NEGATIVE_INFINITY;
		for (Direction d : values()) {
			double dot = dx * d.x + dy * d.y + dz * d.z;
			if (dot > bestDot) {
				bestDot = dot;
				best = d;
			}
		}
		return best;
	}

	/** This face in ZenithProxy's (MCProtocolLib-side) direction enum. */
	public com.zenith.mc.block.Direction zenith() {
		return com.zenith.mc.block.Direction.valueOf(name());
	}

	public static Direction of(com.zenith.mc.block.Direction d) {
		return valueOf(d.name());
	}
}
