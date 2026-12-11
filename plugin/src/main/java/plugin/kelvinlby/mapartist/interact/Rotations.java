package plugin.kelvinlby.mapartist.interact;

import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import static com.zenith.Globals.BOT;

/** Looks from the bot's eyes, in Minecraft's yaw (0 = south, 90 = west) and pitch (-90 = up). */
public final class Rotations {
	private Rotations() {
	}

	public record Rotation(float yaw, float pitch) {}

	public static Vec3 eyes() {
		return new Vec3(BOT.getX(), BOT.getEyeY(), BOT.getZ());
	}

	public static Rotation to(Vec3 point) {
		return between(eyes(), point);
	}

	public static Rotation between(Vec3 from, Vec3 to) {
		double dx = to.x() - from.x(), dy = to.y() - from.y(), dz = to.z() - from.z();
		double h = Math.sqrt(dx * dx + dz * dz);
		float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
		float pitch = (float) -Math.toDegrees(Math.atan2(dy, h));
		return new Rotation(plugin.kelvinlby.mapartist.navigate.geom.Mth.wrapDegrees(yaw), pitch);
	}

	/** The bot's block reach, a hair short so a click at the edge of it is not refused. */
	public static double reach() {
		return BOT.getBlockReachDistance() - 0.05;
	}
}
