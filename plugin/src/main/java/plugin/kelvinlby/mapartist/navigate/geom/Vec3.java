package plugin.kelvinlby.mapartist.navigate.geom;

/** An immutable 3D vector, as Minecraft's {@code Vec3}. */
public record Vec3(double x, double y, double z) {
	public static final Vec3 ZERO = new Vec3(0, 0, 0);

	public static Vec3 atCenterOf(BlockPos p) {
		return new Vec3(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
	}

	public static Vec3 atLowerCornerOf(BlockPos p) {
		return new Vec3(p.getX(), p.getY(), p.getZ());
	}

	public Vec3 add(double dx, double dy, double dz) {
		return new Vec3(x + dx, y + dy, z + dz);
	}

	public Vec3 add(Vec3 v) {
		return add(v.x, v.y, v.z);
	}

	public Vec3 subtract(double dx, double dy, double dz) {
		return new Vec3(x - dx, y - dy, z - dz);
	}

	public Vec3 subtract(Vec3 v) {
		return subtract(v.x, v.y, v.z);
	}

	public Vec3 scale(double s) {
		return new Vec3(x * s, y * s, z * s);
	}

	public Vec3 multiply(double sx, double sy, double sz) {
		return new Vec3(x * sx, y * sy, z * sz);
	}

	public double dot(Vec3 v) {
		return x * v.x + y * v.y + z * v.z;
	}

	public double lengthSqr() {
		return x * x + y * y + z * z;
	}

	public double length() {
		return Math.sqrt(lengthSqr());
	}

	public double horizontalDistanceSqr() {
		return x * x + z * z;
	}

	public Vec3 normalize() {
		double l = length();
		return l < 1.0E-5F ? ZERO : new Vec3(x / l, y / l, z / l);
	}

	public double distanceTo(Vec3 v) {
		return Math.sqrt(distanceToSqr(v));
	}

	public double distanceToSqr(Vec3 v) {
		double dx = v.x - x, dy = v.y - y, dz = v.z - z;
		return dx * dx + dy * dy + dz * dz;
	}

	public double get(Axis axis) {
		return switch (axis) {
			case X -> x;
			case Y -> y;
			case Z -> z;
		};
	}

	public Vec3 with(Axis axis, double v) {
		return switch (axis) {
			case X -> new Vec3(v, y, z);
			case Y -> new Vec3(x, v, z);
			case Z -> new Vec3(x, y, v);
		};
	}

	public enum Axis { X, Y, Z }

	/** Vanilla's collision axis order: Y first, then the larger horizontal axis ({@code Direction.axisStepOrder}). */
	public static Axis[] axisStepOrder(Vec3 movement) {
		return Math.abs(movement.x) < Math.abs(movement.z) ? new Axis[] {Axis.Y, Axis.Z, Axis.X} : new Axis[] {Axis.Y, Axis.X, Axis.Z};
	}
}
