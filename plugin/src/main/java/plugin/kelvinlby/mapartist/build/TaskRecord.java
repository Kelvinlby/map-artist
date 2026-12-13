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
	/**
	 * The chestplate the bot wore before the task (item id), put into the dump chest so the elytra can stay on: worn
	 * again at RESTORE. Null when none.
	 */
	public String chestplate;
	/** The worn elytra came from the dump chest (it goes back there at RESTORE); false keeps an elytra of the bot's own on. */
	public boolean elytraFromDump;
	/** The xp bath lever may have been left on (§6.4). */
	public boolean leverOn;
	/**
	 * Blocks the bot placed outside the map's columns (scaffolding of walks, a placement gone astray), in the order
	 * placed: the recovery pass mines those still standing. Positions only the agent knows; never reported.
	 */
	public List<BlockPos> strays = new ArrayList<>();
	/**
	 * The task's unlocked map was put in the product chest by a HANDOVER (account swap): the next account takes it from
	 * there at FETCH_MAP instead of an empty map.
	 */
	public boolean mapHandedOver;
	/** RENAME is over for the locked map: renamed, or skipped (no name, no anvil, no xp and no xp bath). */
	public boolean renameDone;
	/** Where PREPARE.SURVEY goes when done: FETCH_MAP when preparing, the resumed state after a supply pause. */
	public State afterSurvey;
	/**
	 * The restock chests' contents by key as last read (at SURVEY, then at every chest op), so a key whose chest runs
	 * dry is taken from another chest holding it. Positions only the agent knows; never reported.
	 */
	public List<ChestRead> chests = new ArrayList<>();

	public static class ChestRead {
		public BlockPos pos;
		public java.util.Map<String, Integer> items = new java.util.LinkedHashMap<>();

		public ChestRead() {}

		public ChestRead(BlockPos pos, java.util.Map<String, Integer> items) {
			this.pos = pos;
			this.items = new java.util.LinkedHashMap<>(items);
		}
	}
	/**
	 * Columns (MapGeometry keys, as a bit set) last seen standing above the floor, or never seen at all: dead ones among
	 * them are mined back even where the world view cannot see them when a trip is planned. Null (an older record) =
	 * all of them.
	 */
	public long[] standing;
	/** The drops tracked on the platform with when each was first seen (io.Drops), so a restart keeps their ages. */
	public List<plugin.kelvinlby.mapartist.build.io.Drops.Tracked> drops = new ArrayList<>();
	/** Where the bot died, while its drops are not recovered. */
	public BlockPos deathPos;
	public long deathTimeMs;
	/** True once FINAL_VERIFY passed in this session; cleared on every disconnect and never trusted after a restart. */
	public transient boolean finalVerifiedThisSession;
	public Counters counters = new Counters();

	public record ItemCount(String item, int count) {}

	/** Whether column {@code key} may still stand (see {@link #standing}). */
	public boolean standing(int key) {
		return standing == null || (standing[key >> 6] & 1L << (key & 63)) != 0;
	}

	/** Records what a column was seen as. */
	public void seen(int key, boolean stands) {
		if (standing == null) {
			standing = new long[(plugin.kelvinlby.mapartist.build.plan.MapGeometry.KEYS + 63) / 64];
			java.util.Arrays.fill(standing, -1L);
		}
		if (stands) standing[key >> 6] |= 1L << (key & 63);
		else standing[key >> 6] &= ~(1L << (key & 63));
	}

	public static class Counters {
		public long placed, mined, holds, loads, startedAtMs;
		/** Horizontal distance moved while the task ran (status.task.metersWalked). */
		public double metersWalked;
		public int deaths, totemPops, reHolds;
	}

	public enum State {
		VALIDATE, LOCK_CONTROL, GUARD_MODULES, DUMP_INVENTORY, EQUIP, SURVEY, FETCH_MAP, PLAN, CREATE_MAP,
		NEXT_TRIP, SERVICE_STOP, RESTOCK, TO_BAND, EDIT, COLLECT, AUDIT, TO_LANE, HOLD, VERIFY,
		FINAL_VERIFY, LOCK_MAP, RENAME, DELIVER, CLEANUP, RESTORE, HANDOVER, DONE, FAILED, CANCELLED, PAUSED;

		public boolean terminal() { return this == DONE || this == FAILED || this == CANCELLED; }
	}
}
