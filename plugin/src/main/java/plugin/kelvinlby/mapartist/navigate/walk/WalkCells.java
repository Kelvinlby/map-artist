package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.block.FluidState;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Mth;

import java.util.Set;

/**
 * The walking planner's reading of the blocks: where the feet rest in a block cell, how much room there is above them
 * (which decides standing, crouching or crawling), what must never be walked into or onto, and whether a swept box is
 * clear. A node is a cell the feet are in: {@code y} is the feet's height rounded half down ({@code floor(feet + 0.5)}
 * a hair under), so a bottom slab at {@code y} or soul sand under {@code y} both put the feet in node {@code y}.
 *
 * <p>One instance per planning round (it caches cells); the executor makes its own to check the path ahead.
 */
public final class WalkCells {
	/** The player's footprint in a cell when standing in its middle. */
	private static final double FOOT_MIN = 0.5 - WalkPhysics.WIDTH / 2, FOOT_MAX = 0.5 + WalkPhysics.WIDTH / 2;
	/** How far above the feet room is measured: enough for the head of a jump up two blocks on Jump Boost (1.8 + 2.4). */
	static final double MAX_ROOM = 4.2;

	final BlockSource world;
	private final Set<Block> forbidden;
	private final Long2ObjectOpenHashMap<Cell> cache = new Long2ObjectOpenHashMap<>();

	/**
	 * A node's cell.
	 *
	 * @param feet    where the feet rest (NaN: nothing to stand on, the cell is blocked, or not loaded)
	 * @param climb   a climbable block (ladder, vines...) at the feet: held there with no floor
	 * @param room    free height over the feet in the footprint, up to {@link #MAX_ROOM}
	 * @param bad     a forbidden or dangerous block in the body or underfoot
	 * @param open    nothing solid in the cell at all (it can be fallen or jumped through)
	 * @param known   the chunk is loaded
	 * @param floorY  the block the feet rest on
	 * @param slow    how many times longer than plain ground it takes to cross (soul sand, honey: 2.5)
	 * @param water   still water at the feet with the head out of it: waded (with a floor) or swum at the surface (without)
	 */
	public record Cell(double feet, boolean climb, double room, boolean bad, boolean open, boolean known, int floorY, double slow, boolean water) {
		static final Cell UNKNOWN = new Cell(Double.NaN, false, 0, true, false, false, 0, 1, false);

		/** Whether the feet can rest here in some pose: standing, crouching or crawling. */
		public boolean usable() {
			return known && !bad && !Double.isNaN(feet) && room >= WalkPhysics.Pose.CRAWLING.height;
		}

		public boolean stand() {
			return usable() && room >= WalkPhysics.Pose.STANDING.height;
		}

		/** Room to stand or crouch: entered on foot. */
		public boolean upright() {
			return usable() && room >= WalkPhysics.Pose.CROUCHING.height;
		}

		public boolean crouch() {
			return upright() && room < WalkPhysics.Pose.STANDING.height;
		}

		public boolean crawlOnly() {
			return usable() && room < WalkPhysics.Pose.CROUCHING.height;
		}
	}

	public WalkCells(BlockSource world, Set<Block> forbidden) {
		this.world = world;
		this.forbidden = forbidden;
	}

	public Cell cell(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		Cell c = cache.get(key);
		if (c == null) {
			c = compute(x, y, z);
			cache.put(key, c);
		}
		return c;
	}

	/** Forgets every cell (blocks changed since). */
	public void clear() {
		cache.clear();
	}

