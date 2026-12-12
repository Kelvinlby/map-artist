package plugin.kelvinlby.mapartist.build.service;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity;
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
 *   <li>an elytra is worn or carried with durability for the trip and {@link #RESERVE} more (a glide wears 1 a second);</li>
 *   <li>the straight line to the goal has at least {@link BounceLeg#MIN_RUNWAY} blocks of clear runway from here.</li>
 * </ul>
 * A bounce is: the elytra put on (if not worn), the bounce, the elytra taken off again only when a chestplate is
 * carried (see {@link Elytra#wear}). A failure at any point ends the leg and the walk walks from there.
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
		if (!MapArtistPlugin.CONFIG.get().engine.elytraBounce || !active.getAsBoolean()) return null;
		if (!BOT.isOnGround() || BOT.isTouchingWater() || BOT.isFallFlying()) return null;
		if (CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0) return null;
		var player = CACHE.getPlayerCache().getThePlayer();
		if (player == null || player.getFood() <= 6) return null;
		double gx = goal.x() + 0.5, gz = goal.z() + 0.5;
		double x = BOT.getX(), z = BOT.getZ();
		double dist = Math.hypot(gx - x, gz - z);
		if (dist < BounceLeg.MIN_RUNWAY + 3) return null;
		if (Elytra.kitDurability() < need(dist)) return null;
		int floorY = (int) Math.floor(BOT.getY() + 1.0E-5);
		if (Math.abs(BOT.getY() - floorY) > 1.0E-3) return null; // on a slab or a path block: not the flat floor
		double runway = BounceLeg.runway(WalkWorld.current(), x, z, gx, gz, floorY);
		if (runway < BounceLeg.MIN_RUNWAY) return null;
		LOG.info("MapArtist: bouncing toward {}, {} m, {} m runway clear", goal, Math.round(dist), Math.round(runway));
		return new Leg(gx, gz, floorY);
	}

	/** Put on, bounce, take off. */
	private static final class Leg implements Walker.Leg {
		private final double gx, gz;
		private final int floorY;
		private Activity wear = Elytra.wear(true);
		private BounceLeg bounce;
		private Activity takeOff;
		private String status = "putting the elytra on";

		Leg(double gx, double gz, int floorY) {
			this.gx = gx;
			this.gz = gz;
			this.floorY = floorY;
		}

		@Override
		public boolean tick() {
			if (wear != null) {
				Activity.Status s = wear.tick();
				if (s == Activity.Status.RUNNING) return false;
				if (s == Activity.Status.FAILED) {
					LOG.warn("MapArtist: no bounce: {}", wear.failure());
					status = wear.failure();
					wear = null;
					takeOff = Elytra.wear(false);
				} else {
					wear = null;
					bounce = new BounceLeg(this, Walker.INPUT_PRIORITY + 1, gx, gz, floorY);
				}
			}
			if (bounce != null) {
				boolean over = bounce.tick();
				status = bounce.status();
				if (!over) return false;
				bounce = null;
				takeOff = Elytra.wear(false);
			}
			if (takeOff != null) {
				Activity.Status s = takeOff.tick();
				if (s == Activity.Status.RUNNING) return false;
				if (s == Activity.Status.FAILED) LOG.warn("MapArtist: {}", takeOff.failure());
				takeOff = null;
			}
			return true;
		}

		@Override
		public void abort() {
			if (wear != null) wear.abort();
			// a bounce cut off mid-air: the walk that replaces it lands the bot; AutoArmor comes back once the elytra is
			// off (the next bounce's take-off, or the end of the task)
			if (takeOff != null) takeOff.abort();
		}

		@Override
		public String status() {
			return status;
		}
	}
}
