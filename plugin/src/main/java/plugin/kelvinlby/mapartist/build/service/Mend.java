package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Elytra;
import plugin.kelvinlby.mapartist.build.io.Inventory.Tool;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Map;

/**
 * Mending at the xp bath (build-state-machine.md §6.4): feet in {@code xpBath}, lever at {@code xpBath} or the block
 * above, lever switched on only if it reads off; then each damaged mending kit tool (pickaxe, shovel, axe) is held in
 * turn - mending only repairs the held item (the offhand keeps the totem) - until it is full or 5 s pass without gain;
 * then a damaged mending elytra: worn (put on for it if needed) with the food selected, so every orb goes to it, until
 * full or 5 s pass without gain, and taken off again if a chestplate is carried; the lever ALWAYS switched off before
 * leaving. {@code record.leverOn} is set before the first
 * click and cleared once the lever reads off. Finishes DONE after the lever is off; {@link #gained()} and
 * {@link #leverMissing()} tell the caller whether the bath worked (else it swaps the tool).
 * <p>
 * With {@code mend = false} it only switches the lever off (the "lever left on" need).
 */
public final class Mend implements Activity {
	private static final long NO_GAIN_MILLIS = 5_000;

	private enum Phase { WALK, FIND, NEXT, SELECT, ON, MEND, E_WEAR, E_ON, E_MEND, E_OFF, OFF, DONE }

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
	private Activity wear;
	private int elytraStart = -1, elytraBest = -1;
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

	/** True when any tool gained durability here. */
	public boolean gained() {
		for (int[] v : seen.values()) if (v[1] > v[0]) return true;
		return elytraBest > elytraStart && elytraStart >= 0;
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
				phase = queue.isEmpty() ? afterTools() : Phase.NEXT;
				toggle.reset();
				return Status.RUNNING;
			}
			case NEXT -> {
				tool = queue.poll();
				if (tool == null) {
					toggle.reset();
					phase = afterTools();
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
					phase = Boolean.TRUE.equals(WorldView.leverPowered(lever)) && ctx.record.leverOn ? Phase.MEND : Phase.ON;
					if (phase == Phase.MEND) service.mending = true;
				}
				return Status.RUNNING;
			}
			case ON -> {
				setLeverOn(true);
				int r = toggle.to(true);
				if (r < 0) {
					ctx.reporter.warn("xp bath lever does not switch on", null);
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
					seen.get(tool)[1] = d;
				}
				if (d < 0 || (max > 0 && d >= max) || System.currentTimeMillis() - lastGain >= NO_GAIN_MILLIS) phase = Phase.NEXT;
				return Status.RUNNING;
			}
			case E_WEAR -> {
				if (wear == null) wear = Elytra.wear(true);
				Status s = wear.tick();
				if (s == Status.RUNNING) return s;
				wear = null;
				if (s == Status.FAILED) {
					ctx.reporter.warn("xp bath: could not put the elytra on", null);
					toggle.reset();
					phase = Phase.OFF;
					return Status.RUNNING;
				}
				phase = Phase.E_ON;
				return Status.RUNNING;
			}
			case E_ON -> {
				Hands.still(this);
				if (!Hands.select(this, Hands.FOOD)) return Status.RUNNING;
				elytraBest = Elytra.kitDurability();
				if (elytraStart < 0) elytraStart = elytraBest;
				if (Boolean.TRUE.equals(WorldView.leverPowered(lever)) && ctx.record.leverOn) {
					service.mending = true;
					lastGain = System.currentTimeMillis();
					phase = Phase.E_MEND;
					return Status.RUNNING;
				}
				setLeverOn(true);
				int r = toggle.to(true);
				if (r < 0) {
					ctx.reporter.warn("xp bath lever does not switch on", null);
					toggle.reset();
					phase = Phase.OFF;
				} else if (r > 0) {
					service.mending = true;
					lastGain = System.currentTimeMillis();
					phase = Phase.E_MEND;
				}
				return Status.RUNNING;
			}
			case E_MEND -> {
				Hands.still(this);
				if (!Hands.select(this, Hands.FOOD)) return Status.RUNNING;
				int d = Elytra.kitDurability();
				if (d > elytraBest) {
					elytraBest = d;
					lastGain = System.currentTimeMillis();
				}
				var st = Elytra.chest();
				int max = st == null ? -1 : plugin.kelvinlby.mapartist.build.io.Items.maxDamage(st);
				if (!Elytra.worn() || (max > 0 && d >= max) || System.currentTimeMillis() - lastGain >= NO_GAIN_MILLIS) phase = Phase.E_OFF;
				return Status.RUNNING;
			}
			case E_OFF -> {
				// lever first (no orb wasted on nothing), then the elytra off if a chestplate is carried
				int r = toggle.to(false);
				if (r == 0) return Status.RUNNING;
				service.mending = false;
				if (r < 0) {
					failure = "could not switch the xp bath lever off";
					return Status.FAILED;
				}
				setLeverOn(false);
				if (wear == null) wear = Elytra.wear(false);
				Status s = wear.tick();
				if (s == Status.RUNNING) return s;
				wear = null;
				phase = Phase.DONE;
				return Status.DONE;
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

	/** After the tools: the elytra if it is mending and damaged (and this visit mends), else the lever off. */
	private Phase afterTools() {
		if (!mend) return Phase.OFF;
		var st = Elytra.kit();
		if (st == null || !Elytra.kitMending()) return Phase.OFF;
		int max = plugin.kelvinlby.mapartist.build.io.Items.maxDamage(st);
		return max > 0 && Elytra.kitDurability() < max ? Phase.E_WEAR : Phase.OFF;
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
		if (wear != null) wear.abort();
		service.mending = false;
		if (lever != null && ctx.record.leverOn) {
			// One click if it reads on and is in reach; leverOn stays set until the lever is seen off
			if (Boolean.TRUE.equals(WorldView.leverPowered(lever)) && Hands.inReach(lever)) Hands.click(this, lever);
		}
		phase = Phase.DONE;
	}
}
