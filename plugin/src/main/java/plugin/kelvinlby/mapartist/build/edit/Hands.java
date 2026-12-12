package plugin.kelvinlby.mapartist.build.edit;

import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.MoveToHotbarSlot;
import com.zenith.feature.inventory.actions.SetHeldItem;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.item.ItemData;
import com.zenith.mc.item.ItemRegistry;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.List;
import java.util.Map;

import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;
import static com.zenith.feature.player.World.getBlockStateId;

/**
 * What the edit steps share: item ids, the hotbar slots blocks may use (4..6: never a tool slot 0..3, the food 7 or
 * the map 8), held-item switches, line of sight and standing height. Runs on the client tick thread.
 */
final class Hands {
	/** Input priority of edit clicks: one above the walker, so a click wins over the walker's hold keys in the same tick. */
	static final int INPUT_PRIORITY = Walker.INPUT_PRIORITY + 1;
	static final int INVENTORY_PRIORITY = Walker.INVENTORY_PRIORITY;
	static final int MAP_HOTBAR = 8, FOOD_HOTBAR = 7, PICKAXE_HOTBAR = 0;
	/** Eye height of a standing player. */
	static final double EYES = 1.62;

	private Hands() {
	}

	/** {@code stone} -> {@code minecraft:stone}. */
	static String id(String name) {
		if (name == null) return null;
		return name.indexOf(':') >= 0 ? name : "minecraft:" + name;
	}

	/** {@code minecraft:stone} -> {@code stone} (ZenithProxy registry names). */
	static String bare(String id) {
		if (id == null) return null;
		return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
	}

	/** Item id of a stack, null when empty. */
	static String itemId(ItemStack stack) {
		if (Hotbar.empty(stack)) return null;
		ItemData item = ItemRegistry.REGISTRY.get(stack.getId());
		return item == null ? null : id(item.name());
	}

	static int stackSize(ItemStack stack) {
		ItemData item = Hotbar.empty(stack) ? null : ItemRegistry.REGISTRY.get(stack.getId());
		return item == null ? 64 : Math.max(1, item.stackSize());
	}

	/** The block of an item id, or null. */
	static Block block(String itemId) {
		return itemId == null ? null : BlockRegistry.REGISTRY.get(bare(itemId));
	}

