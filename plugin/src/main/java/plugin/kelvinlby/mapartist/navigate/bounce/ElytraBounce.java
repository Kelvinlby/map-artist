package plugin.kelvinlby.mapartist.navigate.bounce;

import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.INPUTS;

/**
 * Elytra sprint-jumping ("bouncing") on flat ground: sprint-jump off the ground, start a glide on every airborne tick,
 * and hold a fixed pitch. Each tick the caller asks for one of {@link #bounce} or {@link #park}; the driver submits that
 * tick's keys and look. No rockets and no packet tricks: the movement is ZenithProxy's vanilla simulation of exactly
 * these inputs.
 * <p>
 * What keeps it clean against Grim:
 * <ul>
 * <li>A glide starts on a fresh jump press only: jump released for a full tick in the air, then pressed. ZenithProxy then
 *     sends START_FALL_FLYING before the input packet, the rising edge Grim's ElytraB wants, and never on the ground
 *     (ElytraF).</li>
 * <li>Sprint held through the bounce, as a player holding the sprint key does: the jump tick sprints, so the jump gets
 *     the 0.2 sprint impulse Grim predicts. ZenithProxy (like vanilla) keeps a running sprint while gliding and starts
 *     one only on the ground; it refuses it without food above 6.</li>
 * <li>Timed presses: the server ends the glide when the bot lands, and the bot learns it D ticks after the landing
 *     (measured, {@link #glideEnd}). Any tick it flies after that without a glide is a plain air tick (0.91 drag
 *     against the glide's 0.99), as costly as the rest of the bounce. So while the glide still runs, jump is pressed and
 *     released on alternate ticks, phased so that a fresh press falls on the tick the glide ends: the glide restarts on
 *     that same tick. A press while the glide runs does nothing (no glide start while gliding), so this only sends
 *     input packets, as a player tapping space. With D of 2 or less (no latency) the tick after the jump must be a
 *     release, and one air tick is unavoidable.</li>
 * <li>Park: forward released (the sprint ends the vanilla way), no jump (no new glide), pitch 90 (no lift): the glide
 *     drops out and ground friction stops the bot.</li>
 * </ul>
 */
public final class ElytraBounce {
	/** The fixed bounce pitch (nose down): steady sprint-jump bouncing on flat ground. */
	public static final float PITCH = 72.65f;
	/** Most degrees the yaw turns in one tick. */
	public static final float MAX_YAW_STEP = 30f;

	private final Object owner;
	private final int priority;
	/** Jump as asked last tick: a glide start needs it released for a tick first. */
	private boolean jumpHeld;
	/** Ticks driven; the tick of the last landing (on the ground, still gliding), -1 when none is pending. */
	private int tick, landedAt = -1, lastGround = Integer.MIN_VALUE / 2;
	/** Ticks from a landing until the bot sees the glide ended (the server's answer), measured; -1 until known. */
	private int glideEnd = -1;
	private float yaw = Float.NaN;

	public ElytraBounce(Object owner, int priority) {
		this.owner = owner;
		this.priority = priority;
	}

	/** Sprint-jump along {@code yaw} (turned toward it at most {@link #MAX_YAW_STEP} a tick) at {@link #PITCH}. */
	public void bounce(float wantYaw) {
		float y = turn(wantYaw);
		tick++;
		measure();
		boolean jump;
		int k = tick - lastGround;
		if (BOT.isOnGround()) {
			jump = true; // the sprint jump off the ground
			lastGround = tick;
		} else if (!BOT.isFallFlying()) {
			jump = !jumpHeld; // a fresh press in the air starts the glide
		} else if (glideEnd >= 3) {
			// still gliding: alternate, a press on the tick before the glide is expected to end (input applies next tick)
			jump = Math.floorMod(k - (glideEnd - 1), 2) == 0;
		} else {
			jump = false;
		}
		submit(Input.builder().pressingForward(true).sprinting(true).jumping(jump).build(), y, PITCH);
		jumpHeld = jump;
	}

	/** Ticks from a landing until the glide's end reached the bot (the last measured), -1 until measured. */
	public int glideEnd() {
		return glideEnd;
	}

	/** A landing (on the ground, still gliding) starts the count; the glide seen ended stops it. */
	private void measure() {
		if (BOT.isOnGround() && BOT.isFallFlying()) {
			if (landedAt < 0) landedAt = tick;
		} else if (!BOT.isFallFlying() && landedAt >= 0) {
			int d = tick - landedAt;
			if (d > 0 && d < 40) glideEnd = d;
			landedAt = -1;
		} else if (!BOT.isOnGround() && landedAt >= 0 && tick - landedAt > 40) {
			landedAt = -1; // a glide restarted on time is never seen ended: keep the last measure
		}
	}

	/** Stop: no keys, pitch 90. */
	public void park(float wantYaw) {
		submit(Input.builder().build(), turn(wantYaw), 90f);
		jumpHeld = false;
	}

	private float turn(float want) {
		if (Float.isNaN(yaw)) yaw = BOT.getYaw();
		float d = (want - yaw) % 360f;
		if (d >= 180f) d -= 360f;
		if (d < -180f) d += 360f;
		yaw += Math.max(-MAX_YAW_STEP, Math.min(MAX_YAW_STEP, d));
		return yaw;
	}

	private void submit(Input input, float yaw, float pitch) {
		INPUTS.submit(InputRequest.builder().owner(owner).input(input).yaw(yaw).pitch(pitch).priority(priority).build());
	}

	/** Yaw in degrees facing from (x, z) toward (tx, tz) (0 = south, 90 = west). */
	public static float yawTo(double x, double z, double tx, double tz) {
		return (float) Math.toDegrees(Math.atan2(-(tx - x), tz - z));
	}
}
