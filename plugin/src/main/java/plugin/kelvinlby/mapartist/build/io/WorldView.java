package plugin.kelvinlby.mapartist.build.io;

import com.zenith.cache.data.entity.Entity;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockTags;
import com.zenith.mc.block.FluidState;
import com.zenith.mc.block.properties.BedPart;
import com.zenith.mc.block.properties.api.BlockStateProperties;
import org.geysermc.mcprotocollib.protocol.data.game.entity.metadata.MetadataTypes;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.plan.Surface;
import plugin.kelvinlby.mapartist.build.plan.SurfaceView;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.walk.States;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;

/**
 * Block states near the bot from ZenithProxy's chunk cache, read with map surface semantics (build-state-machine.md
 * §5.4, the rules of {@code MapItem.update}): surface = the top block whose map color is not NONE, searched down from
 * {@code G+4} to {@code G-1}; a block holding a fluid whose top face is not sturdy counts as the fluid's color.
 * <p>
 * Below {@code G-1} the search goes on down to {@code G-17} so a deep hole reports its real level (below 0); a column
 * with nothing visible down to there reports that level with color 0. Map color is a function of the block state
 * (map-color-table.md §3): ZenithProxy's per-block {@code mapColorId} plus the 30 state-dependent blocks (log axis, bed
 * part, wheat age, waterlogged barrier/light), which are encoded here.
 */
public final class WorldView implements SurfaceView {
	public static final int WATER = 12, FIRE = 4, WOOL = 3, NONE = 0;
	/** How far below G-1 the surface search goes on. */
	static final int DEEP = 16;

	/** Logs with different top (axis=y) and side colors: name -> {top, side}. */
	private static final Map<String, int[]> LOGS = Map.ofEntries(
		Map.entry("acacia_log", new int[]{15, 11}),
		Map.entry("bamboo_block", new int[]{18, 7}),
		Map.entry("birch_log", new int[]{2, 14}),
		Map.entry("cherry_log", new int[]{36, 43}),
		Map.entry("jungle_log", new int[]{10, 34}),
		Map.entry("mangrove_log", new int[]{28, 34}),
		Map.entry("oak_log", new int[]{13, 34}),
		Map.entry("pale_oak_log", new int[]{14, 11}),
		Map.entry("poplar_log", new int[]{22, 34}),
		Map.entry("spruce_log", new int[]{34, 26}),
		Map.entry("stripped_cherry_log", new int[]{36, 42}));
	/** Bed foot colors by dye (the head half is WOOL). */
	private static final Map<String, Integer> BEDS = Map.ofEntries(
		Map.entry("white_bed", 8), Map.entry("orange_bed", 15), Map.entry("magenta_bed", 16), Map.entry("light_blue_bed", 17),
		Map.entry("yellow_bed", 18), Map.entry("lime_bed", 19), Map.entry("pink_bed", 20), Map.entry("gray_bed", 21),
		Map.entry("light_gray_bed", 22), Map.entry("cyan_bed", 23), Map.entry("purple_bed", 24), Map.entry("blue_bed", 25),
		Map.entry("brown_bed", 26), Map.entry("green_bed", 27), Map.entry("red_bed", 28), Map.entry("black_bed", 29));

	private final Cell cell;

	public WorldView(Cell cell) {
		this.cell = cell;
	}

	public Cell cell() {
		return cell;
	}

	@Override
	public Surface at(int px, int py) {
		int x = cell.blockX(px), z = cell.blockZ(py);
		WalkWorld w = WalkWorld.current();
		if (!w.loaded(x, z)) return null;
		int g = cell.groundY();
		// with airplace only levels 0..: the floor and whatever lies below it are not the column
		int bottom = cell.airplace() ? g - 1 : Math.max(w.bottomY(), g - 1 - DEEP);
		for (int y = g + 4; y >= bottom; y--) {
			int s = w.state(x, y, z);
			if (s == States.UNKNOWN) return null;
			int color = color(s);
			if (color == NONE) continue;
			FluidState f = States.fluid(s);
			if (f != null && !sturdyTop(s, x, y, z)) color = f.lava() ? FIRE : WATER;
			return new Surface(cell.level(y), color, stack(w, x, z, g - 1, y));
		}
		return new Surface(cell.airplace() ? -1 : cell.level(bottom), NONE, List.of());
	}

	/** Item ids of the blocks from {@code fromY} up to {@code toY}, bottom to top; {@code minecraft:air} for air. */
	private static List<String> stack(WalkWorld w, int x, int z, int fromY, int toY) {
		if (toY < fromY) return List.of();
		List<String> out = new ArrayList<>(toY - fromY + 1);
		for (int y = fromY; y <= toY; y++) {
			Block b = States.block(w.state(x, y, z));
			String item = b.isAir() ? "minecraft:air" : Items.itemOfBlock(b);
			out.add(item != null ? item : "minecraft:" + b.name());
		}
		return out;
	}

