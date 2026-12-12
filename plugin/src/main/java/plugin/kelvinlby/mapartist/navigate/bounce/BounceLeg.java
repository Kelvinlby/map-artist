package plugin.kelvinlby.mapartist.navigate.bounce;

import plugin.kelvinlby.mapartist.navigate.walk.BlockSource;
import plugin.kelvinlby.mapartist.navigate.walk.States;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import static com.zenith.Globals.BOT;

/**
 * One straight elytra bounce toward a goal column over flat ground, ending at rest a few blocks short of it (the walk
 * does the rest, block-precise). The runway is the straight line from the bot to the goal: every column the bot's box
 * crosses has a full, plain floor at the start's floor height and three blocks of air over it. Only the clear part of
 * the line ahead counts, re-read every tick as chunks load; the bot parks once what is left of it is about what it
 * needs to stop.
 * <p>
 * Ends (see {@link #tick}) once the bot stands still on the ground after parking, or at once when the runway turns out
 * shorter than it needs; a bump, a drop off the floor or a stall parks it early. It never fails: wherever it stops, the
 * walk goes on from there.
 */
public final class BounceLeg {
	/** Shortest clear runway worth a bounce (blocks); shorter trips are walked. */
	public static final double MIN_RUNWAY = 32;
	/** Come to rest this far short of the goal. */
	static final double SHORT_OF_GOAL = 3;
	/** Half the width of the corridor checked around the line (the box is 0.6 wide, plus a margin). */
	static final double HALF_WIDTH = 0.45;
	/** Ground friction while not gliding (0.6 slipperiness x 0.91): a speed v slides about v * F / (1 - F). */
	static final double GROUND_KEEP = 0.546;

	private enum Phase { BOUNCE, PARK, DONE }

	private final double goalX, goalZ;
	private final int floorY;
	private final ElytraBounce driver;
	private final BlockSource world;
	private Phase phase = Phase.BOUNCE;
	private int ticks, parkTicks, stillTicks;
	/** Ticks the server took to end the glide after a landing (the bot slides on, gliding, meanwhile); measured. */
	private int glideEndTicks = 4, landedGliding = -1;
	private String status = "bouncing";

	/**
	 * @param goalX   middle of the goal column
	 * @param goalZ   middle of the goal column
	 * @param floorY  feet Y on the floor (the runway's floor blocks are at {@code floorY - 1})
	 */
	public BounceLeg(Object owner, int priority, double goalX, double goalZ, int floorY) {
		this.goalX = goalX;
		this.goalZ = goalZ;
		this.floorY = floorY;
		this.driver = new ElytraBounce(owner, priority);
		this.world = WalkWorld.current();
	}

	/** Clear runway from (x, z) toward the goal, at most up to {@link #SHORT_OF_GOAL} before it; 0 when none. */
	public static double runway(BlockSource world, double x, double z, double goalX, double goalZ, int floorY) {
		double d = Math.hypot(goalX - x, goalZ - z) - SHORT_OF_GOAL;
		if (d <= 0) return 0;
		double ux = (goalX - x) / (d + SHORT_OF_GOAL), uz = (goalZ - z) / (d + SHORT_OF_GOAL);
		double step = 0.25;
		for (double s = 0; s <= d; s += step) {
			double px = x + ux * s, pz = z + uz * s;
			int x0 = (int) Math.floor(px - HALF_WIDTH), x1 = (int) Math.floor(px + HALF_WIDTH);
			int z0 = (int) Math.floor(pz - HALF_WIDTH), z1 = (int) Math.floor(pz + HALF_WIDTH);
			for (int bx = x0; bx <= x1; bx++)
				for (int bz = z0; bz <= z1; bz++)
					if (!clear(world, bx, bz, floorY)) return Math.max(0, s - 1);
		}
		return d;
	}

	/** A full plain floor block under {@code floorY} and air (no collision, no fluid) in the three blocks above. */
	static boolean clear(BlockSource world, int x, int z, int floorY) {
		int floor = world.state(x, floorY - 1, z);
		if (floor == States.UNKNOWN || !States.fullBlock(floor) || States.hasFluid(floor)) return false;
		if (Math.abs(States.friction(floor) - 0.6f) > 1e-3 || Math.abs(States.jumpFactor(floor) - 1f) > 1e-3) return false;
		for (int y = floorY; y < floorY + 3; y++) {
			int s = world.state(x, y, z);
			if (s == States.UNKNOWN || States.hasFluid(s) || !States.boxes(s, x, y, z).isEmpty()) return false;
		}
		return true;
	}

	/**
	 * Blocks the bot travels from now until at rest once parked: what is left of the air (pitch 90 drops it within a
	 * few ticks), the server's glide end (gliding on the ground keeps 0.99 a tick), then ground friction.
	 */
	double stopDistance(double speed) {
		double airTicks = BOT.isOnGround() ? 0 : 5;
		return speed * (airTicks + glideEndTicks) + speed * GROUND_KEEP / (1 - GROUND_KEEP) + 1;
	}

	public String status() {
		return status;
	}

	/** One tick; true once the leg is over (the bot at rest on the ground, or no bounce worth starting). */
	public boolean tick() {
		ticks++;
		double x = BOT.getX(), z = BOT.getZ();
		double vx = BOT.getVelocity().getX(), vz = BOT.getVelocity().getZ();
		double speed = Math.hypot(vx, vz);
		float yaw = ElytraBounce.yawTo(x, z, goalX, goalZ);
		measureGlideEnd();
		switch (phase) {
			case BOUNCE -> {
				double runway = runway(world, x, z, goalX, goalZ, floorY);
				if (ticks == 1 && runway < MIN_RUNWAY) {
					status = "no runway";
					phase = Phase.DONE;
					return true;
				}
				String why = null;
				if (runway <= stopDistance(speed)) why = "runway end";
				else if (BOT.isHorizontalCollision()) why = "bumped";
				else if (BOT.getY() < floorY - 0.5) why = "off the floor";
				else if (ticks > 40 && speed < 0.1) why = "stalled";
				if (why != null) {
					status = "parking: " + why;
					phase = Phase.PARK;
					driver.park(yaw);
					return false;
				}
				status = String.format(java.util.Locale.ROOT, "bouncing %.1f b/s, %.0f m clear", speed * 20, runway);
				driver.bounce(yaw);
				return false;
			}
			case PARK -> {
				driver.park(yaw);
				parkTicks++;
				boolean still = BOT.isOnGround() && !BOT.isFallFlying() && speed < 0.03;
				stillTicks = still ? stillTicks + 1 : 0;
				if (stillTicks >= 2 || parkTicks > 100) {
					phase = Phase.DONE;
					status = "landed";
					return true;
				}
				return false;
			}
			default -> {
				return true;
			}
		}
	}

	/** Ticks from touching the ground while gliding until the glide has ended. */
	private void measureGlideEnd() {
		boolean landed = BOT.isOnGround() && BOT.isFallFlying();
		if (landed && landedGliding < 0) landedGliding = ticks;
		if (!BOT.isFallFlying() && landedGliding >= 0) {
			int t = ticks - landedGliding;
			if (t > 0 && t < 40) glideEndTicks = Math.max(1, (glideEndTicks * 3 + t + 1) / 4);
			landedGliding = -1;
		}
		if (!BOT.isOnGround() && !BOT.isFallFlying()) landedGliding = -1;
	}
}
