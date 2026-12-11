package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner;

import java.util.concurrent.CompletableFuture;

/** A walk as an {@link Activity}: DONE on ARRIVED, FAILED otherwise. Abort cancels the walk. */
final class WalkStep implements Activity {
	/** Walk only, nothing mined or placed, and hold the goal block after arriving. */
	static final Walker.Options HOLD = Walker.Options.WALK_ONLY;
	/** May mine its way (never places), e.g. across built rows after a rollback. Holds after arriving. */
	static final Walker.Options MINE = new Walker.Options(Walker.Options.WALK_ONLY.mode(), true, false, false, false,
		Walker.Options.WALK_ONLY.scaffold(), Walker.Options.WALK_ONLY.avoid(), false, 15_000, true);

	private final Walker walker;
	private final WalkPlanner.Goal goal;
	private final Walker.Options options;
	private CompletableFuture<Walker.Result> future;
	private String failure;

	WalkStep(Walker walker, int x, Integer y, int z, Walker.Options options) {
		this.walker = walker;
		this.goal = new WalkPlanner.Goal(x, y, z);
		this.options = options;
	}

	@Override
	public Status tick() {
		if (future == null) future = walker.walkTo(goal, options);
		if (!future.isDone()) return Status.RUNNING;
		Walker.Result r = future.join();
		if (r.outcome() == Walker.Outcome.ARRIVED) return Status.DONE;
		failure = "walk to " + goal + ": " + r.outcome() + " " + r.message();
		return Status.FAILED;
	}

	@Override
	public String failure() {
		return failure;
	}

	@Override
	public void abort() {
		if (future != null && !future.isDone()) walker.cancel();
	}
}
