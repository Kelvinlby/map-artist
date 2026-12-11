package plugin.kelvinlby.mapartist.interact;

import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.MoveToHotbarSlot;
import com.zenith.feature.inventory.actions.SetHeldItem;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import com.zenith.mc.item.ItemData;
import com.zenith.mc.item.ItemRegistry;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;

import java.util.List;
import java.util.function.Predicate;

import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INVENTORY;

/**
 * The player inventory as the interaction utils use it, by container slot: 9-35 the main inventory, 36-44 the hotbar
 * (hotbar index {@code i} is slot {@code 36 + i}), 45 the off hand. Item switches go out as inventory action requests.
 */
public final class Hotbar {
	public static final int HOTBAR_START = 36, MAIN_START = 9, MAIN_END = 35;

	private Hotbar() {
	}

	/** The hotbar index (0-8) the server has selected. */
	public static int selected() {
		return CACHE.getPlayerCache().getHeldItemSlot();
	}

	public static ItemStack stack(int slot) {
		List<ItemStack> inv = CACHE.getPlayerCache().getPlayerInventory();
		return slot < 0 || slot >= inv.size() ? null : inv.get(slot);
	}

	public static ItemStack held() {
		return stack(HOTBAR_START + selected());
	}

	public static boolean empty(ItemStack stack) {
		return stack == null || stack.getAmount() <= 0;
	}

	/** The block an item places (the block of the same name), null for items that are no block. */
	public static Block blockOf(ItemStack stack) {
		if (empty(stack)) return null;
		ItemData item = ItemRegistry.REGISTRY.get(stack.getId());
		return item == null ? null : BlockRegistry.REGISTRY.get(item.name());
	}

	/**
	 * The container slot of the first stack matching, the held one first, then the hotbar, then (when asked) the main
	 * inventory; -1 when none.
	 */
	public static int find(Predicate<ItemStack> test, boolean inventory) {
		int held = HOTBAR_START + selected();
		if (!empty(stack(held)) && test.test(stack(held))) return held;
		for (int i = HOTBAR_START; i < HOTBAR_START + 9; i++) if (!empty(stack(i)) && test.test(stack(i))) return i;
		if (inventory) for (int i = MAIN_START; i <= MAIN_END; i++) if (!empty(stack(i)) && test.test(stack(i))) return i;
		return -1;
	}

	/** How many items match across the hotbar (and the main inventory when asked). */
	public static int count(Predicate<ItemStack> test, boolean inventory) {
		int n = 0;
		for (int i = inventory ? MAIN_START : HOTBAR_START; i < HOTBAR_START + 9; i++) {
			ItemStack s = stack(i);
			if (!empty(s) && test.test(s)) n += s.getAmount();
		}
		return n;
	}

	/**
	 * Makes the stack at container slot {@code slot} the held one: selects it in the hotbar, or first swaps it from the
	 * main inventory into the held hotbar slot. Returns true when it is held already (the click may go out this tick);
	 * false while the switch is still on its way (or refused by a higher-priority inventory request).
	 */
	public static boolean hold(Object owner, int slot, int priority) {
		int held = HOTBAR_START + selected();
		if (slot == held) return true;
		if (slot < 0) return false;
		if (INVENTORY.hasActiveRequest()) return false;
		InventoryActionRequest request;
		if (slot >= HOTBAR_START && slot < HOTBAR_START + 9) {
			request = InventoryActionRequest.builder().owner(owner).priority(priority).actions(new SetHeldItem(slot - HOTBAR_START)).build();
		} else {
			request = InventoryActionRequest.builder().owner(owner).priority(priority)
				.actions(new MoveToHotbarSlot(slot, MoveToHotbarAction.from(selected()))).build();
		}
		INVENTORY.submit(request);
		return false;
	}
}
