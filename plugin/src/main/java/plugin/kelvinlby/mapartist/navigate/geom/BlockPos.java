package plugin.kelvinlby.mapartist.navigate.geom;

/** A block position, as Minecraft's {@code BlockPos} (with its packed-long form). */
public record BlockPos(int x, int y, int z) {
	private static final int XZ_BITS = 26, Y_BITS = 12;
	private static final long XZ_MASK = (1L << XZ_BITS) - 1, Y_MASK = (1L << Y_BITS) - 1;
	private static final int X_SHIFT = Y_BITS + XZ_BITS, Z_SHIFT = Y_BITS;

	public static long asLong(int x, int y, int z) {
		return ((long) x & XZ_MASK) << X_SHIFT | ((long) z & XZ_MASK) << Z_SHIFT | (long) y & Y_MASK;
	}

	public static BlockPos of(long packed) {
		int x = (int) (packed << 64 - X_SHIFT - XZ_BITS >> 64 - XZ_BITS);
		int z = (int) (packed << 64 - Z_SHIFT - XZ_BITS >> 64 - XZ_BITS);
		int y = (int) (packed << 64 - Y_BITS >> 64 - Y_BITS);
		return new BlockPos(x, y, z);
	}

	public static BlockPos containing(double x, double y, double z) {
		return new BlockPos(Mth.floor(x), Mth.floor(y), Mth.floor(z));
	}

	public static BlockPos of(com.zenith.mc.block.BlockPos p) {
		return new BlockPos(p.x(), p.y(), p.z());
	}

	public com.zenith.mc.block.BlockPos zenith() {
		return new com.zenith.mc.block.BlockPos(x, y, z);
	}

	public int getX() {
		return x;
	}

	public int getY() {
		return y;
	}

	public int getZ() {
		return z;
	}

	public long asLong() {
		return asLong(x, y, z);
	}

	public BlockPos offset(int dx, int dy, int dz) {
		return new BlockPos(x + dx, y + dy, z + dz);
	}

	public BlockPos above() {
		return offset(0, 1, 0);
	}

	public BlockPos below() {
		return offset(0, -1, 0);
	}

	public BlockPos relative(Direction d) {
		return offset(d.getStepX(), d.getStepY(), d.getStepZ());
	}

	public BlockPos subtract(BlockPos o) {
		return new BlockPos(x - o.x, y - o.y, z - o.z);
	}

	public double distSqr(BlockPos o) {
		double dx = x - o.x, dy = y - o.y, dz = z - o.z;
		return dx * dx + dy * dy + dz * dz;
	}

	public String toShortString() {
		return x + ", " + y + ", " + z;
	}

	@Override
	public String toString() {
		return "[" + toShortString() + "]";
	}
}
