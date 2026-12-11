package plugin.kelvinlby.mapartist.build.io;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.Map;
import java.util.function.Predicate;

/**
 * ContainerService (build-state-machine.md §2): walks to a container, opens it, moves items, closes it. On ZenithProxy
 * {@code INVENTORY} ({@code InventoryActionRequest}, {@code ClickItem}, {@code ShiftClick}) and the inventory cache.
 * Every method returns a fresh {@link Activity}: walk into reach (Walker, column goal next to the block), open, act,
 * close. Protected items (I7) are never moved into a container. On FAILED, {@link Activity#missingItem()} names the
 * item the container ran out of, and {@link Result#moved()} says what moved before that.
 */
public final class Containers {
	private Containers() {}

	/** Result of a finished transfer: item id -> count actually moved (positive in, negative out), and what the container held when closed. */
	public interface Result {
		Map<String, Integer> moved();
		Map<String, Integer> contents();
	}

	public interface Transfer extends Activity, Result {}

	/** Take up to {@code count} of each item. FAILED with missingItem when the container has none of an item; partial amounts are DONE. */
	public static Transfer withdraw(BlockPos container, Map<String, Integer> items) { throw new UnsupportedOperationException("TODO io"); }

	/** Put in {@code count} of each item (Integer.MAX_VALUE = all carried). FAILED "container full" when nothing fits. */
	public static Transfer deposit(BlockPos container, Map<String, Integer> items) { throw new UnsupportedOperationException("TODO io"); }

	/** Put in every carried stack matching the test (protected items are skipped regardless). */
	public static Transfer depositAll(BlockPos container, Predicate<String> itemIds) { throw new UnsupportedOperationException("TODO io"); }

	/** Read the contents only. */
	public static Transfer peek(BlockPos container) { throw new UnsupportedOperationException("TODO io"); }

	/**
	 * Take one item matching the test into a player slot (e.g. the best pickaxe into hotbar 0, a totem into the offhand,
	 * one stack of food into hotbar 7). {@code best} orders candidates, highest first (e.g. durability).
	 */
	public static Transfer take(BlockPos container, Predicate<String> itemIds, java.util.function.ToIntFunction<Integer> best,
								int count, int toSlot) { throw new UnsupportedOperationException("TODO io"); }

	/** Put the stack in a player slot into the container. */
	public static Transfer put(BlockPos container, int fromSlot) { throw new UnsupportedOperationException("TODO io"); }

	/**
	 * Lock the map at a cartography table: put the map (from its slot) and one glass pane in, take the locked result back
	 * into {@code Inventory.MAP}. FAILED "no table" / missingItem glass_pane.
	 */
	public static Activity lockMap(BlockPos table, int mapSlot) { throw new UnsupportedOperationException("TODO io"); }

	/** Move items inside the player inventory so the layout holds (§3): map to hotbar 8, pickaxe 0, food 7, totem offhand. No container. */
	public static Activity arrange() { throw new UnsupportedOperationException("TODO io"); }
}
