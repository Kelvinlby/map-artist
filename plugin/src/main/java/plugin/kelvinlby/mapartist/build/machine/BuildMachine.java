package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.TaskRunner;

import java.util.function.Consumer;

/**
 * The build state machine (build-state-machine.md §4-§7): one task, driven by {@link #tick()} on every
 * {@code ClientBotTick}. Owns the TaskRecord, persists it, resumes from task.json at startup and after reconnects.
 * While a task runs (not PAUSED) it submits an InputRequest every tick at Walker.INPUT_PRIORITY (I6) and keeps the
 * map deselected outside HOLD (I1).
 */
public final class BuildMachine implements TaskRunner {
	public BuildMachine() { throw new UnsupportedOperationException("TODO machine"); }

	/** Called on every ClientBotTick by MapArtistModule. */
	public void tick() { throw new UnsupportedOperationException("TODO machine"); }

	/** Load task.json at plugin start; a stored non-terminal task resumes once online. */
	public void loadStored() { throw new UnsupportedOperationException("TODO machine"); }

	@Override public void start(BuildTask task) { throw new UnsupportedOperationException("TODO machine"); }
	@Override public void cancel() { throw new UnsupportedOperationException("TODO machine"); }
	@Override public void releaseControl() { throw new UnsupportedOperationException("TODO machine"); }
	@Override public TaskStatus status() { throw new UnsupportedOperationException("TODO machine"); }
	@Override public InventoryStatus inventory() { throw new UnsupportedOperationException("TODO machine"); }
	@Override public void addListener(Consumer<TaskEvent> listener) { throw new UnsupportedOperationException("TODO machine"); }
}
