package plugin.kelvinlby.mapartist.build.control;

import com.google.gson.JsonObject;

/**
 * Remembers, changes and restores ZenithProxy module settings for a task (build-state-machine.md §4.1 GUARD_MODULES).
 * For the task: AutoMend off, AutoEat on (hungerThreshold 6, emergency net only), AutoTotem on, AutoRespawn on,
 * <b>AntiAFK off</b> and every other module that moves, looks, swings or switches items on its own while the bot works
 * (SpawnPatrol, AutoFish, Spinbot...) off. Saved values go to {@code TaskRecord.savedModules}, so a restart can restore them.
 */
public final class ModuleGuard {
	private ModuleGuard() {}

	/** Save the current settings and apply the task's. Returns the saved values. Applying twice keeps the first save. */
	public static JsonObject apply(JsonObject alreadySaved) { throw new UnsupportedOperationException("TODO control"); }

	/** Put back what {@link #apply} saved. */
	public static void restore(JsonObject saved) { throw new UnsupportedOperationException("TODO control"); }

	/**
	 * AntiAFK on while the task is PAUSED and idle (keeps 2b2t's AFK kick away), off while working. Does not touch the
	 * saved value.
	 */
	public static void antiAfk(boolean on) { throw new UnsupportedOperationException("TODO control"); }
}
