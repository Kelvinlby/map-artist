package plugin.kelvinlby.mapartist.build.plan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Test model: vanilla 26.3 {@code MapItem.update} for a scale-0 overworld map (ported from SimMap in
 * doc/tools/statemachine_sim.py: column stepping {@code step & 15}, {@code foundConsecutiveChanges}, the dither ring and the
 * double-precision shading), and a world of columns in planner levels (untouched ground = level 1, GRASS).
 */
final class MapSim {
	static final int R = 128, GRASS = 1, STONE = 11;
	static final String FILLER = "minecraft:resin_block";

	final byte[] colors = new byte[16384];
	int step;

	/** One update call with the player at pixel (px, py). */
	void update(World world, int px, int py) {
		step++;
		boolean found = false;
		for (int x = Math.max(px - R + 1, 0); x < Math.min(px + R, 128); x++) {
			if ((x & 15) == (step & 15) || found) {
				found = false;
				double prev = 0.0;
				for (int y = Math.max(py - R - 1, -1); y < Math.min(py + R, 128); y++) {
					int d2 = (x - px) * (x - px) + (y - py) * (y - py);
					int h = world.level(x, y), col = world.color(x, y);
					int bright = shadeFor(h, prev, x, y);
					prev = h;
					if (y >= 0 && d2 < R * R && (!(d2 > (R - 2) * (R - 2)) || ((x + y) & 1) != 0)) {
						byte packed = (byte) (col * 4 + bright);
						if (colors[x + 128 * y] != packed) {
							colors[x + 128 * y] = packed;
							found = true;
						}
					}
				}
			}
		}
	}

	static int shadeFor(int height, double prev, int x, int y) {
		double diff = (height - prev) * 4.0 / (1 + 4) + ((((x + y) & 1)) - 0.5) * 0.4;
		if (diff > 0.6) return MapGeometry.HIGH;
		if (diff < -0.6) return MapGeometry.LOW;
		return MapGeometry.NORMAL;
	}

	/** Columns by pixel key: level and top color; absent = untouched ground. */
	static final class World implements SurfaceView {
		final Map<Integer, int[]> cols = new HashMap<>();
		final Map<Integer, String> palette;

		World(Map<Integer, String> palette) { this.palette = palette; }

		int level(int x, int y) { int[] c = cols.get(MapGeometry.key(x, y)); return c == null ? 1 : c[0]; }
		int color(int x, int y) { int[] c = cols.get(MapGeometry.key(x, y)); return c == null ? GRASS : c[1]; }

		@Override
		public Surface at(int px, int py) {
			int lv = level(px, py), col = color(px, py);
			List<String> stack = new ArrayList<>();
			stack.add("minecraft:dirt");
			for (int l = 1; l <= lv; l++)
				stack.add(l < lv ? FILLER : col == GRASS ? "minecraft:grass_block" : palette.getOrDefault(col, FILLER));
			return new Surface(lv, col, stack);
		}

		/** Apply an edit the way EDIT would: done when the surface is the requirement. */
		void apply(int key, ColumnReq want) {
			Surface s = at(MapGeometry.px(key), MapGeometry.py(key));
			if (BuildPlanner.satisfied(s, want)) return;
			cols.put(key, new int[]{want.level(), want.any() ? STONE : want.color()});
		}
	}

	// ---------------------------------------------------------------- blueprints (mapart_sim.blueprint)

	static List<Integer> visibleColors() {
		List<Integer> out = new ArrayList<>();
		for (int c = 2; c < 62; c++) if (c != 12) out.add(c);
		return out;
	}

	static Map<Integer, String> palette() {
		Map<Integer, String> p = new HashMap<>();
		for (int c : visibleColors()) p.put(c, "test:color_" + c);
		return p;
	}

	static byte[] blueprint(String kind, long seed) {
		Random rng = new Random(seed);
		List<Integer> cols = visibleColors();
		byte[] bp = new byte[16384];
		List<List<Integer>> pal = new ArrayList<>();
		for (int i = 0; i < 64; i++) {
			List<Integer> c = new ArrayList<>(cols);
			java.util.Collections.shuffle(c, rng);
			pal.add(c.subList(0, 4));
		}
		for (int x = 0; x < 128; x++)
			for (int y = 0; y < 128; y++) {
				int col, sh;
				switch (kind) {
					case "flat" -> { col = cols.get(rng.nextInt(cols.size())); sh = MapGeometry.NORMAL; }
					case "dither" -> { col = pal.get((x / 16) * 8 + y / 16).get(rng.nextInt(4)); sh = rng.nextInt(3); }
					case "smooth" -> {
						int m = (x / 16 + y / 9) % 3;
						sh = m == 0 ? MapGeometry.HIGH : m == 1 ? MapGeometry.NORMAL : MapGeometry.LOW;
						col = cols.get((x / 8 + y / 8) % cols.size());
					}
					default -> { col = cols.get(rng.nextInt(cols.size())); sh = rng.nextInt(3); }
				}
				bp[x + 128 * y] = (byte) (col * 4 + sh);
			}
		return bp;
	}
}
