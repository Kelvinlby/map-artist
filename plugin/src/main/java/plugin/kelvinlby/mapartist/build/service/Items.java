package plugin.kelvinlby.mapartist.build.service;

import com.zenith.cache.data.inventory.Container;
import com.zenith.mc.enchantment.EnchantmentData;
import com.zenith.mc.enchantment.EnchantmentRegistry;
import com.zenith.mc.food.FoodData;
import com.zenith.mc.food.FoodRegistry;
import com.zenith.mc.item.ItemData;
import com.zenith.mc.item.ItemRegistry;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponents;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.ItemEnchantments;
import plugin.kelvinlby.mapartist.interact.Hotbar;

import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import static com.zenith.Globals.CACHE;

/**
 * Item tests and stack data for the service layer. Item ids are namespaced ({@code minecraft:golden_carrot});
 * ZenithProxy's registries key them without the namespace.
 */
public final class Items {
	public static final String TOTEM = "minecraft:totem_of_undying";
	public static final String FILLED_MAP = "minecraft:filled_map";
	/** Supply name used when food runs out (any safe food will do). */
	public static final String FOOD = "food";
	/** Supply name used when no pickaxe is left. */
	public static final String PICKAXE = "pickaxe";

	private Items() {}

	private static String bare(String id) {
		return id == null ? null : id.startsWith("minecraft:") ? id.substring(10) : id;
	}

	/** Namespaced item id of a stack, or null when empty or unknown. */
	public static String id(ItemStack stack) {
		if (Hotbar.empty(stack)) return null;
		ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
		return data == null ? null : "minecraft:" + data.name();
	}

	/** Food data of an item id, or null when it is not food. */
	public static FoodData food(String id) {
		return id == null ? null : FoodRegistry.REGISTRY.get(bare(id));
	}

	/** Edible and safe (no poison, hunger, levitation...): what the bot may eat. */
	public static boolean isFood(String id) {
		FoodData f = food(id);
		return f != null && f.isSafeFood();
	}

	public static final Predicate<String> FOOD_TEST = Items::isFood;
	public static final Predicate<String> TOTEM_TEST = TOTEM::equals;
	public static final Predicate<String> PICKAXE_TEST = Items::isPickaxe;

	public static boolean isPickaxe(String id) {
		return id != null && id.endsWith("_pickaxe");
	}

	/** Nutrition of one item, 0 when it is not food. */
	public static int nutrition(String id) {
		FoodData f = food(id);
		return f == null ? 0 : Math.round(f.foodPoints());
	}

	private static Integer component(ItemStack stack, org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentType<Integer> type) {
		DataComponents patch = stack.getDataComponents();
		if (patch != null && patch.contains(type)) return patch.get(type);
		ItemData data = ItemRegistry.REGISTRY.get(stack.getId());
		if (data == null || data.components() == null) return null;
		return data.components().get(type);
	}

	/** Max durability, or -1 when the item takes no damage. */
	public static int maxDurability(ItemStack stack) {
		if (Hotbar.empty(stack)) return -1;
		Integer max = component(stack, DataComponentTypes.MAX_DAMAGE);
		return max == null || max <= 0 ? -1 : max;
	}

	/** Durability left, or -1 when the item takes no damage. */
	public static int durability(ItemStack stack) {
		int max = maxDurability(stack);
		if (max < 0) return -1;
		Integer damage = component(stack, DataComponentTypes.DAMAGE);
		return max - (damage == null ? 0 : damage);
	}

	/** Level of an enchantment on the stack (0 when absent). */
	public static int enchantment(ItemStack stack, Supplier<EnchantmentData> enchantment) {
		if (Hotbar.empty(stack)) return 0;
		ItemEnchantments e = stack.getDataComponents() == null ? null : stack.getDataComponents().get(DataComponentTypes.ENCHANTMENTS);
		if (e == null) return 0;
		EnchantmentData data;
		try {
			data = enchantment.get();
		} catch (RuntimeException ex) {
			return 0;
		}
		return data == null ? 0 : e.getEnchantments().getOrDefault(data.id(), 0);
	}

	public static int unbreaking(ItemStack stack) {
		return enchantment(stack, EnchantmentRegistry.UNBREAKING);
	}

	public static boolean mending(ItemStack stack) {
		return enchantment(stack, EnchantmentRegistry.MENDING) > 0;
	}

	/** The stack in a slot of the open container (not the player inventory), or null. */
	public static ItemStack openSlot(int slot) {
		try {
			Container c = CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
			if (c == null || slot < 0 || slot >= c.getSize()) return null;
			return c.getItemStack(slot);
		} catch (RuntimeException e) {
			return null;
		}
	}

	/**
	 * Ranking for {@code Containers.take}: candidates by durability left, mending ones first on a tie. The argument is
	 * read as a slot of the open container.
	 */
	public static final ToIntFunction<Integer> BEST_TOOL = slot -> {
		ItemStack s = openSlot(slot);
		int d = durability(s);
		return d < 0 ? 0 : d * 2 + (mending(s) ? 1 : 0);
	};

	/** Ranking for {@code Containers.take}: food by saturation, then nutrition. */
	public static final ToIntFunction<Integer> BEST_FOOD = slot -> {
		FoodData f = food(id(openSlot(slot)));
		return f == null || !f.isSafeFood() ? 0 : Math.round(f.saturation() * 100) * 100 + Math.round(f.foodPoints());
	};

	public static final ToIntFunction<Integer> ANY = slot -> 0;
}
