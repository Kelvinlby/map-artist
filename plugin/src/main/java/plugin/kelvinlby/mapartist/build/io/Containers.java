package plugin.kelvinlby.mapartist.build.io;

import com.zenith.cache.data.inventory.Container;
import com.zenith.feature.inventory.actions.InventoryAction;
import com.zenith.feature.inventory.actions.MoveToHotbarSlot;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import static com.zenith.Globals.CACHE;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * ContainerService (build-state-machine.md §2): walks to a container, opens it, moves items, closes it. On ZenithProxy
 * {@code INVENTORY} ({@code InventoryActionRequest}, {@code ClickItem}, {@code ShiftClick}) and the inventory cache.
 * Every method returns a fresh {@link Activity}: walk into reach (Walker, column goal next to the block), open, act,
 * close. Protected items (I7) are never moved into a container. On FAILED, {@link Activity#missingItem()} names the
 * item the container ran out of, and {@link Result#moved()} says what moved before that.
 * <p>
 * Details of this implementation:
 * <ul>
 *   <li>{@link Result#moved()} is from the container's side: positive = put into the container, negative = taken out.
 *       It is the change of the player's items between opening and the end, so it is exact.</li>
 *   <li>Stacks move whole. A part of a stack is split off with one right click per item, only when that takes at most
 *       {@link #MAX_SPLIT} clicks; otherwise the whole stack moves (a withdraw can overshoot by less than a stack).</li>
 *   <li>Withdrawn items go into the block slots (main inventory first, then hotbar 1..6), never hotbar 0, 7, 8.</li>
 *   <li>Each unit of clicks is confirmed against the cache (plus {@value ContainerOp#SETTLE_TICKS} ticks for server
 *       corrections) before the next is planned. Every phase has a timeout; {@link Activity#abort()} cancels the walk
 *       and closes the container.</li>
 *   <li>The walk goes to a standable block with the eyes within reach of the container, nearest the bot first, outside
 *       the columns set by {@link #avoid} where possible; first walking only, then allowed to mine and place.</li>
 * </ul>
 */
public final class Containers {
	private Containers() {}

	/** Largest part of a stack split off with single right clicks. */
	public static final int MAX_SPLIT = 16;

	private static volatile BiPredicate<Integer, Integer> avoid = (x, z) -> false;

	/** Columns (x, z) not to stand in when there is a choice (e.g. {@code cell::sampled}). Null clears it. */
	public static void avoid(BiPredicate<Integer, Integer> columns) {
		avoid = columns == null ? (x, z) -> false : columns;
	}

	/**
	 * Puts back what a container walk's fallback (mining and placing allowed) dug out of the build's columns, once the bot
	 * is out: asked every tick while such a walk runs; when {@link #due()} the walk stops, {@link #start()}'s activity
	 * runs to its end, and the walk goes on.
	 */
	public interface Mender {
		boolean due();

		plugin.kelvinlby.mapartist.build.Activity start();
	}

	private static volatile Mender mender;

	/** Sets the mender (the build's, during a task); null clears it. */
	public static void mender(Mender m) {
		mender = m;
	}

	static Mender mender() {
		return mender;
	}

	/** Result of a finished transfer: item id -> count actually moved (positive in, negative out), and what the container held when closed. */
	public interface Result {
		Map<String, Integer> moved();
		Map<String, Integer> contents();
	}

	public interface Transfer extends Activity, Result {}

	/** {@link #lockMap}'s activity: the locked copy's map id once DONE. */
	public interface MapLock extends Transfer {
		Integer lockedMapId();
	}

	/** The stack in a slot of the currently open container (for {@code take}'s {@code best}), or null. */
	public static ItemStack openStack(int slot) {
		Container c = com.zenith.Globals.CACHE.getPlayerCache().getInventoryCache().getOpenContainer();
		if (c == null || c.getContainerId() == 0 || slot < 0 || slot >= c.getSize()) return null;
		ItemStack s = c.getItemStack(slot);
		return Items.empty(s) ? null : s;
	}

	/** Take up to {@code count} of each item. FAILED with missingItem when the container has none of an item; partial amounts are DONE. */
	public static Transfer withdraw(BlockPos container, Map<String, Integer> items) {
		return new Withdraw(container, items);
	}

	/** Put in {@code count} of each item (Integer.MAX_VALUE = all carried). FAILED "container full" when nothing fits. */
	public static Transfer deposit(BlockPos container, Map<String, Integer> items) {
		return new Deposit(container, items, null);
	}

	/** Put in every carried stack matching the test (protected items are skipped regardless). */
	public static Transfer depositAll(BlockPos container, Predicate<String> itemIds) {
		return new Deposit(container, null, itemIds);
	}

	/** Read the contents only. */
	public static Transfer peek(BlockPos container) {
		return new ContainerOp(container) {
			@Override
			List<InventoryAction> act() {
				return null;
			}
		};
	}

	/**
	 * Take one item matching the test into a player slot (e.g. the best pickaxe into hotbar 0, a totem into the offhand,
	 * one stack of food into hotbar 7). {@code best} orders candidates, highest first (e.g. durability).
	 * <p>
	 * {@code best} gets the open container's slot index; read the stack with {@link #openStack}. A different item in
	 * the target slot is first moved to a free inventory slot (never into the container). The offhand (45) is filled
	 * through a free slot and a swap after closing.
	 */
	public static Transfer take(BlockPos container, Predicate<String> itemIds, ToIntFunction<Integer> best,
								int count, int toSlot) {
		return new Take(container, itemIds, best, count, toSlot, null);
	}

	/** Take the filled map with this map id (not any other filled map in the container) into a player slot. */
	public static Transfer takeMap(BlockPos container, int mapId, int toSlot) {
		return new Take(container, Items.FILLED_MAP::equals, null, 1, toSlot, s -> {
			Integer id = Items.mapId(s);
			return id != null && id == mapId;
		});
	}

	/** Put the stack in a player slot into the container. Explicit, so it may move a protected item (DELIVER puts the map). */
	public static Transfer put(BlockPos container, int fromSlot) {
		return new Put(container, fromSlot);
	}

	/**
	 * Lock the map at a cartography table: put the map (from its slot) and one glass pane in, take the locked result back
	 * into {@code Inventory.MAP}. FAILED "no table" / missingItem glass_pane.
	 * <p>
	 * Returns a {@link MapLock}; DONE only once {@code Inventory.MAP} holds a filled map with a new map id.
	 */
	public static Activity lockMap(BlockPos table, int mapSlot) {
		return new LockMap(table, mapSlot);
	}

	/** Longest name an anvil gives (vanilla's limit). */
	public static final int MAX_NAME = 50;

	/**
	 * Rename the filled map with this map id at an anvil (costs the player one level): into the anvil's first slot by a
	 * shift-click, the name sent, the named copy shift-clicked out of the result slot and swapped into hotbar 8.
	 */
	public static Activity renameMap(BlockPos anvil, int mapId, String name) {
		return new RenameMap(anvil, mapId, name.length() > MAX_NAME ? name.substring(0, MAX_NAME) : name);
	}

	/** An anvil block, intact or worn. */
	public static boolean anvil(String block) {
		return block != null && (block.equals("minecraft:anvil") || block.equals("minecraft:chipped_anvil") || block.equals("minecraft:damaged_anvil"));
	}

	/**
	 * Move items inside the player inventory so the layout holds (§3): map to hotbar 8, pickaxe 0, food 7, totem offhand. No container.
	 * DONE when nothing more can be fixed with what is carried (a missing item is not a failure; check afterwards).
	 */
	public static Activity arrange() {
		return new Arrange();
	}

	// ---- walking ----

	/** Feet blocks to stand on to use the container, best first (at most 6). */
	static List<BlockPos> standSpots(BlockPos c) {
		WalkWorld w = WalkWorld.current();
		Vec3 center = Vec3.atCenterOf(c);
		double reach = Rotations.reach() - 0.5;
		record Spot(BlockPos pos, double score) {}
		List<Spot> spots = new ArrayList<>();
		for (int dx = -3; dx <= 3; dx++) {
			for (int dz = -3; dz <= 3; dz++) {
				for (int dy = -2; dy <= 1; dy++) {
					if (dx == 0 && dz == 0 && dy >= -1) continue;
					int x = c.x() + dx, y = c.y() + dy, z = c.z() + dz;
					if (!ContainerOp.standable(w, x, y, z)) continue;
					Vec3 eyes = new Vec3(x + 0.5, y + 1.62, z + 0.5);
					if (eyes.distanceTo(center) > reach) continue;
					BlockPos p = new BlockPos(x, y, z);
					double score = ContainerOp.botDistance(p) + (avoid.test(x, z) ? 1000 : 0);
					spots.add(new Spot(p, score));
				}
			}
		}
		spots.sort(Comparator.comparingDouble(Spot::score));
		List<BlockPos> out = new ArrayList<>();
		for (int i = 0; i < spots.size() && i < 6; i++) out.add(spots.get(i).pos());
		return out;
	}

	// ---- ops ----

	/** Player block slots in order, with the first holding {@code item} with room, else the first empty; -1 when none. */
	static int storeSlot(String item, int exclude) {
		int empty = -1;
		for (int s : ContainerOp.storeSlots()) {
			if (s == exclude) continue;
			ItemStack st = Inventory.stack(s);
			if (st == null) {
				if (empty < 0) empty = s;
			} else if (item != null && item.equals(Items.key(st)) && st.getAmount() < Items.maxStack(st)) {
				return s;
			}
		}
		return empty;
	}

	private static final class Withdraw extends ContainerOp {
		private final Map<String, Integer> want;
		private final Set<String> exhausted = new HashSet<>();
		private Map<String, Integer> start;

		Withdraw(BlockPos pos, Map<String, Integer> want) {
			super(pos);
			this.want = new LinkedHashMap<>(want);
		}

		@Override
		List<InventoryAction> act() {
			Map<String, Integer> now = playerItems();
			if (start == null) start = now;
			for (var e : want.entrySet()) {
				String item = e.getKey();
				int need = e.getValue() - (now.getOrDefault(item, 0) - start.getOrDefault(item, 0));
				if (need <= 0 || exhausted.contains(item)) continue;
				int src = -1, best = 0;
				for (int i = 0; i < top(); i++) {
					ItemStack s = topStack(i);
					if (s != null && item.equals(Items.key(s)) && s.getAmount() > best) {
						best = s.getAmount();
						src = i;
					}
				}
				if (src < 0) {
					exhausted.add(item);
					continue;
				}
				int dst = storeSlot(item, -1);
				if (dst < 0) return null; // inventory full: done with what fits
				return List.of(shift(id(), src)); // whole stacks: may overshoot by up to one stack
			}
			return null;
		}

		@Override
		void finish() {
			for (String item : want.keySet()) {
				if (exhausted.contains(item) && -moved().getOrDefault(item, 0) <= 0) {
					fail("the container has no " + item, item);
					return;
				}
			}
		}
	}

	private static final class Deposit extends ContainerOp {
		private Map<String, Integer> want;
		private final Predicate<String> all;
		private Map<String, Integer> start;
		private boolean full;

		Deposit(BlockPos pos, Map<String, Integer> want, Predicate<String> all) {
			super(pos);
			this.want = want == null ? null : new LinkedHashMap<>(want);
			this.all = all;
		}

		@Override
		List<InventoryAction> act() {
			Map<String, Integer> now = playerItems();
			if (start == null) {
				start = now;
				if (want == null) {
					want = new LinkedHashMap<>();
					for (int s = Inventory.MAIN_START; s < Inventory.OFFHAND; s++) {
						String id = Inventory.item(s);
						if (id != null && !Inventory.protectedItem(id) && all.test(id)) want.put(Items.key(id), Integer.MAX_VALUE);
					}
				}
			}
			for (var e : want.entrySet()) {
				String item = e.getKey();
				if (Inventory.protectedItem(item)) continue;
				int carried = 0;
				for (int sl = Inventory.MAIN_START; sl < Inventory.OFFHAND; sl++) {
					ItemStack st = Inventory.stack(sl);
					if (st != null && item.equals(Items.key(st))) carried += st.getAmount();
				}
				int remaining = e.getValue() == Integer.MAX_VALUE ? carried
					: e.getValue() - (start.getOrDefault(item, 0) - now.getOrDefault(item, 0));
				if (remaining <= 0) continue;
				// the largest whole stack that fits in what is left (no splitting: see key()); a remainder smaller
				// than every stack stays carried
				int src = -1, srcAmount = 0;
				for (int sl = Inventory.MAIN_START; sl < Inventory.OFFHAND; sl++) {
					ItemStack st = Inventory.stack(sl);
					if (st != null && item.equals(Items.key(st)) && st.getAmount() <= remaining && st.getAmount() > srcAmount) {
						src = sl;
						srcAmount = st.getAmount();
					}
				}
				if (src < 0) continue;
				if (roomFor(item) < 0) {
					full = true;
					return null;
				}
				return List.of(shift(id(), slotOf(src)));
			}
			return null;
		}

		/** A container slot holding the item with room, else an empty one; -1 when none. */
		private int roomFor(String item) {
			int empty = -1;
			for (int i = 0; i < top(); i++) {
				ItemStack s = topStack(i);
				if (s == null) {
					if (empty < 0) empty = i;
				} else if (item.equals(Items.key(s)) && s.getAmount() < Items.maxStack(s)) {
					return i;
				}
			}
			return empty;
		}

		@Override
		void finish() {
			int put = 0;
			for (int v : moved().values()) if (v > 0) put += v;
			if (full && put == 0) fail("container full");
		}
	}

	private static final class Take extends ContainerOp {
		private final Predicate<String> test;
		private final Predicate<ItemStack> stackTest;
		private final ToIntFunction<Integer> best;
		private final int count, toSlot;
		private int src = -1;
		private boolean taken;

		Take(BlockPos pos, Predicate<String> test, ToIntFunction<Integer> best, int count, int toSlot, Predicate<ItemStack> stackTest) {
			super(pos);
			this.test = test;
			this.stackTest = stackTest;
			this.best = best;
			this.count = Math.max(1, count);
			this.toSlot = toSlot;
		}

		@Override
		String check() {
			return toSlot < Inventory.MAIN_START || toSlot > Inventory.OFFHAND ? "bad target slot " + toSlot : null;
		}

		@Override
		List<InventoryAction> act() {
			if (taken) return null;
			List<Integer> candidates = new ArrayList<>();
			for (int i = 0; i < top(); i++) {
				String id = Items.id(topStack(i));
				if (id != null && test.test(id) && (stackTest == null || stackTest.test(topStack(i)))) candidates.add(i);
			}
			if (candidates.isEmpty()) {
				fail("no matching item in the container");
				return null;
			}
			if (best != null) candidates.sort(Comparator.comparingInt((Integer i) -> best.applyAsInt(i)).reversed());
			src = candidates.get(0);
			if (!hand()) {
				taken = true;
				return List.of(shift(id(), src)); // somewhere in the inventory
			}
			ItemStack at = Inventory.stack(toSlot);
			ItemStack from = topStack(src);
			if (at != null && Items.id(at).equals(Items.id(from)) && at.getAmount() < Items.maxStack(at)) {
				taken = true;
				return List.of(shift(id(), src)); // tops up the partial stack in the target slot first
			}
			if (at != null) {
				// clear the target: swap it with an empty main slot
				int free = -1;
				for (int sl = Inventory.MAIN_START; sl <= Inventory.MAIN_END && free < 0; sl++) if (Inventory.stack(sl) == null) free = sl;
				if (free < 0) {
					fail("no free inventory slot");
					return null;
				}
				return List.of(new MoveToHotbarSlot(id(), slotOf(free), key(toSlot)));
			}
			taken = true;
			return List.of(new MoveToHotbarSlot(id(), src, key(toSlot)));
		}

		/** True for targets a number-key swap reaches: the hotbar and the offhand. */
		private boolean hand() {
			return toSlot >= Inventory.PICKAXE;
		}

		@Override
		List<InventoryAction> post() {
			if (!hand()) return null;
			// the player inventory shows the item only once the server confirms it: wait (POST_TICKS bounds the wait)
			String id = Inventory.item(toSlot);
			return id != null && test.test(id) ? null : List.of();
		}

		@Override
		void finish() {
			if (hand()) {
				String id = Inventory.item(toSlot);
				if (id == null || !test.test(id)) fail("the item did not arrive in slot " + toSlot);
			} else {
				int got = 0;
				for (var e : moved().entrySet()) if (test.test(e.getKey()) && e.getValue() < 0) got -= e.getValue();
				if (got <= 0) fail("the item did not arrive");
			}
		}
	}

	/**
	 * Number key for a hotbar slot (36..44) or the offhand (45). Every container click here is one server-side action
	 * (shift-click or number-key swap), never a cursor sequence: ZenithProxy predicts a click from its cached cursor,
	 * which it does not update itself, so a burst of cursor clicks went wrong in the lab (a picked-up stack stayed on
	 * the cursor and landed in the first free slots when the chest closed).
	 */
	static MoveToHotbarAction key(int slot) {
		return slot == Inventory.OFFHAND ? MoveToHotbarAction.OFF_HAND : MoveToHotbarAction.valueOf("SLOT_" + (slot - Inventory.PICKAXE + 1));
	}

	private static final class Put extends ContainerOp {
		private final int fromSlot;
		private int src = -1;
		private boolean done, staged;

		Put(BlockPos pos, int fromSlot) {
			super(pos);
			this.fromSlot = fromSlot;
		}

		@Override
		String check() {
			if (fromSlot < Inventory.MAIN_START || fromSlot > Inventory.OFFHAND) return "bad slot " + fromSlot;
			return Inventory.stack(fromSlot) == null ? "nothing in slot " + fromSlot : null;
		}

		@Override
		List<InventoryAction> pre() {
			if (fromSlot != Inventory.OFFHAND) {
				src = fromSlot;
				return null;
			}
			if (staged) return null;
			staged = true;
			src = storeSlot(null, -1);
			if (src < 0) {
				fail("no free inventory slot");
				return null;
			}
			return List.of(new MoveToHotbarSlot(0, src, MoveToHotbarAction.OFF_HAND));
		}

		@Override
		List<InventoryAction> act() {
			if (done) return null;
			if (Inventory.stack(src) == null) {
				fail("nothing in slot " + fromSlot);
				return null;
			}
			done = true;
			return List.of(shift(id(), slotOf(src)));
		}

		@Override
		void finish() {
			int put = 0;
			for (int v : moved().values()) if (v > 0) put += v;
			if (put <= 0) fail("container full");
		}
	}

	private static final class RenameMap extends ContainerOp {
		private final int mapId;
		private final String name;
		private boolean sent, taken, swapped;
		private int waitResult, waitOut;

		RenameMap(BlockPos pos, int mapId, String name) {
			super(pos);
			this.mapId = mapId;
			this.name = name;
		}

		private int mapSlot() {
			for (int s = Inventory.MAIN_START; s < Inventory.OFFHAND; s++) if (Integer.valueOf(mapId).equals(MapView.mapIdIn(s))) return s;
			return -1;
		}

		@Override
		String check() {
			String b = WorldView.block(pos);
			if (b != null && !anvil(b)) return "no anvil";
			if (mapSlot() < 0) return "no map " + mapId + " in the inventory";
			if (Inventory.xpLevel() < 1) return "not enough xp to rename";
			return null;
		}

		@Override
		boolean accepts(Container c) {
			return c.getType() == ContainerType.ANVIL && Inventory.topSlots(c) == 3;
		}

		@Override
		List<InventoryAction> act() {
			if (taken) return null;
			ItemStack in = topStack(0);
			if (in == null) {
				int s = mapSlot();
				if (s < 0) {
					fail("the map left the inventory");
					return null;
				}
				return List.of(shift(id(), slotOf(s))); // into the anvil's first slot
			}
			if (!Integer.valueOf(mapId).equals(Items.mapId(in))) {
				fail("another item is in the anvil");
				return null;
			}
			if (!sent) {
				sent = true;
				return List.of(new com.zenith.feature.inventory.actions.RenameItem(id(), name));
			}
			ItemStack out = topStack(2);
			if (out == null || !name.equals(Items.customName(out))) {
				if (++waitResult == 20) sent = false; // send the name once more
				if (waitResult > 60) fail("the anvil gives no renamed map");
				return List.of();
			}
			taken = true;
			return List.of(shift(id(), 2)); // the named copy, for one level; post() swaps it into hotbar 8
		}

		@Override
		List<InventoryAction> post() {
			int s = mapSlot();
			if (s >= 0 && name.equals(Items.customName(Inventory.stack(s)))) {
				if (s == Inventory.MAP) return null;
				if (!swapped) {
					swapped = true;
					return List.of(new MoveToHotbarSlot(0, s, MoveToHotbarAction.SLOT_9));
				}
			}
			if (++waitOut > 60) {
				fail("the renamed map did not come out");
				return null;
			}
			return List.of();
		}
	}

	private static final class LockMap extends ContainerOp implements MapLock {
		private final int mapSlot;
		private Integer oldId, lockedId;
		private boolean taken, swapped;
		private int waitResult, waitId;

		LockMap(BlockPos pos, int mapSlot) {
			super(pos);
			this.mapSlot = mapSlot;
		}

		@Override
		String check() {
			String b = WorldView.block(pos);
			if (b != null && !b.equals("minecraft:cartography_table")) return "no table";
			if (mapSlot < Inventory.MAIN_START || mapSlot >= Inventory.OFFHAND) return "map slot must be 9..44";
			oldId = MapView.mapIdIn(mapSlot);
			if (oldId == null) return "no map in slot " + mapSlot;
			if (Inventory.count(Items.GLASS_PANE) <= 0) {
				fail("no glass pane", Items.GLASS_PANE);
				return "no glass pane";
			}
			return null;
		}

		@Override
		boolean accepts(Container c) {
			return c.getType() == ContainerType.CARTOGRAPHY_TABLE && Inventory.topSlots(c) == 3;
		}

		@Override
		List<InventoryAction> act() {
			if (taken) return null;
			if (topStack(0) == null) {
				if (Inventory.stack(mapSlot) == null || !oldId.equals(MapView.mapIdIn(mapSlot))) {
					fail("the map left slot " + mapSlot);
					return null;
				}
				return List.of(shift(id(), slotOf(mapSlot))); // a filled map goes to the map slot (0)
			}
			if (topStack(1) == null) {
				int pane = -1;
				for (int s = Inventory.MAIN_START; s < Inventory.OFFHAND && pane < 0; s++) if (Items.GLASS_PANE.equals(Inventory.item(s))) pane = s;
				if (pane < 0) {
					fail("no glass pane", Items.GLASS_PANE);
					return null;
				}
				return List.of(shift(id(), slotOf(pane))); // panes go to slot 1; the rest come back when it closes
			}
			if (topStack(2) == null) {
				if (++waitResult > 60) fail("the table gives no locked map");
				return List.of();
			}
			if (storeSlot(null, -1) < 0 && Inventory.stack(mapSlot) != null) {
				fail("no free inventory slot");
				return null;
			}
			taken = true;
			return List.of(shift(id(), 2)); // the locked copy; post() swaps it into hotbar 8 if it lands elsewhere
		}

		@Override
		List<InventoryAction> post() {
			Integer id = MapView.mapIdIn(Inventory.MAP);
			if (id != null && !id.equals(oldId)) {
				lockedId = id;
				return null;
			}
			if (!swapped) {
				// the locked copy landed in another slot: swap it into hotbar 8
				for (int s = Inventory.MAIN_START; s < Inventory.OFFHAND; s++) {
					Integer other = MapView.mapIdIn(s);
					if (s != Inventory.MAP && other != null && !other.equals(oldId)) {
						swapped = true;
						return List.of(new MoveToHotbarSlot(0, s, MoveToHotbarAction.SLOT_9));
					}
				}
			}
			if (++waitId > 60) {
				fail("no locked map in the map slot");
				return null;
			}
			return List.of();
		}

		@Override
		public Integer lockedMapId() {
			return lockedId;
		}
	}

	private static final class Arrange extends ContainerOp {
		private int units;

		Arrange() {
			super(null);
		}

		@Override
		List<InventoryAction> pre() {
			if (++units > 12) {
				fail("inventory layout did not settle");
				return null;
			}
			if (!Items.FILLED_MAP.equals(Inventory.item(Inventory.MAP))) {
				int s = find(Inventory.MAP, id -> Items.FILLED_MAP.equals(id), null);
				if (s >= 0) return swap(s, MoveToHotbarAction.SLOT_9);
			}
			for (Inventory.Tool t : Inventory.Tool.values()) {
				if (t.is(Inventory.item(t.slot))) continue;
				int s = find(t.slot, t::is, Items::durability);
				// never out of another kit tool's slot (that one holds its own kind) or the map's
				if (s >= 0 && s != Inventory.MAP && !kitSlotHeld(s)) return swap(s, key(t.slot));
			}
			if (Items.nutrition(Inventory.stack(Inventory.FOOD)) <= 0) {
				int s = find(Inventory.FOOD, Items::food, ItemStack::getAmount);
				if (s >= 0 && s != Inventory.MAP && !kitSlotHeld(s)) return swap(s, MoveToHotbarAction.SLOT_8);
			}
			if (!Inventory.totemInOffhand()) {
				int s = find(Inventory.OFFHAND, id -> Items.TOTEM.equals(id), null);
				if (s >= 0) return swap(s, MoveToHotbarAction.OFF_HAND);
			}
			return null;
		}

		/** Whether the slot is a kit tool's and holds that kind of tool. */
		private static boolean kitSlotHeld(int slot) {
			for (Inventory.Tool t : Inventory.Tool.values()) if (t.slot == slot && t.is(Inventory.item(slot))) return true;
			return false;
		}

		private static List<InventoryAction> swap(int slot, MoveToHotbarAction to) {
			return List.of(new MoveToHotbarSlot(0, slot, to));
		}

		/** The slot (9..45, not {@code except}) with a matching item, highest {@code rank} first; -1 when none. */
		private static int find(int except, Predicate<String> test, ToIntFunction<ItemStack> rank) {
			int best = -1, bestRank = Integer.MIN_VALUE;
			for (int s = Inventory.MAIN_START; s <= Inventory.OFFHAND; s++) {
				if (s == except) continue;
				ItemStack st = Inventory.stack(s);
				String id = Items.id(st);
				if (id == null || !test.test(id)) continue;
				int r = rank == null ? 0 : rank.applyAsInt(st);
				if (r > bestRank) {
					bestRank = r;
					best = s;
				}
			}
			return best;
		}

		@Override
		List<InventoryAction> act() {
			return null;
		}
	}
}
