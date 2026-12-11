package plugin.kelvinlby.mapartist.build.plan;

/**
 * Pure geometry of the paradigm (build-paradigm.md §3), ported from {@code ring_bounds}, {@code is_odd}, {@code final_step}
 * in doc/tools/mapart_sim.py. Pixel keys pack (px 0..127, py -1..127): {@code key = (py + 1) * 128 + px}.
 */
public final class MapGeometry {
	public static final int LOW = 0, NORMAL = 1, HIGH = 2;
	public static final int ROWS = 256;
	/** Update radius in pixels at scale 0, overworld. */
	public static final int R = 128;
	/** The player's map column: the lane. */
	public static final int PX = 64;
	/** Number of pixel keys (py -1..127). */
	public static final int KEYS = 129 * 128;

	private static final int[] B = new int[128], C = new int[128];

	static {
		for (int x = 0; x < 128; x++) {
			int dx2 = (x - PX) * (x - PX);
			int b = 0, c = 0;
			for (int dy = 0; dy < R + 2; dy++) {
				if (dx2 + dy * dy <= (R - 2) * (R - 2)) b = dy;
				if (dx2 + dy * dy < R * R) c = dy;
			}
			B[x] = b;
			C[x] = c;
		}
	}

	private MapGeometry() {}

	public static int key(int px, int py) { return (py + 1) * 128 + px; }
	public static int px(int key) { return key & 127; }
	public static int py(int key) { return (key >> 7) - 1; }
	/** Blueprint / map byte index of pixel (px, py), py >= 0. */
	public static int index(int px, int py) { return px + 128 * py; }
	public static int color(byte packed) { return (packed & 0xff) >> 2; }
	public static int shade(byte packed) { return packed & 3; }

	/** Last dy (rows north of the player) always written for column x. */
	public static int b(int x) { return B[x]; }
	/** Last dy written on odd pixels for column x. */
	public static int c(int x) { return C[x]; }
	public static boolean odd(int x, int y) { return ((x + y) & 1) == 1; }
	/** Standing row at which pixel (x, y) is written for the last time. */
	public static int finalStep(int x, int y) { return y + (odd(x, y) ? C[x] : B[x]); }

	/** True when a surface height difference {@code dh} (own minus north) gives {@code shade} at scale 0 ({@code ok}). */
	public static boolean shadeOk(int shade, int dh) {
		return shade == HIGH ? dh >= 1 : shade == LOW ? dh <= -1 : dh == 0;
	}
}
