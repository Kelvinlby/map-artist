package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Small {@link Activity} building blocks: sequences built lazily, walks, waits. */
public final class Steps {
	private Steps() {}

	/** Finishes DONE at once. */
	public static Activity done() {
		return new Activity() {
			@Override public Status tick() { return Status.DONE; }
			@Override public void abort() {}
		};
	}

	/** Runs an action on its first tick, then DONE. */
	public static Activity run(Runnable action) {
		return new Activity() {
			@Override public Status tick() { action.run(); return Status.DONE; }
			@Override public void abort() {}
		};
	}

	/** FAILED at once with a reason (and the missing supply, or null). */
	public static Activity fail(String reason, String missing) {
		return new Activity() {
			@Override public Status tick() { return Status.FAILED; }
			@Override public String failure() { return reason; }
			@Override public String missingItem() { return missing; }
			@Override public void abort() {}
		};
	}

	/**
	 * Runs the steps in order. Each step is built only when its turn comes (from the state then); a supplier returning
	 * null is skipped. Fails with the first failing step.
	 */
	@SafeVarargs
	public static Seq seq(Supplier<Activity>... steps) {
		return new Seq(new ArrayList<>(Arrays.asList(steps)));
	}

	/** Builds the step only if the condition holds when its turn comes. */
	public static Supplier<Activity> when(BooleanSupplier condition, Supplier<Activity> step) {
		return () -> condition.getAsBoolean() ? step.get() : null;
	}

	/** A sequence of lazily built steps. */
	public static final class Seq implements Activity {
		private final List<Supplier<Activity>> steps;
		private int next;
		private Activity current;
		private String failure, missing;
		private Consumer<Activity> onDone;

		Seq(List<Supplier<Activity>> steps) {
			this.steps = steps;
		}

		/** Adds a step at the end. */
		public Seq then(Supplier<Activity> step) {
			steps.add(step);
			return this;
		}

		@Override
		public Status tick() {
			if (failure != null) return Status.FAILED;
			for (int guard = 0; guard < 64; guard++) {
				if (current == null) {
					if (next >= steps.size()) return Status.DONE;
					current = steps.get(next++).get();
					if (current == null) continue;
				}
				Status s = current.tick();
				if (s == Status.RUNNING) return s;
				if (s == Status.FAILED) {
					failure = current.failure() != null ? current.failure() : "step failed";
					missing = current.missingItem();
					current = null;
					return Status.FAILED;
				}
				Activity finished = current;
				current = null;
				if (onDone != null) onDone.accept(finished);
			}
			return Status.RUNNING;
		}

		/** Called with each step that finished DONE. */
		public Seq onStepDone(Consumer<Activity> listener) {
			this.onDone = listener;
			return this;
		}

		@Override public String failure() { return failure; }
		@Override public String missingItem() { return missing; }
		@Override public boolean atSafePoint() { return current == null || current.atSafePoint(); }

		@Override
		public void abort() {
			if (current != null) current.abort();
			current = null;
			next = steps.size();
		}
	}

	/** Walks with the walker; DONE on arrival (the walker then holds the block), FAILED otherwise. */
	public static Activity walk(Walker walker, int x, Integer y, int z, Walker.Options options) {
		return walk(walker, x, y, z, options, 0);
	}

	/** {@link #walk} whose last {@code onFoot} blocks are always walked (a bounce stops that far short): a walk to pick up drops. */
	public static Activity walkNear(Walker walker, int x, Integer y, int z, Walker.Options options, double onFoot) {
		return walk(walker, x, y, z, options, onFoot);
	}

	private static Activity walk(Walker walker, int x, Integer y, int z, Walker.Options options, double onFoot) {
		return new Activity() {
			private CompletableFuture<Walker.Result> future;
			private String failure;

			@Override
			public Status tick() {
				if (future == null) future = onFoot > 0 ? walker.walkTo(x, y, z, options, onFoot) : walker.walkTo(x, y, z, options);
				if (!future.isDone()) return Status.RUNNING;
				Walker.Result r = future.join();
				if (r.outcome() == Walker.Outcome.ARRIVED) return Status.DONE;
				failure = "walk to " + x + " " + (y == null ? "~" : y) + " " + z + ": " + r.message();
				return Status.FAILED;
			}

			@Override public String failure() { return failure; }

			@Override
			public void abort() {
				if (future != null && !future.isDone()) walker.cancel();
			}
		};
	}

	public static Activity walk(Walker walker, BlockPos pos) {
		return walk(walker, pos.getX(), pos.getY(), pos.getZ(), Walker.Options.DEFAULT);
	}

	/**
	 * Waits, standing still (input every tick), until the condition holds (DONE) or the time runs out (DONE, or FAILED
	 * with {@code timeoutFailure} when that is not null).
	 */
	public static Activity waitUntil(Object owner, BooleanSupplier condition, long millis, String timeoutFailure) {
		return new Activity() {
			private long start;

			@Override
			public Status tick() {
				if (start == 0) start = System.currentTimeMillis();
				if (condition.getAsBoolean()) return Status.DONE;
				if (System.currentTimeMillis() - start >= millis) return timeoutFailure == null ? Status.DONE : Status.FAILED;
				Hands.still(owner);
				return Status.RUNNING;
			}

			@Override public String failure() { return timeoutFailure; }
			@Override public void abort() {}
		};
	}

	/** Selects a hotbar index (never 8), then DONE. */
	public static Activity select(Object owner, int hotbar) {
		return new Activity() {
			private int ticks;

			@Override
			public Status tick() {
				if (Hands.select(owner, hotbar)) return Status.DONE;
				return ++ticks > 100 ? Status.FAILED : Status.RUNNING;
			}

			@Override public String failure() { return "could not select hotbar " + hotbar; }
			@Override public void abort() {}
		};
	}
}
