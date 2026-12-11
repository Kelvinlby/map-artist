package plugin.kelvinlby.mapartist.navigate.geom;

/** The few of Minecraft's {@code Mth} helpers the walker uses, with vanilla's float sine table semantics approximated by {@link Math}. */
public final class Mth {
	private Mth() {
	}

	public static int floor(double v) {
		int i = (int) v;
		return v < i ? i - 1 : i;
	}

	public static int ceil(double v) {
		int i = (int) v;
		return v > i ? i + 1 : i;
	}

	public static float sin(float v) {
		return (float) Math.sin(v);
	}

	public static float cos(float v) {
		return (float) Math.cos(v);
	}

	public static float sqrt(float v) {
		return (float) Math.sqrt(v);
	}

	public static double square(double v) {
		return v * v;
	}

	public static float clamp(float v, float min, float max) {
		return v < min ? min : Math.min(v, max);
	}

	public static double clamp(double v, double min, double max) {
		return v < min ? min : Math.min(v, max);
	}

	public static double lerp(double t, double a, double b) {
		return a + t * (b - a);
	}

	public static boolean equal(double a, double b) {
		return Math.abs(b - a) < 1.0E-5F;
	}

	public static double wrapDegrees(double degrees) {
		double d = degrees % 360.0;
		if (d >= 180.0) d -= 360.0;
		if (d < -180.0) d += 360.0;
		return d;
	}

	public static float wrapDegrees(float degrees) {
		float f = degrees % 360.0F;
		if (f >= 180.0F) f -= 360.0F;
		if (f < -180.0F) f += 360.0F;
		return f;
	}
}