	private Cell compute(int x, int y, int z) {
		int s0 = world.state(x, y, z), s1 = world.state(x, y - 1, z);
		if (s0 < 0 || s1 < 0) return Cell.UNKNOWN;
		// Shapes as a body standing in the cell (feet at its base, not sneaking) meets them: what matters for scaffolding.
		double top0 = top(s0, x, y, z, y);
		boolean open = top0 < 0 && WalkPhysics.boxes(s0, x, y, z, y, false).isEmpty();
		double feet = Double.NaN;
		int floorY = y - 1;
		boolean climb = WalkPhysics.climbable(world, x, y, z);
		if (top0 > 0.5) return new Cell(Double.NaN, climb, 0, isBad(s0, true), false, true, y, 1, false);
		if (top0 >= 0) {
			feet = y + top0;
			floorY = y;
		} else {
			double top1 = top(s1, x, y - 1, z, y);
			if (top1 > 0.5) feet = y - 1 + top1;
			else if (climb) feet = y;
		}
		// Water at the feet and none over it: waded on the floor under it, or - with none - swum at its surface.
		boolean water = isWater(s0) && !isWater(world.state(x, y + 1, z));
		if (water && Double.isNaN(feet)) feet = y;
		if (Double.isNaN(feet)) {
			// Nothing to stand on: only whether it can be passed through matters, and what is in it.
			return new Cell(Double.NaN, false, roomAbove(x, y, z, y), isBad(s0, true), open, true, floorY, 1, false);
		}
		double room = roomAbove(x, y, z, feet);
		boolean bad = isBad(world.state(x, floorY, z), false) || isBad(s0, true);
		// Crouching on scaffolding is sneaking, and sneaking sinks through it: no low ceiling over it is walkable.
		if (room < WalkPhysics.Pose.STANDING.height && WalkPhysics.isScaffolding(world, x, floorY, z)) bad = true;
		for (int cy = y + 1; cy <= Mth.floor(feet + Math.min(room, WalkPhysics.Pose.STANDING.height) - 1.0E-6) && !bad; cy++) {
			int s = world.state(x, cy, z);
			bad = s < 0 || isBad(s, true) || States.hasFluid(s); // Never the head under water
		}
		int floor = world.state(x, floorY, z);
		float multiplier = States.speedFactor(s0) != 1.0F ? States.speedFactor(s0) : floor >= 0 ? States.speedFactor(floor) : 1.0F;
		return new Cell(feet, climb, room, bad, open, true, floorY, 1 / Math.max(0.3, multiplier), water);
	}

	/** Free height over {@code feet} in the footprint of column {@code x, z}, up to {@link #MAX_ROOM}. */
	double roomAbove(int x, int y, int z, double feet) {
		double ceiling = feet + MAX_ROOM;
		for (int cy = Mth.floor(feet) - 1; cy <= Mth.floor(feet + MAX_ROOM); cy++) {
			int s = world.state(x, cy, z);
			if (s < 0) return 0;
			for (AABB b : WalkPhysics.boxes(s, x, cy, z, feet, false)) {
				if (!inFootprint(b) || b.maxY() + cy <= feet + 1.0E-7) continue;
				ceiling = Math.min(ceiling, b.minY() + cy);
			}
		}
		return Math.max(0, ceiling - feet);
	}

	/** The highest top of the block's shape inside the footprint, -1 when none reaches into it. */
	private static double top(int s, int x, int y, int z, double feet) {
		double top = -1;
		for (AABB b : WalkPhysics.boxes(s, x, y, z, feet, false)) {
			if (inFootprint(b)) top = Math.max(top, b.maxY());
		}
		return top;
	}

	private static boolean inFootprint(AABB b) {
		return b.maxX() > FOOT_MIN && b.minX() < FOOT_MAX && b.maxZ() > FOOT_MIN && b.minZ() < FOOT_MAX;
	}

	/**
	 * Whether a block is never to be walked into ({@code body}) or onto: the avoid list (a fluid's block standing for all of
	 * it), any fluid but water (and never a falling column), and what hurts, traps or teleports.
	 */
	public boolean isBad(int s, boolean body) {
		if (s < 0) return true;
		Block block = States.block(s);
		FluidState fluid = States.fluid(s);
		if (forbidden.contains(block)) return true;
		if (fluid != null && forbidden.contains(fluid.water() ? BlockRegistry.WATER : BlockRegistry.LAVA)) return true;
		if (fluid != null && (!fluid.water() || fluid.falling())) return true;
		var tags = block.blockTags();
		if (tags.contains(BlockTags.FIRE) || tags.contains(BlockTags.CAMPFIRES) || block == BlockRegistry.CACTUS
			|| block == BlockRegistry.MAGMA_BLOCK || block == BlockRegistry.SWEET_BERRY_BUSH || block == BlockRegistry.COBWEB
			|| block == BlockRegistry.POWDER_SNOW || block == BlockRegistry.WITHER_ROSE || block == BlockRegistry.NETHER_PORTAL
			|| block == BlockRegistry.END_PORTAL || block == BlockRegistry.END_GATEWAY) return true;
		return !body && block == BlockRegistry.POINTED_DRIPSTONE;
	}

	/**
	 * A cell a swimmer passes under water: water a walk may enter, nothing in the way of the 0.6-high swimming box at its
	 * base, and the head not out of it - more water over it, or a block (a 1-high gap under water is swum through). Water
	 * with open air over it is the surface: waded or paddled as a cell on foot ({@link Cell#water}).
	 */
	public boolean submerged(int x, int y, int z) {
		int s = world.state(x, y, z), above = world.state(x, y + 1, z);
		if (s < 0 || above < 0 || !isWater(s) || isBad(s, true)) return false;
		if (!WalkPhysics.empty(world, body(x, z, y, WalkPhysics.Pose.CRAWLING.height).deflate(1.0E-7))) return false;
		if (isWater(above)) return true;
		return !WalkPhysics.boxes(above, x, y + 1, z).isEmpty();
	}

