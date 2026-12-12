package plugin.kelvinlby.mapartist.build;

import com.google.gson.JsonObject;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything persisted in {@code plugins/map-artist/task.json} (build-state-machine.md §7). Written atomically on every
 * state change and at least every 5 s while running. Progress on resume comes from the map bytes, not from here.
 */
public class TaskRecord {
	public BuildTask task;
	/** {@link State} name. */
	public State state = State.VALIDATE;
	/** Set while PAUSED: why, and the item when the reason is a supply. */
	public String pausedReason;
	public String pausedItem;
	public int tripIndex, loadIndex, holdRow = -1;
	/** The map being built (null before CREATE_MAP), and the locked copy after LOCK_MAP. */
	public Integer mapId, productMapId;
	public List<Integer> verifiedTrips = new ArrayList<>();
	/** Pixel indexes ({@code x + 128 * y}) recorded as defects. */
	public List<Integer> defects = new ArrayList<>();
	/** ModuleGuard's saved settings, opaque to everyone else. */
	public JsonObject savedModules;
	/** Whether ControlLock is on (re-applied on resume). */
	public boolean controlLocked;
	/** Items deposited at DUMP_INVENTORY, to take back at RESTORE. */
	public List<ItemCount> originalItems = new ArrayList<>();
	/** The xp bath lever may have been left on (§6.4). */
	public boolean leverOn;
	/**
	 * The task's unlocked map was put in the product chest by a HANDOVER (account swap): the next account takes it from
	 * there at FETCH_MAP instead of an empty map.
	 */
	public boolean mapHandedOver;
	/** Where the bot died, while its drops are not recovered. */
	public BlockPos deathPos;
	public long deathTimeMs;
	/** True once FINAL_VERIFY passed in this session; cleared on every disconnect and never trusted after a restart. */
	public transient boolean finalVerifiedThisSession;
	public Counters counters = new Counters();

	public record ItemCount(String item, int count) {}

	public static class Counters {
		public long placed, mined, holds, loads, startedAtMs;
		/** Horizontal distance moved while the task ran (status.task.metersWalked). */
		public double metersWalked;
		public int deaths, totemPops, reHolds;
	}

	public enum State {
		VALIDATE, LOCK_CONTROL, GUARD_MODULES, DUMP_INVENTORY, EQUIP, FETCH_MAP, PLAN, CREATE_MAP,
		NEXT_TRIP, SERVICE_STOP, RESTOCK, TO_BAND, EDIT, COLLECT, AUDIT, TO_LANE, HOLD, VERIFY,
		FINAL_VERIFY, LOCK_MAP, DELIVER, CLEANUP, RESTORE, HANDOVER, DONE, FAILED, CANCELLED, PAUSED;

		public boolean terminal() { return this == DONE || this == FAILED || this == CANCELLED; }
	}
}
