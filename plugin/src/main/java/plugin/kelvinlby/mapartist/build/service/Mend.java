package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

/**
 * Mending at the xp bath (build-state-machine.md §6.4): feet in {@code xpBath}, lever at {@code xpBath} or the block
 * above, pickaxe selected, lever switched on only if it reads off, stay until full durability or 5 s without gain, and
 * the lever ALWAYS switched off before leaving. {@code record.leverOn} is set before the first
 * click and cleared once the lever reads off. Finishes DONE after the lever is off; {@link #gained()} and
 * {@link #leverMissing()} tell the caller whether the bath worked (else it swaps the tool).
 * <p>
 * With {@code mend = false} it only switches the lever off (the "lever left on" need).
 */
public final class Mend implements Activity {
	private static final long NO_GAIN_MILLIS = 5_000;

	private enum Phase { WALK, FIND, SELECT, ON, MEND, OFF, DONE }

	private final BuildContext ctx;
	private final ServiceLayer service;
	private final boolean mend;
	private Phase phase = Phase.WALK;
	private Activity walk;
	private BlockPos lever;
	private final Toggle toggle = new Toggle();
	private int best = -1, startDurability = -1;
	private long lastGain;
	private boolean leverMissing;
	private String failure;

	/** A switch of the lever to a wanted state: one click, then up to 10 ticks for the chunk cache to show it. */
	private final class Toggle {
		int sinceClick = Integer.MAX_VALUE / 2, clicks;

		void reset() {
			sinceClick = Integer.MAX_VALUE / 2;
			clicks = 0;
		}

		/** 1 when the lever reads {@code want}, 0 while switching, -1 when it cannot (gone, out of reach, no change). */
		int to(boolean want) {
			Boolean powered = WorldView.leverPowered(lever);
			if (powered == null) return -1;
			if (powered == want) return 1;
			if (++sinceClick < 10) {
				Hands.still(Mend.this);
				return 0;
			}
			if (clicks >= 6 || !Hands.inReach(lever)) return -1;
			Hands.click(Mend.this, lever);
			clicks++;
			sinceClick = 0;
			return 0;
		}
	}

	Mend(BuildContext ctx, ServiceLayer service, boolean mend) {
		this.ctx = ctx;
		this.service = service;
		this.mend = mend;
	}

	/** True when the tool gained durability here. */
	public boolean gained() {
		return startDurability >= 0 && best > startDurability;
	}

	/** True when no lever was found at the bath. */
	public boolean leverMissing() {
		return leverMissing;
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
					ctx.reporter.warn("xp bath lever missing", ctx.task.xpBath.toShortString());
					setLeverOn(false);
					phase = Phase.DONE;
					return Status.DONE;
				}
				phase = mend ? Phase.SELECT : Phase.OFF;
				toggle.reset();
				return Status.RUNNING;
			}
			case SELECT -> {
				Hands.still(this);
				if (Inventory.toolDurability() < 0) {
					phase = Phase.OFF;
					return Status.RUNNING;
				}
				if (Hands.select(this, Hands.PICKAXE)) {
					phase = Phase.ON;
					startDurability = best = Inventory.toolDurability();
				}
				return Status.RUNNING;
			}
			case ON -> {
				setLeverOn(true);
				int r = toggle.to(true);
				if (r < 0) {
					ctx.reporter.warn("xp bath lever does not switch on", lever.toShortString());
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
				if (!Hands.select(this, Hands.PICKAXE)) return Status.RUNNING;
				int d = Inventory.toolDurability();
				int max = Items.maxDurability(Hotbar.stack(Inventory.PICKAXE));
				if (d > best) {
					best = d;
					lastGain = System.currentTimeMillis();
				}
				if (d < 0 || (max > 0 && d >= max) || System.currentTimeMillis() - lastGain >= NO_GAIN_MILLIS) {
					toggle.reset();
					phase = Phase.OFF;
				}
				return Status.RUNNING;
			}
			case OFF -> {
				int r = toggle.to(false);
				if (r == 0) return Status.RUNNING;
				service.mending = false;
				if (r < 0) {
					// Leave leverOn set: the "lever left on" need comes back for it
					failure = "could not switch the xp bath lever off";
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
			if (Boolean.TRUE.equals(WorldView.leverPowered(lever)) && Hands.inReach(lever)) Hands.click(this, lever);
		}
		phase = Phase.DONE;
	}
}
