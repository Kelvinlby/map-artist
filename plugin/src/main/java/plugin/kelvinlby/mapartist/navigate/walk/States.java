package plugin.kelvinlby.mapartist.navigate.walk;

import com.zenith.feature.player.World;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockOffsetType;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.block.CollisionBox;
import com.zenith.mc.block.FluidState;
import com.zenith.mc.block.LocalizedCollisionBox;
import com.zenith.mc.block.properties.DoubleBlockHalf;
import com.zenith.mc.block.properties.Half;
import com.zenith.mc.block.properties.api.BlockStateProperties;
import com.zenith.mc.block.properties.api.Property;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static com.zenith.Globals.BLOCK_DATA;

/**
 * What the walker knows about a block state, by ZenithProxy's state id: its collision boxes, fluid, movement factors and
 * the few properties the walk reads or flips (doors, gates, trapdoors, scaffolding). Stands in for Minecraft's
 * {@code BlockState} in Singularity's walker; every method is safe to call from any thread.
 *
 * <p>A block source answers {@link #UNKNOWN} where the chunk is not loaded.
 */
public final class States {
	/** No state: the chunk is not loaded. */
	public static final int UNKNOWN = -1;
	public static final int AIR = BlockRegistry.AIR.minStateId();
	/** What the planner pretends a placed scaffold block is. */
	public static final int STONE = BlockRegistry.STONE.minStateId();

	private States() {
	}

	private static final AtomicReferenceArray<List<AABB>> BOXES = new AtomicReferenceArray<>(BLOCK_DATA.blockStateRegistrySize() + 1);

	public static Block block(int state) {
		Block b = BLOCK_DATA.getBlockDataFromBlockStateId(state);
		return b == null ? BlockRegistry.AIR : b;
	}

	public static boolean is(int state, Block block) {
		return state >= block.minStateId() && state <= block.maxStateId();
	}

	public static boolean tagged(int state, BlockTags tag) {
		return state >= 0 && block(state).blockTags().contains(tag);
	}

	public static boolean isAir(int state) {
		return state >= 0 && block(state).isAir();
	}

	// Shape

	/** The state's collision boxes relative to the block's corner; blocks with a random offset (bamboo...) worked out at x, y, z. */
	public static List<AABB> boxes(int state, int x, int y, int z) {
		if (state < 0) return List.of();
		Block block = block(state);
		if (block.isAir()) return List.of();
		if (block.offsetType() != BlockOffsetType.NONE) {
			List<AABB> out = new ArrayList<>();
			for (LocalizedCollisionBox b : BLOCK_DATA.localizeCollisionBoxes(BLOCK_DATA.getCollisionBoxesFromBlockStateId(state), block, x, y, z)) {
				out.add(new AABB(b.minX() - x, b.minY() - y, b.minZ() - z, b.maxX() - x, b.maxY() - y, b.maxZ() - z));
			}
			return out;
		}
		List<AABB> boxes = state < BOXES.length() ? BOXES.get(state) : null;
		if (boxes == null) {
			List<AABB> out = new ArrayList<>();
			for (CollisionBox b : BLOCK_DATA.getCollisionBoxesFromBlockStateId(state)) out.add(new AABB(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()));
			boxes = List.copyOf(out);
			if (state < BOXES.length()) BOXES.set(state, boxes);
		}
		return boxes;
	}

	public static boolean fullBlock(int state) {
		return state >= 0 && BLOCK_DATA.isShapeFullBlock(state);
	}

	/** Whether the shape covers the whole face toward {@code side} (one box spanning it: vanilla's full blocks, slabs' bottoms...). */
	public static boolean faceFull(int state, int x, int y, int z, Direction side) {
		for (AABB b : boxes(state, x, y, z)) {
			boolean spans = switch (side) {
				case UP, DOWN -> b.minX() <= 0 && b.maxX() >= 1 && b.minZ() <= 0 && b.maxZ() >= 1;
				case NORTH, SOUTH -> b.minX() <= 0 && b.maxX() >= 1 && b.minY() <= 0 && b.maxY() >= 1;
				case WEST, EAST -> b.minY() <= 0 && b.maxY() >= 1 && b.minZ() <= 0 && b.maxZ() >= 1;
			};
			boolean touches = switch (side) {
				case DOWN -> b.minY() <= 0;
				case UP -> b.maxY() >= 1;
				case NORTH -> b.minZ() <= 0;
				case SOUTH -> b.maxZ() >= 1;
				case WEST -> b.minX() <= 0;
				case EAST -> b.maxX() >= 1;
			};
			if (spans && touches) return true;
		}
		return false;
	}

	// Fluids

	/** The fluid in the state (waterlogged blocks included), null when none. */
	public static FluidState fluid(int state) {
		return state < 0 ? null : BLOCK_DATA.getFluidState(state);
	}

	public static boolean hasFluid(int state) {
		return fluid(state) != null;
	}

	public static boolean water(int state) {
		FluidState f = fluid(state);
		return f != null && f.water();
	}

