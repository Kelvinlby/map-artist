package plugin.kelvinlby.mapartist.build.io;

import com.zenith.Proxy;
import com.zenith.cache.data.inventory.Container;
import com.zenith.cache.data.inventory.InventoryCache;
import com.zenith.mc.item.ContainerTypeInfoRegistry;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.TaskRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.zenith.Globals.CACHE;

/**
 * The bot's own inventory, read from ZenithProxy's inventory cache (container 0, slots 9..45; 36..44 hotbar, 45 offhand).
 * Layout (build-state-machine.md §3): hotbar 0 pickaxe, 1..3 optional tools, 7 food, 8 the map, offhand totem.
 * Moves within the inventory go through {@link Containers#arrange}.
 * <p>
 * While a block container is open, ZenithProxy keeps the player's slots in the open container (its bottom 36 slots) and
 * copies them back to container 0 only on close; {@link #stack} reads them from wherever they are current.
 */
public final class Inventory {
	public static final int PICKAXE = 36, FOOD = 43, MAP = 44, OFFHAND = 45;
	/** First and last main-inventory slot, first hotbar slot. */
	public static final int MAIN_START = 9, MAIN_END = 35, HOTBAR = 36;

	private Inventory() {}

	/** The 33 block slots of §3: main inventory 9..35 and hotbar 1..6, main inventory first. */
	public static int[] blockSlots() {
		int[] s = new int[33];
		int n = 0;
		for (int i = MAIN_START; i <= MAIN_END; i++) s[n++] = i;
		for (int i = HOTBAR + 1; i <= HOTBAR + 6; i++) s[n++] = i;
		return s;
	}

	/** The stack in player slot 9..45 (null when empty), from the open container where that one holds it. */
	public static ItemStack stack(int slot) {
		InventoryCache ic = CACHE.getPlayerCache().getInventoryCache();
		if (slot >= MAIN_START && slot < OFFHAND) {
			int open = ic.getOpenContainerId();
			if (open != 0) {
				Container c = ic.getContainers().get(open);
				int top = topSlots(c);
				if (top >= 0) return clean(c.getItemStack(top + slot - MAIN_START));
			}
		}
		Container inv = ic.getPlayerInventory();
		if (inv == null || slot < 0 || slot >= inv.getSize()) return null;
		return clean(inv.getItemStack(slot));
	}

	/** Item id in a player slot, or null when empty. */
	public static String item(int slot) {
		return Items.id(stack(slot));
	}

	/**
	 * The open container's own slot count (its top part) when its bottom 36 slots are the player's, else -1 (no
	 * container, or one ZenithProxy does not know the layout of).
	 */
	static int topSlots(Container c) {
		if (c == null || c.getContainerId() == 0 || c.getType() == null) return -1;
		var info = ContainerTypeInfoRegistry.REGISTRY.get(c.getType());
		if (info == null || info.topSlots() + 36 != info.totalSlots()) return -1;
		return info.topSlots();
	}

	private static ItemStack clean(ItemStack s) {
		return Items.empty(s) ? null : s;
	}

	/** Building blocks carried (everything but the protected layout items), item id -> count. Slots 9..44. */
	public static Map<String, Integer> blocks() {
		Map<String, Integer> out = new TreeMap<>();
		for (int i = MAIN_START; i < OFFHAND; i++) {
			ItemStack s = stack(i);
			String id = Items.id(s);
			if (id == null || protectedItem(id) || Items.block(id) == null) continue;
			out.merge(id, s.getAmount(), Integer::sum);
		}
		return out;
	}

	/** Items of an id carried in slots 9..45. */
	public static int count(String itemId) {
		int n = 0;
		for (int i = MAIN_START; i <= OFFHAND; i++) {
			ItemStack s = stack(i);
			if (s != null && itemId.equals(Items.id(s))) n += s.getAmount();
		}
		return n;
	}

	/** Slots free for blocks (33 minus used, minus optional tools/spares): empty slots among {@link #blockSlots()}. */
	public static int freeBlockSlots() {
		int n = 0;
		for (int s : blockSlots()) if (stack(s) == null) n++;
		return n;
	}

	/** Durability left on the pickaxe in hotbar 0, or -1 when there is none. */
	public static int toolDurability() {
		ItemStack s = stack(PICKAXE);
		if (s == null || !Items.pickaxe(Items.id(s))) return -1;
		return Items.durability(s);
	}

	public static boolean toolHasMending() {
		ItemStack s = stack(PICKAXE);
		return s != null && Items.pickaxe(Items.id(s)) && Items.mending(s);
	}

	public static boolean totemInOffhand() {
		return Items.TOTEM.equals(item(OFFHAND));
	}

	/** Food items in the food slot. */
	public static int food() {
		ItemStack s = stack(FOOD);
		return s != null && Items.nutrition(s) > 0 ? s.getAmount() : 0;
	}

	/** Nutrition of one item in the food slot, 0 when empty. */
	public static int foodNutrition() {
		return Items.nutrition(stack(FOOD));
	}

	/**
	 * True for item ids I7 protects: filled maps, tools (pickaxes, axes, shovels, hoes, shears), food, totems and shulker
	 * boxes. Never deposited by {@link Containers#deposit} / {@link Containers#depositAll}.
	 */
	public static boolean protectedItem(String itemId) {
		if (itemId == null) return false;
		return Items.FILLED_MAP.equals(itemId) || Items.TOTEM.equals(itemId) || Items.tool(itemId) || Items.food(itemId)
			|| Items.shulker(itemId);
	}

	/** {@code status.inventory}; null when offline. */
	public static TaskRunner.InventoryStatus summary() {
		Proxy proxy = Proxy.getInstance();
		if (proxy == null || !proxy.isConnected()) return null;
		Map<String, Integer> items = new LinkedHashMap<>(blocks());
		List<TaskRunner.Tool> tools = new ArrayList<>();
		int food = 0;
		for (int i = MAIN_START; i <= OFFHAND; i++) {
			ItemStack s = stack(i);
			String id = Items.id(s);
			if (id == null) continue;
			if (Items.tool(id)) tools.add(new TaskRunner.Tool(id, Items.durability(s), Items.maxDamage(s), Items.mending(s)));
			if (Items.nutrition(s) > 0) food += s.getAmount();
		}
		return new TaskRunner.InventoryStatus(items, tools, food, totemInOffhand());
	}
}
