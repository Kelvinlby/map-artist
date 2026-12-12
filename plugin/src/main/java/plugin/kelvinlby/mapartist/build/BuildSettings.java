package plugin.kelvinlby.mapartist.build;

import java.util.ArrayList;
import java.util.List;

/** Per-task thresholds and policies (build-state-machine.md §6, §8). Defaults are the design's. */
public class BuildSettings {
	public enum Recycle { SCARCE, ALL, NONE }
	public enum OnDefect { CONTINUE, FAIL }
	public enum OnMapLost { RESTART, FAIL }
	public enum OnPlayerAttack { DISCONNECT, FLEE }
	public enum OnStranger { IGNORE, PAUSE, DISCONNECT }
	public enum Cleanup { LEAVE, RECOVER }

	/** Server ticks to hold the map per standing row, counting only ticks with the map confirmed selected. */
	public int holdTicks = 20;
	/** Tool durability never goes below this. */
	public int toolReserve = 10;
	/** Food items carried below which a refill is due. */
	public int foodReserve = 16;
	public int healthLow = 10;
	public Recycle recycle = Recycle.SCARCE;
	public OnDefect onDefect = OnDefect.CONTINUE;
	public OnMapLost onMapLost = OnMapLost.RESTART;
	public OnPlayerAttack onPlayerAttack = OnPlayerAttack.DISCONNECT;
	public OnStranger onStranger = OnStranger.IGNORE;
	public Cleanup cleanup = Cleanup.LEAVE;
	/** One optional extra tool for hotbar 3 (item id, e.g. minecraft:shears); pickaxe, shovel and axe are the kit. */
	public List<String> tools = new ArrayList<>();
	/**
	 * Blocks broken in one tick when the held tool breaks them instantly (e.g. netherrack with an efficient netherite
	 * pickaxe): the current one plus others in reach. 1 = one at a time.
	 */
	public int instantBreaks = 3;
	/**
	 * Airplace every block (the server must allow placing against air): each goes straight to its level, no supports;
	 * level 0 still replaces the floor block (mined, the block placed in the hole).
	 */
	public boolean airplace = false;
	/** Carry one spare non-mending pickaxe. */
	public boolean spareTool = false;
	/** Shulker boxes used as palettes (§8). 0 = off. Not implemented yet: must be 0. */
	public int shulkers = 0;
	/** Sprint-jump on walks over 20 m. */
	public boolean sprintJump = true;
	/** Weapon item id for KillAura against mobs, or null to flee instead. */
	public String weapon = null;
	/** Take back the recorded original items at RESTORE. */
	public boolean restoreInventory = true;
	/** On cancel, put the unlocked map in the product chest. */
	public boolean deliverOnCancel = true;
}
