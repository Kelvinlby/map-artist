package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Inventory.Tool;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.build.io.XpSense;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Map;

/**
 * Mending at the xp bath (build-state-machine.md §6.4): feet in {@code xpBath}, lever at {@code xpBath} or the block
 * above; the bath started, then each damaged mending kit tool (pickaxe, shovel, axe) is held in turn - mending only
 * repairs the held item (the offhand keeps the totem) - until it is full or 5 s pass without gain; the bath ALWAYS
 * stopped before leaving. {@code record.leverOn} (the bath may run) is set before the first click and cleared once the
 * bath is seen stopped. Finishes DONE after it is stopped; {@link #gained()} and {@link #leverMissing()} tell the caller
 * whether the bath worked (else it swaps the tool).
 * <p>
 * <b>Started and stopped by its effect, not its lever.</b> A machine may run with the lever on or off, or react to the
 * lever's changes rather than its position, so the lever's state proves nothing. To start: click (unless it already
 * runs) and wait up to {@link #START_WAIT} for an xp bottle near the bath ({@link XpSense}) or a tool gaining durability;
 * none, click again (up to {@link #TRIES}). To stop: click, then wait for {@link #STOP_QUIET} without a new bottle
 * (bottles fired within {@link #CLICK_GRACE} of the click were already on their way); one comes, click again. The lever
 * position seen running is remembered ({@code record.xpOnPowered}) as the first guess for the next start and stop; the
 * config's {@code platform.xpLeverInverted} is only the guess before that.
 * <p>
 * With {@code mend = false} it only switches the lever off (the "lever left on" need).
 * <p>
 * "On" and "off" are the bath's, not the lever's: on an inverted machine (platform.xpLeverInverted) the bath runs while
 * the lever is unpowered, so "on" is the lever off ({@link #running}).
 */
public final class Mend implements Activity {
	private static final long NO_GAIN_MILLIS = 5_000;
	/** Longest wait after a click for the bath to show it runs (a bottle or a gain). */
	private static final long START_WAIT = 4_000;
	/** Quiet time after a click that proves the bath stopped. */
	private static final long STOP_QUIET = 3_500;
	/** Bottles appearing this soon after a click were fired before it. */
	private static final long CLICK_GRACE = 300;
	/** Clicks per start or stop before giving up. */
	private static final int TRIES = 4;

	private enum Phase { WALK, FIND, NEXT, SELECT, ON, MEND, OFF, DONE }

	private final BuildContext ctx;
	private final ServiceLayer service;
	private final boolean mend;
	private Phase phase = Phase.WALK;
	private Activity walk;
	private BlockPos lever;
	private final Toggle toggle = new Toggle();
	private final ArrayDeque<Tool> queue = new ArrayDeque<>();
	private Tool tool;
	private int best = -1;
	/** Per tool held here: durability when it was first selected, and the best seen. */
	private final Map<Tool, int[]> seen = new EnumMap<>(Tool.class);
	private long lastGain;
	private boolean leverMissing;
	private String failure;

	/**
	 * Brings the bath to a wanted state by its effect: one click, then watch; another click when it did not change.
	 * Each call: 1 when the bath is seen in the wanted state, 0 while working, -1 when it cannot (no lever, out of reach,
	 * still wrong after {@link #TRIES} clicks).
	 */
	private final class Toggle {
		long clickedAt;
		int clicks;
		boolean started;

		void reset() {
			clickedAt = 0;
			clicks = 0;
			started = false;
		}

		int to(boolean want) {
			if (lever == null || WorldView.leverPowered(lever) == null) return -1;
			long now = System.currentTimeMillis();
			Hands.still(Mend.this);
			if (!started) {
				started = true;
				// already as wanted? running shows within a moment; stopped needs the quiet time, so a stop always clicks
				// unless the lever already reads "off" by the polarity known so far and nothing fired lately
				boolean runs = XpSense.firedWithin(2_500) || gainedSince(now - 2_500);
				if (want && runs) return 1;
				if (!want && !runs && Boolean.FALSE.equals(running(ctx, lever))) {
					clickedAt = now; // verify the quiet without a click
					return 0;
				}
				return click(now);
			}
			long since = now - clickedAt;
			if (want) {
				if (XpSense.lastBottle() > clickedAt || gainedSince(clickedAt)) {
					learn(true);
					return 1;
				}
				if (since < START_WAIT) return 0;
			} else {
				if (XpSense.lastBottle() > clickedAt + CLICK_GRACE) {
					if (since < CLICK_GRACE + 600) return 0; // let a second bottle confirm before clicking again
					return click(now);
				}
				if (since < STOP_QUIET) return 0;
				learn(false);
				return 1;
			}
			return click(now);
		}

		private int click(long now) {
			if (clicks >= TRIES || !Hands.inReach(lever)) return -1;
			Hands.click(Mend.this, lever);
			clicks++;
			clickedAt = now;
			return 0;
		}

		/** Remembers which lever position the bath runs with, from what it was just seen doing. */
		private void learn(boolean runs) {
			Boolean powered = WorldView.leverPowered(lever);
			if (powered == null) return;
			Boolean onPowered = runs ? powered : !powered;
			if (!onPowered.equals(ctx.record.xpOnPowered)) {
				ctx.record.xpOnPowered = onPowered;
				service.save();
			}
		}
	}

	/** When a tool held here last gained durability (wall clock ms). */
	private long gainedAt;

	private boolean gainedSince(long t) {
		return gainedAt > t;
	}

	Mend(BuildContext ctx, ServiceLayer service, boolean mend) {
		this.ctx = ctx;
		this.service = service;
		this.mend = mend;
	}