	public boolean loaded(int x, int z) {
		return WalkWorld.current().loaded(x, z);
	}

	/** The map color id of a block state (0 = NONE, -1 for an unknown state). */
	public static int color(int state) {
		if (state < 0) return -1;
		Block b = States.block(state);
		String n = b.name();
		int[] log = LOGS.get(n);
		if (log != null) {
			var axis = States.get(state, BlockStateProperties.AXIS);
			return axis == null || axis == com.zenith.mc.block.Direction.Axis.Y ? log[0] : log[1];
		}
		Integer bed = BEDS.get(n);
		if (bed != null) return States.get(state, BlockStateProperties.BED_PART) == BedPart.HEAD ? WOOL : bed;
		if (n.equals("wheat")) {
			Integer age = States.get(state, BlockStateProperties.AGE_7);
			return age != null && age >= 6 ? 18 : 7;
		}
		if (n.equals("barrier") || n.equals("light")) return Boolean.TRUE.equals(States.get(state, BlockStateProperties.WATERLOGGED)) ? WATER : NONE;
		if (b.isAir()) return NONE;
		return b.mapColorId();
	}

	/** isFaceSturdy(UP), approximated by the collision shape covering the top face; leaves have an empty support shape. */
	static boolean sturdyTop(int state, int x, int y, int z) {
		if (States.tagged(state, BlockTags.LEAVES)) return false;
		return States.faceFull(state, x, y, z, Direction.UP);
	}

	/** The map color id the item's block gives when placed on the UP face (default state, logs axis=y), or null for a non-block. 0 = NONE. */
	public static Integer mapColor(String itemId) {
		Integer token = Items.tokenColor(itemId);
		if (token != null) return token;
		Block b = Items.block(itemId);
		if (b == null) return null;
		int[] log = LOGS.get(b.name());
		if (log != null) return log[0];
		Integer bed = BEDS.get(b.name());
		if (bed != null) return bed;
		if (b.name().equals("barrier") || b.name().equals("light") || b.isAir()) return NONE;
		return b.mapColorId();
	}

	/** Block id at a position ({@code minecraft:stone}), or null when not loaded. */
	public static String block(BlockPos pos) {
		int s = WalkWorld.current().state(pos.x(), pos.y(), pos.z());
		if (s == States.UNKNOWN) return null;
		return "minecraft:" + States.block(s).name();
	}

	/** The block state id at a position, or {@link States#UNKNOWN} when not loaded. */
	public static int state(BlockPos pos) {
		return WalkWorld.current().state(pos.x(), pos.y(), pos.z());
	}

	/** The lever's {@code powered} at pos, or null when there is no lever. */
	public static Boolean leverPowered(BlockPos pos) {
		int s = state(pos);
		if (s < 0 || !States.block(s).name().equals("lever")) return null;
		return States.get(s, BlockStateProperties.POWERED);
	}

	/** Item entities whose position is inside the box (inclusive block bounds), nearest to the bot first. */
	public static List<Drop> drops(BlockPos min, BlockPos max) {
		int x0 = Math.min(min.x(), max.x()), y0 = Math.min(min.y(), max.y()), z0 = Math.min(min.z(), max.z());
		int x1 = Math.max(min.x(), max.x()) + 1, y1 = Math.max(min.y(), max.y()) + 1, z1 = Math.max(min.z(), max.z()) + 1;
		List<Drop> out = new ArrayList<>();
		for (Entity e : CACHE.getEntityCache().getEntities().values()) {
			if (e == null || e.getEntityType() != EntityType.ITEM || e.isRemoved()) continue;
			double x = e.getX(), y = e.getY(), z = e.getZ();
			if (x < x0 || x >= x1 || y < y0 || y >= y1 || z < z0 || z >= z1) continue;
			ItemStack stack;
			try {
				stack = e.getMetadataValue(8, MetadataTypes.ITEM_STACK);
			} catch (RuntimeException ex) {
				stack = null;
			}
			String id = Items.id(stack);
			out.add(new Drop(e.getEntityId(), x, y, z, id, stack == null ? 0 : stack.getAmount()));
		}
		double bx = BOT.getX(), by = BOT.getY(), bz = BOT.getZ();
		out.sort(Comparator.comparingDouble(d -> (d.x - bx) * (d.x - bx) + (d.y - by) * (d.y - by) + (d.z - bz) * (d.z - bz)));
		return out;
	}

	/** An item entity; {@code item} is null (count 0) until its metadata has arrived. */
	public record Drop(int entityId, double x, double y, double z, String item, int count) {}
}
