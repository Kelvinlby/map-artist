package plugin.kelvinlby.mapartist.build.io;

import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.enchantment.EnchantmentData;
import com.zenith.mc.enchantment.EnchantmentRegistry;
import com.zenith.mc.item.ItemData;
import com.zenith.mc.item.ItemRegistry;
import com.zenith.mc.item.ItemTags;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentType;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponents;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.FoodProperties;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.ItemEnchantments;

/**
 * Item stacks and item ids ({@code minecraft:stone}) as the build sees them. Data components are read from the stack's
 * patch first, then the item's defaults (ZenithProxy's {@code ItemData.components()}), as vanilla does.
 */
public final class Items {
	private Items() {}

	public static final String FILLED_MAP = "minecraft:filled_map", TOTEM = "minecraft:totem_of_undying", SHEARS = "minecraft:shears",
		GLASS_PANE = "minecraft:glass_pane", MAP = "minecraft:map";

	public static boolean empty(ItemStack s) {
		return id(s) == null;
	}

	/** {@code minecraft:<name>}, or null for an empty stack or unknown id. */
	/** Prefix of a color token: {@code color:32} in a palette or restock chest key means any block of map color 32. */
	public static final String COLOR = "color:";
	/** The map colors the current task asks for by token only (any block of the color will do). */
	private static volatile java.util.Set<Integer> colorKeyed = java.util.Set.of();
	/** Items always counted as themselves (the filler, dirt), whatever their color. */
	private static volatile java.util.Set<String> exempt = java.util.Set.of();
	private static final java.util.Map<String, Integer> COLOR_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

	/** Sets the colors the current task asks for by token (from its palette's {@code color:N} values). */
	public static void colorKeyed(java.util.Collection<String> paletteValues, java.util.Collection<String> asThemselves) {
		exempt = java.util.Set.copyOf(asThemselves);
		java.util.Set<Integer> out = new java.util.HashSet<>();
		for (String v : paletteValues) {
			Integer c = tokenColor(v);
			if (c != null) out.add(c);
		}
		colorKeyed = java.util.Set.copyOf(out);
	}

