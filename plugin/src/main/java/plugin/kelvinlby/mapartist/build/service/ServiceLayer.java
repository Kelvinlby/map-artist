package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;

/**
 * The service layer (build-state-machine.md §6): keeps the set of needs, detects them every tick and from ZenithProxy
 * events (it subscribes to TotemPop, NoTotems, ClientDeath, damage, ServerPlayerAttackedUs, VisualRangeEnter,
 * ServerRestarting itself while {@link #start}ed), and gives the activity that handles one. Kit handling for PREPARE
 * and RESTORE lives here too.
 */
public final class ServiceLayer {
	public enum At { HOLD_GAP, EDIT_GAP, DEPOT, ANY }

	public ServiceLayer(BuildContext ctx) { throw new UnsupportedOperationException("TODO service"); }

	public void start() { throw new UnsupportedOperationException("TODO service"); }

	/** Unsubscribe from events. */
	public void stop() { throw new UnsupportedOperationException("TODO service"); }

	/** Detect needs from the current state (food, tool, totem, map slot, health). Called every tick before the machine acts. */
	public void observe() { throw new UnsupportedOperationException("TODO service"); }

	/**
	 * The highest-priority need that may run at this point (EMERGENCY anywhere; in-place needs at HOLD_GAP; DUE_NOW at
	 * EDIT_GAP and DEPOT; DUE_AT_DEPOT only at DEPOT), or null.
	 */
	public Need due(At at) { throw new UnsupportedOperationException("TODO service"); }

	/** True when an EMERGENCY need is pending (the machine aborts HOLD / the current step). */
	public boolean emergency() { throw new UnsupportedOperationException("TODO service"); }

	/** The activity handling a need; the need is cleared when it finishes DONE (re-detected if still true). */
	public Activity handle(Need need) { throw new UnsupportedOperationException("TODO service"); }

	/** Look-ahead for the next load (§6.2): eat / mend / swap before it if it would cross a threshold. */
	public void planAhead(int blocksToMine, double metersToWalk) { throw new UnsupportedOperationException("TODO service"); }

	/** PREPARE.DUMP_INVENTORY: deposit everything not in the layout into dumpChest, recording it in record.originalItems. */
	public Activity dumpInventory() { throw new UnsupportedOperationException("TODO service"); }

	/** PREPARE.EQUIP: best pickaxe (and listed tools, spare), a totem into the offhand, a stack of food. */
	public Activity equip() { throw new UnsupportedOperationException("TODO service"); }

	/** RESTORE's inventory part: tools and spare food back, original items back if settings.restoreInventory, lever off. */
	public Activity returnKit() { throw new UnsupportedOperationException("TODO service"); }
}
