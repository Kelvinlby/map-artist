package plugin.kelvinlby.mapartist.build.plan;

/**
 * Pure geometry of the paradigm (build-paradigm.md §3), ported from {@code ring_bounds}, {@code is_odd}, {@code final_step}
 * in doc/tools/mapart_sim.py. Pixel keys pack (px 0..127, py -1..127): {@code key = (py + 1) * 128 + px}.
 */
public final class MapGeometry {
	public static final int LOW = 0, NORMAL = 1, HIGH = 2;
	public static final int ROWS = 256;

	private MapGeometry() {}

	public static int key(int px, int py) { return (py + 1) * 128 + px; }
	public static int px(int key) { return key & 127; }
	public static int py(int key) { return (key >> 7) - 1; }
	/** Blueprint / map byte index of pixel (px, py), py >= 0. */
	public static int index(int px, int py) { return px + 128 * py; }
	public static int color(byte packed) { return (packed & 0xff) >> 2; }
	public static int shade(byte packed) { return packed & 3; }

	/** Last dy (rows north of the player) always written for column x. */
	public static int b(int x) { throw new UnsupportedOperationException("TODO plan"); }
	/** Last dy written on odd pixels for column x. */
	public static int c(int x) { throw new UnsupportedOperationException("TODO plan"); }
	public static boolean odd(int x, int y) { return ((x + y) & 1) == 1; }
	/** Standing row at which pixel (x, y) is written for the last time. */
	public static int finalStep(int x, int y) { throw new UnsupportedOperationException("TODO plan"); }
}