	/** The color of a {@code color:N} token, or null when the id is not a token. */
	public static Integer tokenColor(String id) {
		if (id == null || !id.startsWith(COLOR)) return null;
		try {
			return Integer.parseInt(id.substring(COLOR.length()));
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * What an item counts as for the task: {@code color:N} for a block of a color the task asks for by token, else the
	 * item id itself. Inventory and chest counts, withdrawals, deposits and the block to place all compare keys.
	 */
	public static String key(String itemId) {
		if (itemId == null || colorKeyed.isEmpty() || itemId.startsWith(COLOR) || exempt.contains(itemId)) return itemId;
		Integer c = COLOR_CACHE.computeIfAbsent(itemId, id -> {
			Integer mc = WorldView.mapColor(id);
			return mc == null ? -1 : mc;
		});
		return c > 0 && colorKeyed.contains(c) ? COLOR + c : itemId;
	}

	/** The key of a stack's item, null when empty. */
	public static String key(ItemStack s) {
		return key(id(s));
	}

	public static String id(ItemStack s) {
		if (s == null || s.getAmount() <= 0) return null;
		ItemData d = ItemRegistry.REGISTRY.get(s.getId());
		if (d == null || d.name().equals("air")) return null;
		return "minecraft:" + d.name();
	}

	/** The registry name without namespace ({@code stone}). */
	public static String name(String itemId) {
		if (itemId == null) return null;
		int c = itemId.indexOf(':');
		return c < 0 ? itemId : itemId.substring(c + 1);
	}

	public static ItemData data(String itemId) {
		return itemId == null ? null : ItemRegistry.REGISTRY.get(name(itemId));
	}

	/** The block an item places (the block of the same name), or null. */
	public static Block block(String itemId) {
		String n = name(itemId);
		if (n == null || n.equals("air")) return null;
		return BlockRegistry.REGISTRY.get(n);
	}

	/** Item id of the item a block drops as itself (same name), or null when there is no such item. */
	public static String itemOfBlock(Block block) {
		if (block == null) return null;
		return ItemRegistry.REGISTRY.get(block.name()) != null ? "minecraft:" + block.name() : null;
	}

	public static <T> T component(ItemStack s, DataComponentType<T> type) {
		if (s == null) return null;
		DataComponents patch = s.getDataComponents();
		if (patch != null && patch.contains(type)) return patch.get(type);
		ItemData d = ItemRegistry.REGISTRY.get(s.getId());
		return d == null || d.components() == null ? null : d.components().get(type);
	}

	public static <T> T defaultComponent(String itemId, DataComponentType<T> type) {
		ItemData d = data(itemId);
		return d == null || d.components() == null ? null : d.components().get(type);
	}

	public static int maxStack(ItemStack s) {
		Integer m = component(s, DataComponentTypes.MAX_STACK_SIZE);
		return m == null || m <= 0 ? 64 : m;
	}

	public static int maxStack(String itemId) {
		Integer m = defaultComponent(itemId, DataComponentTypes.MAX_STACK_SIZE);
		return m == null || m <= 0 ? 64 : m;
	}

	/** Max damage, 0 for an item without durability. */
	public static int maxDamage(ItemStack s) {
		Integer m = component(s, DataComponentTypes.MAX_DAMAGE);
		return m == null ? 0 : m;
	}

	/** Uses left before the item breaks (max damage - damage), or -1 for an item without durability. */
	public static int durability(ItemStack s) {
		if (empty(s)) return -1;
		int max = maxDamage(s);
		if (max <= 0) return -1;
		Integer dmg = component(s, DataComponentTypes.DAMAGE);
		return max - (dmg == null ? 0 : dmg);
	}

	public static boolean mending(ItemStack s) {
		if (empty(s)) return false;
		ItemEnchantments e = component(s, DataComponentTypes.ENCHANTMENTS);
		if (e == null || e.getEnchantments() == null) return false;
		try {
			EnchantmentData m = EnchantmentRegistry.MENDING.get();
			if (m != null) return e.getEnchantments().containsKey(m.id());
		} catch (RuntimeException ignored) {
			// registry not received yet
		}
		return false;
	}

	/** Nutrition of one item, 0 for a non-food. */
	public static int nutrition(ItemStack s) {
		if (empty(s)) return 0;
		FoodProperties f = component(s, DataComponentTypes.FOOD);
		return f == null ? 0 : f.getNutrition();
	}

	public static boolean food(String itemId) {
		return defaultComponent(itemId, DataComponentTypes.FOOD) != null;
	}

	/** The {@code map_id} of a filled map, or null. */
	public static Integer mapId(ItemStack s) {
		if (empty(s) || !FILLED_MAP.equals(id(s))) return null;
		return component(s, DataComponentTypes.MAP_ID);
	}

	/** The stack's custom name (an anvil rename) as plain text, or null when it has none. */
	public static String customName(ItemStack s) {
		if (empty(s) || s.getDataComponents() == null || !s.getDataComponents().contains(DataComponentTypes.CUSTOM_NAME)) return null;
		var c = s.getDataComponents().get(DataComponentTypes.CUSTOM_NAME);
		return c == null ? null : com.zenith.util.ComponentSerializer.serializePlain(c);
	}

	public static boolean tagged(String itemId, ItemTags tag) {
		ItemData d = data(itemId);
		return d != null && d.itemTags() != null && d.itemTags().contains(tag);
	}

	public static boolean pickaxe(String itemId) {
		return tagged(itemId, ItemTags.PICKAXES);
	}

	public static boolean shovel(String itemId) {
		return tagged(itemId, ItemTags.SHOVELS);
	}

	public static boolean axe(String itemId) {
		return tagged(itemId, ItemTags.AXES);
	}

	/** Pickaxes, axes, shovels, hoes and shears. */
	public static boolean tool(String itemId) {
		return tagged(itemId, ItemTags.PICKAXES) || tagged(itemId, ItemTags.AXES) || tagged(itemId, ItemTags.SHOVELS)
			|| tagged(itemId, ItemTags.HOES) || SHEARS.equals(itemId);
	}

	public static boolean shulker(String itemId) {
		return tagged(itemId, ItemTags.SHULKER_BOXES);
	}
}
