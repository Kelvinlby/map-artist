package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.io.Elytra;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.bounce.BounceLeg;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import java.util.function.BooleanSupplier;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The build's {@link Walker.Flight}: a walk over a long straight run of flat, clear floor starts with an elytra bounce
 * (navigate.bounce), which stops a few blocks short of the goal; the walk then finishes block-precise. Asked at the
 * start of every walk while a task works ({@code active}); it bounces only when all of these hold, else the walk walks:
 * <ul>
 *   <li>{@code engine.elytraBounce} is on (agent config);</li>
 *   <li>the bot stands on the ground, out of water, no container open, food above 6 (a sprint needs it);</li>
 *   <li>the elytra is worn (it is for the whole task) with durability for the trip and {@link #RESERVE} more (a glide
 *       wears about 1 a second);</li>
 *   <li>the straight line to the goal has at least {@link BounceLeg#MIN_RUNWAY} blocks of clear runway from here.</li>
 * </ul>
 * Wherever the bounce stops, the walk walks from there. A walk that keeps its last stretch on foot (drop pickups,
 * {@link Walker#walkTo(int, Integer, int, Walker.Options, double)}) bounces toward a point that far short of the goal,
 * with the same rules measured to that point: far from the drop it bounces, near it it walks.
 */
public final class ElytraTravel implements Walker.Flight {
	/** Durability kept on the elytra beyond a trip's need (a glide stops at 1 left). */
	public static final int RESERVE = 10;
	/** Bounce speed assumed for the durability estimate (blocks per second, low on purpose). */
	static final double SPEED = 15;

	private final BooleanSupplier active;

	public ElytraTravel(BooleanSupplier active) {
		this.active = active;
	}

	/** Durability a trip of {@code blocks} needs, reserve included. */
	public static int need(double blocks) {
		return (int) Math.ceil(blocks / SPEED) + 1 + RESERVE;
	}

	@Override
	public Walker.Leg leg(WalkPlanner.Goal goal, Walker.Options options) {
		return leg(goal, options, 0);
	}

	@Override
	public Walker.Leg leg(WalkPlanner.Goal goal, Walker.Options options, double onFoot) {
		if (!MapArtistPlugin.CONFIG.get().engine.elytraBounce || !active.getAsBoolean()) return null;
		if (!BOT.isOnGround() || BOT.isTouchingWater() || BOT.isFallFlying()) return null;
		if (CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0) return null;
		var player = CACHE.getPlayerCache().getThePlayer();
		if (player == null || player.getFood() <= 6) return null;
		double gx = goal.x() + 0.5, gz = goal.z() + 0.5;
		double x = BOT.getX(), z = BOT.getZ();
		double full = Math.hypot(gx - x, gz - z);
		if (onFoot > 0) {
			// aim short of the goal: the walk does the last onFoot blocks
			double[] aim = aimShort(x, z, gx, gz, onFoot);
			if (aim == null) return null;
			gx = aim[0];
			gz = aim[1];
		}
		double dist = Math.hypot(gx - x, gz - z);
		if (dist < BounceLeg.MIN_RUNWAY + 3) return null;
		if (Elytra.wornDurability() < need(dist)) return null;
		int floorY = (int) Math.floor(BOT.getY() + 1.0E-5);
		if (Math.abs(BOT.getY() - floorY) > 1.0E-3) return null; // on a slab or a path block: not the flat floor
		double runway = BounceLeg.runway(WalkWorld.current(), x, z, gx, gz, floorY);
		if (runway < BounceLeg.MIN_RUNWAY) return null;
		LOG.info("MapArtist: bouncing toward {}, {} m{}, {} m runway clear", goal, Math.round(dist),
			onFoot > 0 ? " (the last " + Math.round(full - dist) + " m on foot)" : "", Math.round(runway));
		return new Leg(gx, gz, floorY);
	}

	/** The point {@code onFoot} blocks short of (gx, gz) on the line from (x, z), or null when the goal is not farther. */
	static double[] aimShort(double x, double z, double gx, double gz, double onFoot) {
		double d = Math.hypot(gx - x, gz - z);
		if (d <= onFoot) return null;
		double k = (d - onFoot) / d;
		return new double[] {x + (gx - x) * k, z + (gz - z) * k};
	}

	/** The bounce as the walk's leg. */
	private static final class Leg implements Walker.Leg {
		private final BounceLeg bounce;

		Leg(double gx, double gz, int floorY) {
			bounce = new BounceLeg(this, Walker.INPUT_PRIORITY + 1, gx, gz, floorY);
		}

		@Override public boolean tick() { return bounce.tick(); }

		// a bounce cut off mid-air: the walk that replaces it lands the bot
		@Override public void abort() {}

		@Override public String status() { return bounce.status(); }
	}
}