	/** True when any tool gained durability here. */
	public boolean gained() {
		for (int[] v : seen.values()) if (v[1] > v[0]) return true;
		return false;
	}

	/** True when no lever was found at the bath. */
	public boolean leverMissing() {
		return leverMissing;
	}

	/**
	 * Whether the xp bath runs, from its lever: powered, or (platform.xpLeverInverted, an inverted machine) not powered;
	 * null when there is no lever. Every on and off in mending is the bath's, never the lever's raw state.
	 */
	static Boolean running(BuildContext ctx, BlockPos lever) {
		Boolean powered = lever == null ? null : WorldView.leverPowered(lever);
		if (powered == null) return null;
		Boolean onPowered = ctx.record.xpOnPowered;
		return onPowered != null ? powered == onPowered : powered ^ ctx.task.xpLeverInverted;
	}

	static BlockPos findLever(BlockPos bath) {
		if (bath == null) return null;
		if (WorldView.leverPowered(bath) != null) return bath;
		if (WorldView.leverPowered(bath.above()) != null) return bath.above();
		return null;
	}

	@Override
	public Status tick() {
		switch (phase) {
			case WALK -> {
				if (ctx.task.xpBath == null) {
					ctx.record.leverOn = false;
					leverMissing = true;
					phase = Phase.DONE;
					return Status.DONE;
				}
				if (walk == null) walk = Steps.walk(ctx.walker, ctx.task.xpBath);
				Status s = walk.tick();
				if (s == Status.FAILED) {
					failure = walk.failure();
					return Status.FAILED;
				}
				if (s == Status.RUNNING) return s;
				phase = Phase.FIND;
				return Status.RUNNING;
			}
			case FIND -> {
				lever = findLever(ctx.task.xpBath);
				if (lever == null) {
					leverMissing = true;
					ctx.reporter.warn("xp bath lever missing", null);
					setLeverOn(false);
					phase = Phase.DONE;
					return Status.DONE;
				}
				if (mend) {
					for (Tool t : Tool.values()) {
						int d = t.durability(), max = t.maxDurability();
						if (d >= 0 && t.mending() && max > 0 && d < max) queue.add(t);
					}
				}
				phase = queue.isEmpty() ? Phase.OFF : Phase.NEXT;
				toggle.reset();
				return Status.RUNNING;
			}
			case NEXT -> {
				tool = queue.poll();
				if (tool == null) {
					toggle.reset();
					phase = Phase.OFF;
				} else {
					phase = Phase.SELECT;
				}
				return Status.RUNNING;
			}
			case SELECT -> {
				Hands.still(this);
				if (tool.durability() < 0) {
					phase = Phase.NEXT;
					return Status.RUNNING;
				}
				if (Hands.select(this, tool.hotbar())) {
					best = tool.durability();
					seen.putIfAbsent(tool, new int[] {best, best});
					lastGain = System.currentTimeMillis();
					// the lever stays on from one tool to the next
					phase = ctx.record.leverOn && (XpSense.firedWithin(2_500) || gainedSince(System.currentTimeMillis() - 2_500)) ? Phase.MEND : Phase.ON;
					if (phase == Phase.MEND) service.mending = true;
					else toggle.reset();
				}
				return Status.RUNNING;
			}
			case ON -> {
				setLeverOn(true);
				if (tool != null) {
					int d = tool.durability();
					if (d > best) { // the tool gains: the bath runs
						best = d;
						gainedAt = System.currentTimeMillis();
						if (seen.get(tool) != null) seen.get(tool)[1] = d;
					}
				}
				int r = toggle.to(true);
				if (r < 0) {
					ctx.reporter.warn("xp bath does not start (no bottle after " + TRIES + " clicks)", null);
					toggle.reset();
					phase = Phase.OFF;
				} else if (r > 0) {
					service.mending = true;
					lastGain = System.currentTimeMillis();
					phase = Phase.MEND;
				}
				return Status.RUNNING;
			}
			case MEND -> {
				Hands.still(this);
				if (!Hands.select(this, tool.hotbar())) return Status.RUNNING;
				int d = tool.durability();
				int max = tool.maxDurability();
				if (d > best) {
					best = d;
					lastGain = System.currentTimeMillis();
					gainedAt = lastGain;
					seen.get(tool)[1] = d;
				}
				if (d < 0 || (max > 0 && d >= max) || System.currentTimeMillis() - lastGain >= NO_GAIN_MILLIS) phase = Phase.NEXT;
				return Status.RUNNING;
			}
			case OFF -> {
				int r = toggle.to(false);
				if (r == 0) return Status.RUNNING;
				service.mending = false;
				if (r < 0) {
					// Leave leverOn set: the "lever left on" need comes back for it
					failure = "could not stop the xp bath (bottles still coming after " + TRIES + " clicks)";
					ctx.reporter.warn(failure, null);
					return Status.FAILED;
				}
				setLeverOn(false);
				phase = Phase.DONE;
				return Status.DONE;
			}
			default -> {
				return Status.DONE;
			}
		}
	}

	private void setLeverOn(boolean on) {
		if (ctx.record.leverOn == on) return;
		ctx.record.leverOn = on;
		service.save();
	}

	@Override public String failure() { return failure; }

	@Override public boolean atSafePoint() { return phase == Phase.WALK || phase == Phase.DONE; }

	@Override
	public void abort() {
		if (walk != null) walk.abort();
		service.mending = false;
		if (lever != null && ctx.record.leverOn) {
			// One click if it reads on and is in reach; leverOn stays set until the lever is seen off
			if ((XpSense.firedWithin(2_500) || Boolean.TRUE.equals(running(ctx, lever))) && Hands.inReach(lever)) Hands.click(this, lever);
		}
		phase = Phase.DONE;
	}
}
