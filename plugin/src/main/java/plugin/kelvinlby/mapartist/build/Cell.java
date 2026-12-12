package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

/**
 * Coordinates of one map cell (build-state-machine.md §1). Map pixel {@code (px, py)}, px 0..127 west to east, py -1..127
 * north to south (row -1 is the strip north of the map); planner level 0..3 is surface Y {@code G-1 .. G+2}.
 * Standing row {@code k} (0..255) puts the feet in block {@code (centerX, *, centerZ - 64 + k)}.
 * <p>
 * The floor (ground, or a platform of any block: grass, glass, sea lantern...) is at {@code G}, level 1; the bot walks
 * on it (feet at {@code G+1}). With {@code airplace} blocks are placed straight at their level, no supports; a floor of
 * map color NONE (glass) shows nothing, so its untouched columns are empty (planner level -1).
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
	/** Feet block for standing row k (on the floor, feet at G+1). */
	public BlockPos standing(int k) { return new BlockPos(centerX(), groundY + 1, blockZ(k)); }
	/** The level dead columns are mined down to: the floor. */
	public int floorLevel() { return 1; }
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