	/** Whether a stack of the item with room left is carried (a pick-up of it needs no free slot). */
	static boolean roomInStack(String itemId) {
		for (int slot = Hotbar.MAIN_START; slot < Hotbar.HOTBAR_START + 9; slot++) {
			ItemStack s = Hotbar.stack(slot);
			if (itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(s))) && s.getAmount() < stackSize(s)) return true;
		}
		return false;
	}

	/** Whether a drop of this item would fit: a free block slot, or a carried stack of it with room. */
	static boolean fits(String itemId) {
		return itemId == null || roomInStack(plugin.kelvinlby.mapartist.build.io.Items.key(itemId)) || Inventory.freeBlockSlots() > 0;
	}

	/**
	 * The item a block drops when mined by hand or pickaxe (no silk touch): the common ground and stone cases; otherwise
	 * the block's own item. Only used to check there is room for it.
	 */
	static String drop(String blockId) {
		if (blockId == null) return null;
		return switch (bare(blockId)) {
			case "grass_block", "podzol", "mycelium", "dirt_path", "farmland", "rooted_dirt" -> "minecraft:dirt";
			case "stone" -> "minecraft:cobblestone";
			case "deepslate" -> "minecraft:cobbled_deepslate";
			case "short_grass", "tall_grass", "fern", "large_fern", "snow", "air", "cave_air", "water", "lava", "glass", "glass_pane" -> null;
			default -> id(blockId);
		};
	}

	/** Hotbar indexes a block may go into: 4..6 (0..2 are the kit's pickaxe, shovel and axe, 3 the extra tool). */
	static int[] blockHotbar(List<String> tools) {
		return new int[] {4, 5, 6};
	}

	private static boolean usable(int hotbar, List<String> tools) {
		for (int h : blockHotbar(tools)) {
			if (h != hotbar) continue;
			String id = itemId(Hotbar.stack(Hotbar.HOTBAR_START + h));
			return id == null || !Inventory.protectedItem(id);
		}
		return false;
	}

	/**
	 * Gets a stack of the item into the hand, using block hotbar slots only. Returns 1 when held, 0 while a switch is on
	 * its way, -1 when none is carried.
	 *
	 * @param rotate a counter the caller keeps, choosing which block slot to overwrite when none is empty
	 */
	static int holdItem(Object owner, String itemId, List<String> tools, int[] rotate) {
		int sel = Hotbar.selected();
		if (itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.held()))) && usable(sel, tools)) return 1;
		int[] slots = blockHotbar(tools);
		for (int h : slots) {
			if (usable(h, tools) && itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.stack(Hotbar.HOTBAR_START + h))))) {
				select(owner, h);
				return 0;
			}
		}
		int source = -1;
		for (int slot = Hotbar.MAIN_START; slot <= Hotbar.MAIN_END && source < 0; slot++) {
			if (itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.stack(slot))))) source = slot;
		}
		// A block that landed in a non-block hotbar slot (an empty tool or food slot)
		for (int h = 0; h < 9 && source < 0; h++) {
			if (h == MAP_HOTBAR) continue;
			if (itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.stack(Hotbar.HOTBAR_START + h))))) source = Hotbar.HOTBAR_START + h;
		}
		if (source < 0) return -1;
		int target = -1;
		for (int h : slots) {
			if (usable(h, tools) && Hotbar.empty(Hotbar.stack(Hotbar.HOTBAR_START + h))) {
				target = h;
				break;
			}
		}
		if (target < 0) {
			for (int i = 0; i < slots.length && target < 0; i++) {
				int h = slots[Math.floorMod(rotate[0]++, slots.length)];
				if (usable(h, tools)) target = h;
			}
		}
		if (target < 0) return -1;
		if (INVENTORY.hasActiveRequest()) return 0;
		INVENTORY.submit(InventoryActionRequest.builder().owner(owner).priority(INVENTORY_PRIORITY)
			.actions(new MoveToHotbarSlot(source, MoveToHotbarAction.from(target))).build());
		return 0;
	}

	/**
	 * Printer placing: keeps the block hotbar slots stocked with the items wanted most nearby, without selecting any (the
	 * place engine selects per placement). {@code demand} is item key -> placements waiting for it. At most one move
	 * goes out per call; a slot is only taken from an item wanted less than the one moving in. Returns true when a move
	 * went out.
	 */
	static boolean stage(Object owner, Map<String, Integer> demand, List<String> tools) {
		if (demand.isEmpty() || INVENTORY.hasActiveRequest()) return false;
		int[] slots = blockHotbar(tools);
		String[] held = new String[slots.length];
		for (int i = 0; i < slots.length; i++) {
			held[i] = usable(slots[i], tools) ? plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.stack(Hotbar.HOTBAR_START + slots[i]))) : "?";
		}
		Sweep.Stage move = Sweep.stage(held, demand, k -> source(k) >= 0);
		if (move == null) return false;
		String want = move.item();
		int target = slots[move.slot()];
		INVENTORY.submit(InventoryActionRequest.builder().owner(owner).priority(INVENTORY_PRIORITY)
			.actions(new MoveToHotbarSlot(source(want), MoveToHotbarAction.from(target))).build());
		return true;
	}

	/** The main-inventory slot of a stack counting as the item key, -1 when none. */
	private static int source(String key) {
		for (int slot = Hotbar.MAIN_START; slot <= Hotbar.MAIN_END; slot++) {
			String id = itemId(Hotbar.stack(slot));
			if (id != null && !Inventory.protectedItem(id) && key.equals(plugin.kelvinlby.mapartist.build.io.Items.key(id))) return slot;
		}
		return -1;
	}

	/** Whether a stack of the item sits in a block slot of the hotbar the edit may use. */
	static boolean inBlockHotbar(String itemId, List<String> tools) {
		for (int h : blockHotbar(tools)) {
			if (usable(h, tools) && itemId.equals(plugin.kelvinlby.mapartist.build.io.Items.key(itemId(Hotbar.stack(Hotbar.HOTBAR_START + h))))) return true;
		}
		return false;
	}

	/** Selects a hotbar index (no-op when selected or a request is under way). */
	static void select(Object owner, int hotbar) {
		if (Hotbar.selected() == hotbar || INVENTORY.hasActiveRequest()) return;
		INVENTORY.submit(InventoryActionRequest.builder().owner(owner).priority(INVENTORY_PRIORITY).actions(new SetHeldItem(hotbar)).build());
	}

	/** I1: the map is never selected while editing. Returns true when it was (a switch to the pickaxe went out). */
	static boolean deselectMap(Object owner) {
		if (Hotbar.selected() != MAP_HOTBAR) return false;
		select(owner, PICKAXE_HOTBAR);
		return true;
	}

	static void submit(Object owner, Input.Builder keys, Rotations.Rotation look) {
		INPUTS.submit(InputRequest.builder().owner(owner).input(keys.build()).yaw(look.yaw()).pitch(look.pitch()).priority(INPUT_PRIORITY).build());
	}

	/** Whether a block has a collision box. */
	static boolean solid(int x, int y, int z) {
		return !States.boxes(getBlockStateId(x, y, z), x, y, z).isEmpty();
	}

	/**
	 * The feet Y a player would stand at in column (x, z), searching down from {@code top}: one above the highest
	 * block with a collision box that has two free blocks over it; {@code fallback} when none is found down to {@code bottom}.
	 */
	static int feetY(int x, int z, int top, int bottom, int fallback) {
		for (int y = top; y >= bottom; y--) {
			if (solid(x, y, z) && !solid(x, y + 1, z) && !solid(x, y + 2, z)) return y + 1;
		}
		return fallback;
	}

	/** Item id -> count from a map, 0 when absent. */
	static int get(Map<String, Integer> m, String key) {
		Integer v = m == null ? null : m.get(key);
		return v == null ? 0 : v;
	}
}
