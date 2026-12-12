package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

/**
 * Coordinates of one map cell (build-state-machine.md §1). Map pixel {@code (px, py)}, px 0..127 west to east, py -1..127
 * north to south (row -1 is the strip north of the map); planner level 0..3 is surface Y {@code G-1 .. G+2}.
 * Standing row {@code k} (0..255) puts the feet in block {@code (centerX, *, centerZ - 64 + k)}.
 * <p>
 * With {@code airplace} the platform's floor (any block: grass, glass, sea lantern...) is never touched: it lies at
 * {@code G-2}, the bot walks on it (feet at {@code G-1}), levels 0..3 are the four blocks above it, and a column nobody
 * built is empty (planner level -1). Without, the floor is the ground at {@code G} (level 1), dug into for level 0.
 */
public record Cell(int a, int b, int groundY, boolean airplace) {
	public Cell(int a, int b, int groundY) {
		this(a, b, groundY, false);
	}

	public int centerX() { return 128 * a; }
	public int centerZ() { return 128 * b; }
	public int blockX(int px) { return centerX() - 64 + px; }
	public int blockZ(int py) { return centerZ() - 64 + py; }
	public int pixelX(int blockX) { return blockX - centerX() + 64; }
	public int pixelY(int blockZ) { return blockZ - centerZ() + 64; }
	/** World Y of the surface block for a planner level (0 = G-1, a hole; 1 = G; 2 = G+1; 3 = G+2). */
	public int surfaceY(int level) { return groundY - 1 + level; }
	public int level(int surfaceY) { return surfaceY - groundY + 1; }
	/** The block holding the surface of pixel (px, py) at a level. */
	public BlockPos surface(int px, int py, int level) { return new BlockPos(blockX(px), surfaceY(level), blockZ(py)); }
	/** Feet block for standing row k (on the floor: feet at G+1, or at G-1 with airplace). */
	public BlockPos standing(int k) { return new BlockPos(centerX(), airplace ? groundY - 1 : groundY + 1, blockZ(k)); }
	/** The lowest level a column can have: -1 (empty, on the floor) with airplace, 1 (the ground) otherwise. */
	public int floorLevel() { return airplace ? -1 : 1; }
	/** True when the block column (x, z) is in the sampled area: map rows -1..127, columns 0..127. */
	public boolean sampled(int x, int z) {
		int px = pixelX(x), py = pixelY(z);
		return px >= 0 && px < 128 && py >= -1 && py < 128;
	}
	/** True when (x, z) is inside the map cell (where an empty map binds to this cell). */
	public boolean inside(int x, int z) {
		int px = pixelX(x), py = pixelY(z);
		return px >= 0 && px < 128 && py >= 0 && py < 128;
	}
	/** The safe spot (§6.5): the lane, 20 blocks south of the map's south edge. */
	public BlockPos safeSpot() { return standing(128 + 20); }
}
