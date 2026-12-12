package plugin.kelvinlby.mapartist.build.io;

import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.ShiftClick;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.util.RequestFuture;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.control.ModuleGuard;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.navigate.Walker;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;

/**
 * The kit's elytra (build-state-machine.md §3): worn in the chest slot (player slot 6) or carried in a main inventory or
 * hotbar slot. While no chestplate is carried it simply stays worn; with one carried, it is put on for a bounce and taken
 * off after, and ZenithProxy's AutoArmor is paused meanwhile (it would put the chestplate back on mid-bounce).
 */
public final class Elytra {
	public static final String ID = "minecraft:elytra";
	/** Player inventory slot of the chest armor. */
	public static final int CHEST = 6;

	private Elytra() {}

	public static boolean is(String itemId) {
		return ID.equals(itemId);
	}

	/** Durability left of a stack that is an elytra, else -1. */
	public static int durability(ItemStack s) {
		return s != null && is(Items.id(s)) ? Items.durability(s) : -1;
	}

	/** The stack in the chest slot (null when empty). */
	public static ItemStack chest() {
		ItemStack s = Hotbar.stack(CHEST);
		return Hotbar.empty(s) ? null : s;
	}

	public static boolean worn() {
		return is(Items.id(chest()));
	}

	/** The carried (not worn) elytra slot (9..44) with the most durability left, or -1. */
	public static int carriedSlot() {
		int best = -1, bestDur = -1;
		for (int i = Inventory.MAIN_START; i < Inventory.OFFHAND; i++) {
			int d = durability(Inventory.stack(i));
			if (d > bestDur) {
				bestDur = d;
				best = i;
			}
		}
		return best;
	}

	/** The kit's elytra: the worn one, else the best carried one; null when none. */
	public static ItemStack kit() {
		if (worn()) return chest();
		int s = carriedSlot();
		return s < 0 ? null : Inventory.stack(s);
	}

	/** Durability left on the kit's elytra, -1 when there is none. */
	public static int kitDurability() {
		return durability(kit());
	}

	public static boolean kitMending() {
		ItemStack s = kit();
		return s != null && Items.mending(s);
	}

	/** A carried chestplate's slot (9..44), or -1. */
	public static int chestplateSlot() {
		for (int i = Inventory.MAIN_START; i < Inventory.OFFHAND; i++) {
			String id = Inventory.item(i);
			if (id != null && id.endsWith("_chestplate")) return i;
		}
		return -1;
	}

	/** A free main inventory slot (9..35), or -1. */
	static int freeMainSlot() {
		for (int i = Inventory.MAIN_START; i <= Inventory.MAIN_END; i++) if (Inventory.stack(i) == null) return i;
		return -1;
	}

	/** Puts the elytra on ({@code on}) or takes it off for the carried chestplate (when one is carried). */
	public static Activity wear(boolean on) {
		return new Wear(on, false);
	}

	/** Takes the elytra off into the inventory whatever else is carried (to put it away); a carried chestplate goes on. */
	public static Activity takeOff() {
		return new Wear(false, true);
	}

	/**
	 * One shift-click at a time in the player inventory (no screen open), each only after the bot has stood still with
	 * no movement keys and no sprint for two ticks (Grim's MultiActionsC flags clicks while moving), each waited for in
	 * the cache before the next.
	 * <ul>
	 *   <li>on: a chestplate (or anything else) in the chest slot goes to the inventory first, then the elytra is
	 *       shift-clicked onto the chest; AutoArmor is paused first when a chestplate is carried.</li>
	 *   <li>off: only with a chestplate carried (else the elytra stays worn): the elytra to the inventory, the chestplate
	 *       onto the chest, AutoArmor back on. {@link #takeOff} takes it off in any case.</li>
	 * </ul>
	 */
	private static final class Wear implements Activity {
		private final boolean on, force;
		private int still, waited, clicks;
		private String expect;
		private String failure;

		Wear(boolean on, boolean force) {
			this.on = on;
			this.force = force;
		}

		@Override
		public Status tick() {
			standStill();
			boolean moving = Math.hypot(BOT.getVelocity().getX(), BOT.getVelocity().getZ()) > 0.003 || BOT.isSprinting()
				|| !BOT.isOnGround() || BOT.isFallFlying();
			still = moving ? 0 : still + 1;
			if (expect != null) {
				// The last click's effect: the chest slot now holds what it should
				if (expect.equals(String.valueOf(Items.id(chest())))) {
					expect = null;
				} else if (++waited > 40) {
					return fail("the chest slot did not change");
				} else {
					return Status.RUNNING;
				}
			}
			if (on) {
				if (worn()) return Status.DONE;
				if (chestplateSlot() >= 0 || (chest() != null && !worn())) ModuleGuard.autoArmor(false);
				if (chest() != null) {
					if (freeMainSlot() < 0) return fail("no free slot for the chestplate");
					return click(CHEST, "null");
				}
				int slot = carriedSlot();
				if (slot < 0) return fail("no elytra");
				return click(slot, ID);
			}
			int plate = chestplateSlot();
			if (worn()) {
				if (plate < 0 && !force) return Status.DONE; // nothing to wear instead: the elytra stays on
				if (freeMainSlot() < 0) return fail("no free slot for the elytra");
				return click(CHEST, "null");
			}
			if (chest() == null && plate >= 0) return click(plate, Inventory.item(plate));
			ModuleGuard.autoArmor(true);
			return Status.DONE;
		}

		private Status click(int slot, String result) {
			if (still < 2 || INVENTORY.hasActiveRequest() || CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0)
				return Status.RUNNING;
			if (++clicks > 6) return fail("too many clicks");
			RequestFuture f = INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(Walker.INVENTORY_PRIORITY)
				.actions(new ShiftClick(slot, ShiftClickItemAction.LEFT_CLICK)).build());
			if (f == RequestFuture.rejected) return Status.RUNNING;
			expect = result;
			waited = 0;
			return Status.RUNNING;
		}

		private void standStill() {
			INPUTS.submit(InputRequest.builder().owner(this).input(Input.builder().build())
				.yaw(BOT.getYaw()).pitch(BOT.getPitch()).priority(Walker.INPUT_PRIORITY + 1).build());
		}

		private Status fail(String why) {
			failure = (on ? "put the elytra on: " : "take the elytra off: ") + why;
			if (!worn()) ModuleGuard.autoArmor(true);
			return Status.FAILED;
		}

		@Override public String failure() { return failure; }

		@Override public boolean atSafePoint() { return expect == null; }

		@Override
		public void abort() {
			if (!worn()) ModuleGuard.autoArmor(true);
		}
	}
}
