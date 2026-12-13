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
 * Layout (build-state-machine.md §3): hotbar 0 pickaxe, 1 shovel, 2 axe, 3 an optional extra tool, 7 food, 8 the map,
 * offhand totem.
 * Moves within the inventory go through {@link Containers#arrange}.
 * <p>
 * While a block container is open, ZenithProxy keeps the player's slots in the open container (its bottom 36 slots) and
 * copies them back to container 0 only on close; {@link #stack} reads them from wherever they are current.
 */
public final class Inventory {
	public static final int PICKAXE = 36, SHOVEL = 37, AXE = 38, EXTRA_TOOL = 39, FOOD = 43, MAP = 44, OFFHAND = 45;

	/**
	 * The kit's three tools, each with its own hotbar slot. Only the pickaxe is required (no task without one); a
	 * missing shovel or axe only makes the blocks it is for slower to mine.
	 */
	public enum Tool {
		PICKAXE(Inventory.PICKAXE, "pickaxe", true), SHOVEL(Inventory.SHOVEL, "shovel", false), AXE(Inventory.AXE, "axe", false);

		public final int slot;
		/** Supply / log name. */
		public final String label;
		public final boolean required;

		Tool(int slot, String label, boolean required) {
			this.slot = slot;
			this.label = label;
			this.required = required;
		}

		/** Hotbar index 0..8 of the slot. */
		public int hotbar() {
			return slot - HOTBAR;
		}

		/** Whether an item id is this kind of tool (any material). */
		public boolean is(String itemId) {
			return switch (this) {
				case PICKAXE -> Items.pickaxe(itemId);
				case SHOVEL -> Items.shovel(itemId);
				case AXE -> Items.axe(itemId);
			};
		}

		/** The tool kind of an item id, or null. */
		public static Tool of(String itemId) {
			for (Tool t : values()) if (t.is(itemId)) return t;
			return null;
		}

		/** Durability left on the tool in its slot, or -1 when the slot does not hold one. */
		public int durability() {
			ItemStack s = stack(slot);
			if (s == null || !is(Items.id(s))) return -1;
			return Items.durability(s);
		}

		public boolean mending() {
			ItemStack s = stack(slot);
			return s != null && is(Items.id(s)) && Items.mending(s);
		}

		/** Max durability of the tool in its slot, -1 when none. */
		public int maxDurability() {
			ItemStack s = stack(slot);
			return s == null || !is(Items.id(s)) ? -1 : Items.maxDamage(s);
		}
	}
	/** First and last main-inventory slot, first hotbar slot. */
	public static final int MAIN_START = 9, MAIN_END = 35, HOTBAR = 36;

	private Inventory() {}

	/** The 30 block slots of §3: main inventory 9..35 and hotbar 4..6, main inventory first. */
	public static int[] blockSlots() {
		int[] s = new int[30];
		int n = 0;
		for (int i = MAIN_START; i <= MAIN_END; i++) s[n++] = i;
		for (int i = HOTBAR + 4; i <= HOTBAR + 6; i++) s[n++] = i;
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
			out.merge(Items.key(id), s.getAmount(), Integer::sum);
		}
		return out;
	}

	/** Items carried in slots 9..45 with this key (an item id, or a {@code color:N} token: any block of the color). */
	public static int count(String key) {
		int n = 0;
		for (int i = MAIN_START; i <= OFFHAND; i++) {
			ItemStack s = stack(i);
			if (s != null && key.equals(Items.key(s))) n += s.getAmount();
		}
		return n;
	}

	/** Slots free for blocks (30 minus used, minus spares): empty slots among {@link #blockSlots()}. */
	public static int freeBlockSlots() {
		int n = 0;
		for (int s : blockSlots()) if (stack(s) == null) n++;
		return n;
	}

	/** Durability left on the pickaxe in hotbar 0, or -1 when there is none. */
	/**
	 * The durability at or below which a tool counts as worn: the task's reserve plus one burst of breaks (engine
	 * multiBreak, up to that many in a tick with the held tool), so no burst takes a tool below its reserve. A worn tool
	 * mines nothing and goes to the xp bath at once.
	 */
	public static int wornAt(int reserve) {
		var engine = plugin.kelvinlby.mapartist.MapArtistPlugin.CONFIG.get().engine;
		return reserve + (engine.rotationBreak ? 1 : Math.max(1, engine.multiBreak));
	}

	public static int toolDurability() {
		return Tool.PICKAXE.durability();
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
	 * True for item ids I7 protects: filled maps, tools (pickaxes, axes, shovels, hoes, shears), the elytra, food, totems
	 * and shulker boxes. Never deposited by {@link Containers#deposit} / {@link Containers#depositAll}.
	 */
	public static boolean protectedItem(String itemId) {
		if (itemId == null) return false;
		return Items.FILLED_MAP.equals(itemId) || Items.TOTEM.equals(itemId) || Items.tool(itemId) || Elytra.is(itemId) || Items.food(itemId)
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
			if (Items.tool(id) || Elytra.is(id)) tools.add(new TaskRunner.Tool(id, Items.durability(s), Items.maxDamage(s), Items.mending(s)));
			if (Items.nutrition(s) > 0) food += s.getAmount();
		}
		ItemStack chest = Elytra.chest();
		if (Elytra.worn()) tools.add(new TaskRunner.Tool(Elytra.ID, Items.durability(chest), Items.maxDamage(chest), Items.mending(chest)));
		return new TaskRunner.InventoryStatus(items, tools, food, totemInOffhand(), null, null);
	}

	/** The player's experience level, or -1 when unknown. */
	public static int xpLevel() {
		var p = CACHE.getPlayerCache().getThePlayer();
		return p == null ? -1 : p.getLevel();
	}
}
