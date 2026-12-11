package plugin.kelvinlby.mapartist.navigate.geom;

/** An axis-aligned box, as Minecraft's {@code AABB}. */
public record AABB(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
	public AABB {
		double a = Math.min(minX, maxX), b = Math.max(minX, maxX);
		minX = a;
		maxX = b;
		a = Math.min(minY, maxY);
		b = Math.max(minY, maxY);
		minY = a;
		maxY = b;
		a = Math.min(minZ, maxZ);
		b = Math.max(minZ, maxZ);
		minZ = a;
		maxZ = b;
	}

	public AABB move(double dx, double dy, double dz) {
		return new AABB(minX + dx, minY + dy, minZ + dz, maxX + dx, maxY + dy, maxZ + dz);
	}

	public AABB move(Vec3 v) {
		return move(v.x(), v.y(), v.z());
	}

	public AABB deflate(double d) {
		return new AABB(minX + d, minY + d, minZ + d, maxX - d, maxY - d, maxZ - d);
	}

	public AABB expandTowards(double dx, double dy, double dz) {
		double x0 = minX, y0 = minY, z0 = minZ, x1 = maxX, y1 = maxY, z1 = maxZ;
		if (dx < 0) x0 += dx;
		else if (dx > 0) x1 += dx;
		if (dy < 0) y0 += dy;
		else if (dy > 0) y1 += dy;
		if (dz < 0) z0 += dz;
		else if (dz > 0) z1 += dz;
		return new AABB(x0, y0, z0, x1, y1, z1);
	}

	public AABB expandTowards(Vec3 v) {
		return expandTowards(v.x(), v.y(), v.z());
	}

	public boolean intersects(AABB o) {
		return minX < o.maxX && maxX > o.minX && minY < o.maxY && maxY > o.minY && minZ < o.maxZ && maxZ > o.minZ;
	}

	public Vec3 getCenter() {
		return new Vec3((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
	}

	public double get(Vec3.Axis axis, boolean max) {
		return switch (axis) {
			case X -> max ? maxX : minX;
			case Y -> max ? maxY : minY;
			case Z -> max ? maxZ : minZ;
		};
	}
}