	public static boolean lava(int state) {
		FluidState f = fluid(state);
		return f != null && f.lava();
	}

	public static boolean falling(FluidState f) {
		return f != null && f.falling();
	}

	/** FluidState.getOwnHeight: its amount / 9 (a source 8/9), 0 without fluid. */
	public static float ownHeight(FluidState f) {
		return f == null ? 0 : f.amount() / 9.0F;
	}

	// Movement

	public static float friction(int state) {
		return state < 0 ? 0.6F : block(state).friction();
	}

	public static float speedFactor(int state) {
		return state < 0 ? 1.0F : block(state).speedFactor();
	}

	public static float jumpFactor(int state) {
		return state < 0 ? 1.0F : block(state).jumpFactor();
	}

	/** How much of a fall a landing turns back up: slime 1, beds 0.75 (Block.getBounceRestitution), 0 for the rest. */
	public static double bounceRestitution(int state) {
		if (is(state, BlockRegistry.SLIME_BLOCK)) return 1.0;
		return tagged(state, BlockTags.BEDS) ? 0.75 : 0;
	}

	public static boolean climbableTag(int state) {
		return tagged(state, BlockTags.CLIMBABLE);
	}

	// Breaking and placing

	public static boolean replaceable(int state) {
		return state >= 0 && block(state).replaceable();
	}

	public static float destroySpeed(int state) {
		return state < 0 ? -1 : block(state).destroySpeed();
	}

	public static boolean blockEntity(int state) {
		return state >= 0 && block(state).blockEntityType() != null;
	}

	public static boolean fallingBlock(int state) {
		return state >= 0 && block(state).fallingBlock();
	}

	/**
	 * Blocks a right click opens or works rather than placing against: containers and other block entities, doors, gates,
	 * trapdoors, buttons, levers and the like (Singularity's {@code WorldQuery.clickable}).
	 */
	public static boolean clickable(int state) {
		if (state < 0) return false;
		Block b = block(state);
		if (b.blockEntityType() != null) return true;
		var tags = b.blockTags();
		if (tags.contains(BlockTags.DOORS) || tags.contains(BlockTags.FENCE_GATES) || tags.contains(BlockTags.TRAPDOORS)
			|| tags.contains(BlockTags.BUTTONS) || tags.contains(BlockTags.BEDS) || tags.contains(BlockTags.ANVIL)) return true;
		String n = b.name();
		return n.equals("crafting_table") || n.equals("lever") || n.equals("repeater") || n.equals("comparator") || n.equals("note_block")
			|| n.equals("cartography_table") || n.equals("loom") || n.equals("stonecutter") || n.equals("grindstone") || n.equals("smithing_table")
			|| n.equals("respawn_anchor") || n.equals("cake") || n.endsWith("_cake") || n.equals("daylight_detector") || n.equals("redstone_wire");
	}

	// Properties

	public static <T extends Comparable<T>> T get(int state, Property<T> property) {
		return state < 0 ? null : World.getBlockStateProperty(block(state), state, property);
	}

	public static boolean has(int state, Property<?> property) {
		return state >= 0 && World.hasBlockStateProperty(block(state), property);
	}

	/** The state with a property changed, or the state itself where it has no such property. */
	public static <T extends Comparable<T>> int with(int state, Property<T> property, T value) {
		if (!has(state, property)) return state;
		var changed = new com.zenith.mc.block.BlockState(block(state), state, 0, 0, 0).withPropertyValue(property, value);
		return changed == null ? state : changed.id();
	}

	public static boolean open(int state) {
		return Boolean.TRUE.equals(get(state, BlockStateProperties.OPEN));
	}

	public static boolean door(int state) {
		return tagged(state, BlockTags.DOORS);
	}

	public static boolean trapdoor(int state) {
		return tagged(state, BlockTags.TRAPDOORS);
	}

	public static boolean fenceGate(int state) {
		return tagged(state, BlockTags.FENCE_GATES);
	}

	public static boolean upperDoor(int state) {
		return door(state) && get(state, BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER;
	}

	public static boolean lowerDoor(int state) {
		return door(state) && get(state, BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER;
	}

	public static boolean bottomHalf(int state) {
		return get(state, BlockStateProperties.HALF) == Half.BOTTOM;
	}

	public static Direction facing(int state) {
		var d = get(state, BlockStateProperties.HORIZONTAL_FACING);
		return d == null ? null : Direction.of(d);
	}

	/** A state of a trapdoor block: facing, bottom half, open or shut. */
	public static int trapdoorState(Block block, Direction facing, boolean open) {
		int s = block.minStateId();
		s = with(s, BlockStateProperties.HORIZONTAL_FACING, facing.zenith());
		s = with(s, BlockStateProperties.HALF, Half.BOTTOM);
		s = with(s, BlockStateProperties.OPEN, open);
		s = with(s, BlockStateProperties.WATERLOGGED, false);
		return s;
	}

	public static String name(int state) {
		return state < 0 ? "unknown" : block(state).name();
	}
}
