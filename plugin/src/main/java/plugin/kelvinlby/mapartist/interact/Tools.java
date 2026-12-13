package plugin.kelvinlby.mapartist.interact;

import com.zenith.mc.block.Block;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.navigate.walk.States;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner;

import static com.zenith.Globals.BOT;

/** Mining speed and tool choice, from ZenithProxy's break-speed model (efficiency, haste, fatigue, water and air in). */
public final class Tools {
	/** Blocks taking longer than this (20 s) are never mined on the way. */
	public static final int MAX_TICKS = 400;

	private Tools() {
	}

	/** Ticks the item takes to mine the block, or -1 when it cannot (unbreakable, or over {@link #MAX_TICKS}). */
	public static int breakTicks(Block block, ItemStack item) {
		float hardness = block.destroySpeed();
		if (hardness < 0) return -1;
		if (hardness == 0) return 1;
		double speed = BOT.getInteractions().blockBreakSpeed(block, item);
		if (!(speed > 0)) return -1;
		int ticks = (int) Math.ceil(1 / speed);
		return ticks > MAX_TICKS ? -1 : ticks;
	}

	/** Blocks that drop something else (or nothing) unless mined with Silk Touch. */
	private static final java.util.Set<String> SILK = java.util.Set.of("grass_block", "mycelium", "podzol", "dirt_path",
		"farmland", "crimson_nylium", "warped_nylium", "stone", "deepslate", "clay", "gravel", "glowstone", "sea_lantern",
		"ice", "packed_ice", "blue_ice", "snow_block", "snow", "bookshelf", "chiseled_bookshelf", "melon", "mushroom_stem",
		"brown_mushroom_block", "red_mushroom_block", "amethyst_cluster", "large_amethyst_bud", "medium_amethyst_bud",
		"small_amethyst_bud", "sculk", "sculk_vein", "sculk_sensor", "calibrated_sculk_sensor", "sculk_catalyst",
		"sculk_shrieker", "turtle_egg", "campfire", "soul_campfire", "ender_chest", "beehive", "bee_nest", "glass", "glass_pane",
		"tinted_glass", "reinforced_deepslate");

	/** Whether the block drops something else (or nothing) unless mined with Silk Touch. */
	public static boolean needsSilk(Block block) {
		String n = block.name();
		return SILK.contains(n) || n.endsWith("_leaves") || n.endsWith("_ore") || n.endsWith("_glass") || n.endsWith("_glass_pane")
			|| n.startsWith("infested_") || n.contains("coral");
	}

	/** Whether the stack carries Silk Touch. */
	public static boolean silkTouch(ItemStack item) {
		if (Hotbar.empty(item) || item.getDataComponents() == null) return false;
		var e = item.getDataComponents().get(org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes.ENCHANTMENTS);
		if (e == null || e.getEnchantments() == null) return false;
		try {
			var silk = com.zenith.mc.enchantment.EnchantmentRegistry.SILK_TOUCH.get();
			return silk != null && e.getEnchantments().getOrDefault(silk.id(), 0) > 0;
		} catch (RuntimeException ex) {
			return false; // registry not received yet
		}
	}

	/**
	 * Whether mining the block with the stack (null: the bare hand) gives the block itself back: the right tool where the
	 * block drops nothing without one (concrete, terracotta...), Silk Touch where it drops something else (grass as dirt,
	 * leaves as saplings, stone as cobblestone...). Every mining takes only such a stack, however slow: a block that
	 * comes back as something else, or as nothing, is a block lost to its chest.
	 */
	public static boolean dropsItself(Block block, ItemStack item) {
		ItemStack it = Hotbar.empty(item) ? null : item;
		if (needsSilk(block) && !silkTouch(it)) return false;
		if (block.requiresCorrectToolForDrops()) {
			try {
				if (it == null || !BOT.getInteractions().hasCorrectToolForDrops(block, it)) return false;
			} catch (RuntimeException e) {
				return false;
			}
		}
		return true;
	}

	/** The hotbar slot (container slot 36-44) mining the block fastest, the held one on a tie; -1 when none can. */
	public static int bestHotbarSlot(Block block) {
		return bestHotbarSlot(block, s -> true);
	}

	/**
	 * Which stacks any mining may use, also the walker's own (paths dug through): set by the build module to keep tools
	 * above their reserve, so a walk never wears a tool out (it broke both lab shovels). Null or all: every stack.
	 */
	public static volatile java.util.function.Predicate<ItemStack> allowed = s -> true;

	/**
	 * The hotbar slot (container slot 36-44) whose stack {@code usable} accepts mining the block fastest, the held one
	 * on a tie; -1 when none can. An empty slot (the bare hand) is offered to {@code usable} as null.
	 */
	public static int bestHotbarSlot(Block block, java.util.function.Predicate<ItemStack> usable0) {
		java.util.function.Predicate<ItemStack> gate = allowed;
		// a stack takes part only when it is allowed (above its reserve) and gives the block itself back
		java.util.function.Predicate<ItemStack> usable = s -> usable0.test(s) && (gate == null || s == null || gate.test(s))
			&& dropsItself(block, s);
		int held = Hotbar.HOTBAR_START + Hotbar.selected();
		int best = -1, bestTicks = Integer.MAX_VALUE;
		int heldTicks = usable.test(Hotbar.empty(Hotbar.stack(held)) ? null : Hotbar.stack(held)) ? breakTicks(block, Hotbar.stack(held)) : -1;
		if (heldTicks >= 0) {
			best = held;
			bestTicks = heldTicks;
		}
		for (int i = Hotbar.HOTBAR_START; i < Hotbar.HOTBAR_START + 9; i++) {
			ItemStack st = Hotbar.stack(i);
			if (!usable.test(Hotbar.empty(st) ? null : st)) continue;
			int t = breakTicks(block, st);
			if (t >= 0 && t < bestTicks) {
				best = i;
				bestTicks = t;
			}
		}
		return best;
	}

	/**
	 * The walk planner's prices: for each state, the ticks the best hotbar tool takes, from copies of the hotbar taken
	 * now (the planner reads them on its own thread).
	 */
	public static WalkPlanner.BreakTime breakTime() {
		ItemStack[] hotbar = new ItemStack[9];
		for (int i = 0; i < 9; i++) hotbar[i] = Hotbar.stack(Hotbar.HOTBAR_START + i);
		java.util.function.Predicate<ItemStack> gate = allowed;
		return state -> {
			Block block = States.block(state);
			int best = -1;
			for (ItemStack item : hotbar) {
				if (gate != null && item != null && !Hotbar.empty(item) && !gate.test(item)) continue; // at its reserve
				if (!dropsItself(block, item)) continue; // would not give the block back: never dug through with it
				int t = breakTicks(block, item);
				if (t >= 0 && (best < 0 || t < best)) best = t;
			}
			return best;
		};
	}
}
