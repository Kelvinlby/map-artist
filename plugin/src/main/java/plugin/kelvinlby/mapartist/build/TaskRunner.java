package plugin.kelvinlby.mapartist.build;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** What the agent API sees of the build machine. All methods are thread-safe (called from HTTP threads). */
public interface TaskRunner {
	/**
	 * Accept a task. Throws IllegalStateException when a task is already running (not terminal), IllegalArgumentException
	 * when the input is malformed (the full §1 validation runs in VALIDATE and ends in FAILED).
	 */
	void start(BuildTask task);

	/** Cancel the current task (§6.2 Cancel). No-op when there is none. */
	void cancel();

	/** Website "release control": turn ControlLock off without stopping the task (the task pauses until locked again). */
	void releaseControl();

	/**
	 * Account swap: the logged-in account gives the task back (map to the product chest, blocks to their chests, kit
	 * and its own items back, control unlocked) and the task waits {@code PAUSED(account swap)} until the next account
	 * is online. The future completes when that is done, at once when there is nothing to give back (no task, a
	 * terminal one, or offline). It never completes exceptionally.
	 */
	java.util.concurrent.CompletableFuture<Void> handover();

	/** Null when there is no task (none started, or a terminal one cleared). */
	TaskStatus status();

	/** Inventory summary for {@code status.inventory}; null when offline. */
	InventoryStatus inventory();

	void addListener(Consumer<TaskEvent> listener);

	/** build-state-machine.md §9, {@code status.task}. */
	record TaskStatus(String id, String state, int trip, int trips, int load, int loads, int holdRow,
					  int pixelsVerified, int defects, Integer mapId, Paused paused, long metersWalked) {}

	record Paused(String reason, String item) {}

	/** {@code event: task}. kind: done, failed, cancelled, paused, resumed, warning, defect, supply. */
	record TaskEvent(String id, String kind, String reason, Object detail) {}

	/**
	 * {@code status.inventory}: block counts by item id, tool durability left, food count, totem in offhand; during a task
	 * also the restock chests' last read contents ({@code chests}) and the remaining trips' estimated demand
	 * ({@code needed}), each null when unknown.
	 */
	record InventoryStatus(Map<String, Integer> items, List<Tool> tools, int food, boolean totem,
						   Map<String, Integer> chests, Map<String, Integer> needed) {
		public InventoryStatus withTask(Map<String, Integer> chests, Map<String, Integer> needed) {
			return new InventoryStatus(items, tools, food, totem, chests, needed);
		}
	}

	record Tool(String item, int durability, int maxDurability, boolean mending) {}
}