	/** Water a walk may enter: a source, waterlogged block or current, not on the avoid list, never falling. */
	public boolean isWater(int s) {
		FluidState fluid = States.fluid(s);
		return fluid != null && fluid.water() && !fluid.falling() && !forbidden.contains(BlockRegistry.WATER) && !forbidden.contains(States.block(s));
	}

	/** Whether no block (or unloaded chunk) overlaps the box. */
	public boolean clear(AABB box) {
		return WalkPhysics.empty(world, box);
	}

	/** Whether no cell the box touches holds anything bad to be in ({@link #isBad}). */
	public boolean harmless(AABB box) {
		for (int x = Mth.floor(box.minX()); x <= Mth.floor(box.maxX() - 1.0E-7); x++) {
			for (int z = Mth.floor(box.minZ()); z <= Mth.floor(box.maxZ() - 1.0E-7); z++) {
				for (int y = Mth.floor(box.minY()); y <= Mth.floor(box.maxY() - 1.0E-7); y++) {
					if (isBad(world.state(x, y, z), true)) return false;
				}
			}
		}
		return true;
	}

	/** The body's box standing in the middle of a cell at {@code feet}, {@code height} tall. */
	public static AABB body(int x, int z, double feet, double height) {
		return new AABB(x + FOOT_MIN, feet, z + FOOT_MIN, x + FOOT_MAX, feet + height, z + FOOT_MAX);
	}

	/** The box swept by the body from the middle of one cell to the middle of the next, at {@code feet}, {@code height} tall. */
	public static AABB sweep(int x0, int z0, int x1, int z1, double feet, double height) {
		return new AABB(Math.min(x0, x1) + FOOT_MIN, feet + 1.0E-4, Math.min(z0, z1) + FOOT_MIN,
			Math.max(x0, x1) + FOOT_MAX, feet + height, Math.max(z0, z1) + FOOT_MAX);
	}

	// Blocks the walk handles

	/** A trapdoor a hand can open: anything but iron. Only a bottom-half one squeezes a player into a crawl when closed overhead. */
	public static boolean handTrapdoor(int s) {
		return States.trapdoor(s) && !States.is(s, BlockRegistry.IRON_TRAPDOOR) && States.bottomHalf(s);
	}

	/** A block a hand clicks open or shut: a door but iron, any fence gate, a trapdoor but iron. */
	public static boolean openable(int s) {
		if (s < 0) return false;
		return States.door(s) && !States.is(s, BlockRegistry.IRON_DOOR) || States.fenceGate(s)
			|| States.trapdoor(s) && !States.is(s, BlockRegistry.IRON_TRAPDOOR);
	}

	/** Whether a block can be mined on the way: breakable, not on the avoid list, and not holding back a fluid or a fall. */
	public boolean mineable(int x, int y, int z) {
		int s = world.state(x, y, z);
		if (s < 0) return false;
		if (States.isAir(s)) return true;
		if (States.destroySpeed(s) < 0 || States.hasFluid(s) || isBad(s, false) || forbidden.contains(States.block(s))) return false;
		if (States.blockEntity(s)) return false; // Chests, shulkers, beds...: never broken for a path
		// A fluid next to it would pour in; a falling block above would drop in.
		for (int[] d : NEIGHBORS) {
			int n = world.state(x + d[0], y + d[1], z + d[2]);
			if (n < 0 || States.hasFluid(n)) return false;
		}
		int above = world.state(x, y + 1, z);
		return above >= 0 && !States.fallingBlock(above);
	}

	private static final int[][] NEIGHBORS = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};

	/** Whether a block can be placed into the cell: air or something replaceable (grass, snow layer...), no fluid. */
	public boolean placeable(int x, int y, int z) {
		int s = world.state(x, y, z);
		return s >= 0 && States.replaceable(s) && !States.hasFluid(s) && !forbidden.contains(States.block(s));
	}

	/** Whether a block's face can be clicked to place against: a full solid cube that opens nothing on a click. */
	public boolean solidFace(int x, int y, int z) {
		int s = world.state(x, y, z);
		return s >= 0 && !States.isAir(s) && States.fullBlock(s) && !States.clickable(s) && !isBad(s, false);
	}
}
