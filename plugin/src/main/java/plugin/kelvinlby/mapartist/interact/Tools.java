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
		java.util.function.Predicate<ItemStack> usable = gate == null ? usable0 : s -> usable0.test(s) && (s == null || gate.test(s));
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
				int t = breakTicks(block, item);
				if (t >= 0 && (best < 0 || t < best)) best = t;
			}
			return best;
		};
	}
}
