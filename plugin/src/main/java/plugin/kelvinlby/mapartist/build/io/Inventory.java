package plugin.kelvinlby.mapartist.build.io;

import java.util.Map;

/**
 * The bot's own inventory, read from ZenithProxy's inventory cache (container 0, slots 9..45; 36..44 hotbar, 45 offhand).
 * Layout (build-state-machine.md §3): hotbar 0 pickaxe, 1..3 optional tools, 7 food, 8 the map, offhand totem.
 * Moves within the inventory go through {@link Containers#arrange}.
 */
public final class Inventory {
	public static final int PICKAXE = 36, FOOD = 43, MAP = 44, OFFHAND = 45;

	private Inventory() {}

	/** Building blocks carried (everything but the protected layout items), item id -> count. */
	public static Map<String, Integer> blocks() { throw new UnsupportedOperationException("TODO io"); }

	public static int count(String itemId) { throw new UnsupportedOperationException("TODO io"); }

	/** Slots free for blocks (33 minus used, minus optional tools/spares). */
	public static int freeBlockSlots() { throw new UnsupportedOperationException("TODO io"); }

	/** Durability left on the pickaxe in hotbar 0, or -1 when there is none. */
	public static int toolDurability() { throw new UnsupportedOperationException("TODO io"); }

	public static boolean toolHasMending() { throw new UnsupportedOperationException("TODO io"); }

	public static boolean totemInOffhand() { throw new UnsupportedOperationException("TODO io"); }

	/** Food items in the food slot. */
	public static int food() { throw new UnsupportedOperationException("TODO io"); }

	/** Nutrition of one item in the food slot, 0 when empty. */
	public static int foodNutrition() { throw new UnsupportedOperationException("TODO io"); }

	/** True for item ids I7 protects: the map, tools, food, totems. Never deposited. */
	public static boolean protectedItem(String itemId) { throw new UnsupportedOperationException("TODO io"); }

	public static plugin.kelvinlby.mapartist.build.TaskRunner.InventoryStatus summary() { throw new UnsupportedOperationException("TODO io"); }
}
