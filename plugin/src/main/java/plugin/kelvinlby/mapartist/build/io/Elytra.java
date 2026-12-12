package plugin.kelvinlby.mapartist.build.io;

import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.ShiftClick;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.util.RequestFuture;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.navigate.Walker;

import java.util.function.IntSupplier;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;

/**
 * The kit's elytra (build-state-machine.md §3): worn in the chest slot (player slot 6) for the whole task, so it takes no
 * inventory slot. A chestplate worn before the task waits in the dump chest meanwhile (ServiceLayer's EQUIP and RESTORE).
 * It is carried only for a moment: taken from a chest, before it goes on, or after it came off to go back.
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

	/** Durability left on the worn elytra, -1 when none is worn. */
	public static int wornDurability() {
		return durability(chest());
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

	/** A free main inventory slot (9..35), or -1. */
	public static int freeMainSlot() {
		for (int i = Inventory.MAIN_START; i <= Inventory.MAIN_END; i++) if (Inventory.stack(i) == null) return i;
		return -1;
	}

	/** The best carried elytra put on (the chest slot must be empty). */
	public static Activity putOn() {
		return new Click(Elytra::carriedSlot, "put the elytra on");
	}

	/** Whatever is in the chest slot shift-clicked into the inventory (a free slot needed). */
	public static Activity clearChest() {
		return new Click(() -> chest() == null ? -2 : CHEST, "take off the chest armor");
	}

	/** The armor in a carried slot put on the chest (the chest slot must be empty). */
	public static Activity wear(IntSupplier slot) {
		return new Click(slot, "put the chest armor on");
	}

	/**
	 * One shift-click in the player inventory (no screen open), sent only after the bot has stood still with no movement
	 * keys and no sprint for two ticks (Grim's MultiActionsC flags clicks while moving), then waited for in the cache:
	 * DONE once the clicked slot has changed. A slot of -2 means there is nothing to do (DONE), -1 that the item is
	 * missing (FAILED).
	 */
	private static final class Click implements Activity {
		private final IntSupplier slot;
		private final String what;
		private int still, waited, clicked = -1;
		private String before, failure;

		Click(IntSupplier slot, String what) {
			this.slot = slot;
			this.what = what;
		}

		@Override
		public Status tick() {
			INPUTS.submit(InputRequest.builder().owner(this).input(Input.builder().build())
				.yaw(BOT.getYaw()).pitch(BOT.getPitch()).priority(Walker.INPUT_PRIORITY + 1).build());
			boolean moving = Math.hypot(BOT.getVelocity().getX(), BOT.getVelocity().getZ()) > 0.003 || BOT.isSprinting()
				|| !BOT.isOnGround() || BOT.isFallFlying();
			still = moving ? 0 : still + 1;
			if (clicked >= 0) {
				if (!String.valueOf(Items.id(Hotbar.stack(clicked))).equals(before)) return Status.DONE;
				return ++waited > 40 ? fail("the slot did not change") : Status.RUNNING;
			}
			int s = slot.getAsInt();
			if (s == -2) return Status.DONE;
			if (s < 0) return fail("nothing to click");
			if (s == CHEST && freeMainSlot() < 0) return fail("no free slot");
			if (s != CHEST && chest() != null) return fail("the chest slot is taken");
			if (still < 2 || INVENTORY.hasActiveRequest() || CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0)
				return Status.RUNNING;
			RequestFuture f = INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(Walker.INVENTORY_PRIORITY)
				.actions(new ShiftClick(s, ShiftClickItemAction.LEFT_CLICK)).build());
			if (f == RequestFuture.rejected) return Status.RUNNING;
			clicked = s;
			before = String.valueOf(Items.id(Hotbar.stack(s)));
			waited = 0;
			return Status.RUNNING;
		}

		private Status fail(String why) {
			failure = what + ": " + why;
			return Status.FAILED;
		}

		@Override public String failure() { return failure; }

		@Override public boolean atSafePoint() { return clicked < 0; }

		@Override public void abort() {}
	}
}
