package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.build.io.TaskStore;
import plugin.kelvinlby.mapartist.build.io.TickClock;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.navigate.Walker;

import java.util.Map;

/** Everything a step of the build can use. Built by the machine for one task; fields are set as the task goes on. */
public final class BuildContext {
	public final BuildTask task;
	public final BuildSettings settings;
	public final Cell cell;
	public final TaskRecord record;
	public final TaskStore store;
	public final Walker walker;
	public final WorldView world;
	public final TickClock clock;
	public final Reporter reporter;
	/** Null until PLAN. */
	public BuildPlanner planner;

	public BuildContext(TaskRecord record, TaskStore store, Walker walker, WorldView world, TickClock clock, Reporter reporter) {
		this.task = record.task;
		this.settings = record.task.settings;
		this.cell = record.task.cell();
		this.record = record;
		this.store = store;
		this.walker = walker;
		this.world = world;
		this.clock = clock;
		this.reporter = reporter;
	}

	/** Sends {@code event: task} and logs. */
	public interface Reporter {
		void event(String kind, String reason, Object detail);

		/** A supply request to the website: item id -> amount short. Sent as {@code event: task} kind {@code supply}. */
		default void supply(Map<String, Integer> shortfall) { event("supply", "stock short", shortfall); }

		default void warn(String reason, Object detail) { event("warning", reason, detail); }
	}
}
