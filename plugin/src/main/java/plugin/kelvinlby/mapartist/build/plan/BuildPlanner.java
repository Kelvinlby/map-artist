package plugin.kelvinlby.mapartist.build.plan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.HIGH;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.b;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.c;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.finalStep;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.key;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.odd;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.px;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.py;
import static plugin.kelvinlby.mapartist.build.plan.MapGeometry.shadeOk;

/**
 * The agent-level plan of its own task (build-state-machine.md §5.1): a port of {@code plan_adaptive}, {@code solve_trip},
 * {@code inventory_plan} (doc/tools/mapart_sim.py) and {@code solve_costaware}, {@code split_loads},
 * {@code recycle_targets}, {@code plan_peak} (doc/tools/statemachine_sim.py). Pure: no Minecraft classes, no I/O.
 * Deterministic: the same blueprint always gives the same trips.
 * <p>
 * <b>Levels.</b> The planner uses the levels of statemachine_sim.py with {@code ground_level = 1}, which are exactly the
 * plugin's planner levels (build-paradigm.md §4.1): 0 = a hole (surface G-1), 1 = the ground (surface G, untouched or
 * replaced), 2 = one block on the ground, 3 = two blocks. mapart_sim.py's heights are the same numbers; only its untouched
 * ground default differs (it reads untouched ground as 0, which matters for nothing here: trip boundaries depend only on
 * the blueprint, and the heights of each trip are chosen against the world as it is). References may use levels 0..3,
 * pixel tops 1..3.
 * <p>
 * <b>Items.</b> Requirements are map colors; loads count items: a palette color is its palette item, a support or reference
 * block ({@link ColumnReq#ANY}) is the filler item, and dirt dug from the ground ({@link #DIRT}) serves as filler too.
 */
public final class BuildPlanner {
	/** Block slots for building blocks (§3). */
	public static final int BLOCK_SLOTS = 30;
	/** Most steps (standing rows) per trip in {@code plan_adaptive}; the old default, kept for comparisons. */
	public static final int MAX_STEPS_PER_TRIP = 64;
	/** Most standing rows per trip by default: one ring at a time. */
	public static final int RING_ROWS = 4;
	/** Highest planner level. */
	public static final int TOP = 3;
	/** Level of the untouched ground. */
	public static final int GROUND = 1;
	/** Map color id of WATER. */
	public static final int WATER = 12;
	/** What mining the ground (grass or dirt) drops; usable as filler. */
	public static final String DIRT = "minecraft:dirt";
	/** Stack size assumed for every block item. */
	public static final int STACK = 64;
	/** Extra items per color withdrawn when slots allow (an AUDIT fix seldom needs a depot trip). */
	public static final int MARGIN = 2;
	/** Columns per slice of a load (§5.3). */
	public static final int SLICE = 4;

	private static final int UNKNOWN_COLOR = -2;

	private final int maxRows;
	private final byte[] blueprint;
	private final Map<Integer, String> palette;
	private final Map<String, Integer> colorOfItem = new HashMap<>();
	private final String filler;
	private final int[] colorAt = new int[16384], shadeAt = new int[16384];
	private final List<Trip> trips;
	/** Per trip: chains as (x, head row, length incl. the head). */
	private final int[][] chainX, chainHead, chainLen;
	private final int[][] finalized;
	/** Per trip, per column x: the northmost row it requires, or Integer.MAX_VALUE. */
	private final int[][] topRow;
	/** Last trip that requires a key, or -1. */
	private final int[] lastNeed = new int[MapGeometry.KEYS];
	/** Per trip: colored pixels per color id (the demand estimate). */
	private final int[][] colorCount;
	/** Per trip and color: finalized pixels with shade NORMAL (a ground-colored one can stay untouched ground). */
	private final int[][] normalCount;
	private Map<String, Integer> peak;

	/**
	 * @param blueprint 16384 packed bytes, {@code x + 128 * y}
	 * @param palette   map color id -> item id
	 * @param filler    filler item id
	 * @throws IllegalArgumentException when {@link #validate} finds a problem
	 */
	public BuildPlanner(byte[] blueprint, Map<Integer, String> palette, String filler) {
		this(blueprint, palette, filler, RING_ROWS);
	}

	/**
	 * @param maxRows most standing rows per trip (the ring's depth); {@link #RING_ROWS} by default
	 */
	public BuildPlanner(byte[] blueprint, Map<Integer, String> palette, String filler, int maxRows) {
		if (maxRows < 1) throw new IllegalArgumentException("maxRows must be at least 1");
		this.maxRows = maxRows;
		List<String> problems = validate(blueprint, palette);
		if (!problems.isEmpty()) throw new IllegalArgumentException(String.join("; ", problems));
		this.blueprint = blueprint.clone();
		this.palette = Map.copyOf(palette);
		this.filler = filler;
		for (Map.Entry<Integer, String> e : palette.entrySet()) colorOfItem.putIfAbsent(e.getValue(), e.getKey());
		for (int i = 0; i < 16384; i++) {
			colorAt[i] = MapGeometry.color(blueprint[i]);
			shadeAt[i] = MapGeometry.shade(blueprint[i]);
		}
		trips = planAdaptive();
		int n = trips.size();
		chainX = new int[n][];
		chainHead = new int[n][];
		chainLen = new int[n][];
		finalized = new int[n][];
		topRow = new int[n][128];
		colorCount = new int[n][64];
		normalCount = new int[n][64];
		Arrays.fill(lastNeed, -1);
		for (Trip t : trips) buildChains(t);
		for (int t = 0; t < n; t++) {
			List<Integer> fin = new ArrayList<>();
			for (int y = 0; y < 128; y++)
				for (int x = 0; x < 128; x++) {
					int k = finalStep(x, y);
					if (k >= trips.get(t).firstRow() && k <= trips.get(t).lastRow()) fin.add(MapGeometry.index(x, y));
				}
			finalized[t] = fin.stream().mapToInt(Integer::intValue).toArray();
		}
	}

	/** Problems with the blueprint (shade 3, color 0, WATER without HIGH, a color missing from the palette); empty when fine. */
	public static List<String> validate(byte[] blueprint, Map<Integer, String> palette) {
		List<String> out = new ArrayList<>();
		if (blueprint == null || blueprint.length != 16384) {
			out.add("blueprint must be 16384 bytes");
			return out;
		}
		int shade3 = 0, none = 0, water = 0;
		Set<Integer> missing = new java.util.TreeSet<>();
		for (int i = 0; i < 16384; i++) {
			int col = MapGeometry.color(blueprint[i]), sh = MapGeometry.shade(blueprint[i]);
			if (sh == 3) shade3++;
			if (col == 0) none++;
			else if (palette == null || palette.get(col) == null || palette.get(col).isEmpty()) missing.add(col);
			if (col == WATER && sh != HIGH) water++;
		}
		if (shade3 > 0) out.add(shade3 + " pixels with shade 3 (not buildable)");
		if (none > 0) out.add(none + " pixels with color 0 (NONE)");
		if (water > 0) out.add(water + " WATER pixels without HIGH shade (only HIGH fits in 3 layers)");
		if (!missing.isEmpty()) out.add("colors missing from the palette: " + missing);
		if (palette != null && palette.containsValue(DIRT))
			// grass spreads onto exposed dirt in daylight, turning its pixels to GRASS before their final update; and the
			// agent takes dirt as filler (supports, references), so it would bury the color's stock
			out.add("palette uses minecraft:dirt, which grass turns into grass_block and the agent uses as filler; use minecraft:coarse_dirt for DIRT (10)");
		return out;
	}

	/** All trips, in order; their rows cover every standing row the plan needs. */
	public List<Trip> trips() { return trips; }

	public byte[] blueprint() { return blueprint.clone(); }

	public Map<Integer, String> palette() { return palette; }

	public String filler() { return filler; }

	// ------------------------------------------------------------------ plan_adaptive / solve_trip

	private List<Trip> planAdaptive() {
		int k0 = Integer.MAX_VALUE, k1 = Integer.MIN_VALUE;
		for (int y = 0; y < 128; y++)
			for (int x = 0; x < 128; x++) {
				int k = finalStep(x, y);
				k0 = Math.min(k0, k);
				k1 = Math.max(k1, k);
			}
		List<Trip> out = new ArrayList<>();
		int k = k0;
		while (k <= k1) {
			int first = k;
			if (!feasible(first, k)) throw new IllegalStateException("single standing row " + k + " infeasible");
			while (k + 1 <= k1 && k - first + 1 < maxRows && feasible(first, k + 1)) k++;
			out.add(new Trip(out.size(), first, k));
			k++;
		}
		return Collections.unmodifiableList(out);
	}

	/** Rows of column x finalized while standing on rows first..last, as a mask over rows -1..127 (bit y + 1). */
	private static boolean[] rowsOf(int x, int first, int last, boolean[] into) {
		Arrays.fill(into, false);
		for (int k = first; k <= last; k++) {
			int y = k - b(x);
			if (y >= 0 && y < 128 && !odd(x, y)) into[y + 1] = true;
			y = k - c(x);
			if (y >= 0 && y < 128 && odd(x, y)) into[y + 1] = true;
		}
		return into;
	}

	/** {@code solve_trip} feasibility: every chain has a height assignment in levels 0..3 (pixels 1..3). */
	private boolean feasible(int first, int last) {
		boolean[] rows = new boolean[129];
		for (int x = 0; x < 128; x++) {
			rowsOf(x, first, last, rows);
			int set = 0;
			for (int i = 0; i < 129; i++) {
				if (!rows[i]) continue;
				if (!rows[i - 1]) set = 0b1111;          // chain head (row i - 2) is a free reference, levels 0..3
				int sh = shadeAt[MapGeometry.index(x, i - 1)];
				int next = 0;
				for (int v = 1; v <= TOP; v++)
					for (int u = 0; u <= TOP; u++)
						if ((set & (1 << u)) != 0 && shadeOk(sh, v - u)) {
							next |= 1 << v;
							break;
						}
				if (next == 0) return false;
				set = next;
			}
		}
		return true;
	}

	private void buildChains(Trip t) {
		List<int[]> chains = new ArrayList<>();
		boolean[] rows = new boolean[129];
		int[] top = topRow[t.index()];
		Arrays.fill(top, Integer.MAX_VALUE);
		for (int x = 0; x < 128; x++) {
			rowsOf(x, t.firstRow(), t.lastRow(), rows);
			for (int i = 0; i < 129; i++) {
				if (!rows[i] || rows[i - 1]) continue;
				int head = i - 2;                       // row of the reference above the chain
				int len = 1;
				while (i - 1 + len < 129 && rows[i - 1 + len]) len++;
				chains.add(new int[]{x, head, len});
				top[x] = Math.min(top[x], head);
				for (int r = head; r < head + len; r++) lastNeed[key(x, r)] = t.index();
				for (int r = head + 1; r < head + len; r++) {
					int c = colorAt[MapGeometry.index(x, r)];
					colorCount[t.index()][c]++;
					if (MapGeometry.shade(blueprint[MapGeometry.index(x, r)]) == MapGeometry.NORMAL) normalCount[t.index()][c]++;
				}
			}
		}
		int n = chains.size();
		chainX[t.index()] = new int[n];
		chainHead[t.index()] = new int[n];
		chainLen[t.index()] = new int[n];
		for (int i = 0; i < n; i++) {
			chainX[t.index()][i] = chains.get(i)[0];
			chainHead[t.index()][i] = chains.get(i)[1];
			chainLen[t.index()][i] = chains.get(i)[2];
		}
	}

	// ------------------------------------------------------------------ solve_costaware

	/**
	 * The trip's requirements with cost-aware heights chosen against the world as it is now: among the levels that
	 * satisfy every chain, the assignment with the fewest edits. Keyed by pixel key (py may be -1). A column the view
	 * does not know (null) counts as untouched ground of unknown color.
	 */
	public Map<Integer, ColumnReq> requirements(Trip trip, SurfaceView world) {
		int t = trip.index();
		Map<Integer, ColumnReq> req = new LinkedHashMap<>();
		int[] xs = chainX[t], heads = chainHead[t], lens = chainLen[t];
		final int INF = Integer.MAX_VALUE / 4;
		for (int ci = 0; ci < xs.length; ci++) {
			int x = xs[ci], head = heads[ci], len = lens[ci];
			int[][] best = new int[len][TOP + 1];
			int[][] from = new int[len][TOP + 1];
			for (int[] r : best) Arrays.fill(r, INF);
			Surface s0 = surface(world, x, head);
			for (int v = 0; v <= TOP; v++) best[0][v] = cost(s0, v, ColumnReq.ANY);
			for (int i = 1; i < len; i++) {
				int row = head + i;
				int idx = MapGeometry.index(x, row);
				int col = colorAt[idx], sh = shadeAt[idx];
				Surface s = surface(world, x, row);
				for (int v = 1; v <= TOP; v++) {
					int c = cost(s, v, col);
					for (int u = 0; u <= TOP; u++) {
						if (best[i - 1][u] >= INF || !shadeOk(sh, v - u)) continue;
						int total = best[i - 1][u] + c;
						if (total < best[i][v]) {
							best[i][v] = total;
							from[i][v] = u;
						}
					}
				}
			}
			int v = -1;
			for (int u = 0; u <= TOP; u++) if (best[len - 1][u] < INF && (v < 0 || best[len - 1][u] < best[len - 1][v])) v = u;
			if (v < 0) throw new IllegalStateException("infeasible chain at x=" + x + " row " + head);
			int[] hs = new int[len];
			for (int i = len - 1; i >= 0; i--) {
				hs[i] = v;
				if (i > 0) v = from[i][v];
			}
			for (int i = 0; i < len; i++) {
				int row = head + i;
				req.put(key(x, row), new ColumnReq(hs[i], i == 0 ? ColumnReq.ANY : colorAt[MapGeometry.index(x, row)]));
			}
		}
		return req;
	}

	private Surface surface(SurfaceView world, int x, int y) {
		Surface s = world == null ? null : world.at(x, y);
		return s != null ? s : unknown();
	}

	/** Map color of the untouched ground; {@link #UNKNOWN_COLOR} until {@link #groundColor(int)} is called. */
	private int groundColor = UNKNOWN_COLOR;

	/**
	 * The map color of the untouched ground (superflat grass: 1). A column the world view cannot see (null: its chunk is
	 * not loaded, as the band usually is not from the depot, ~120 blocks away) then counts as untouched ground of that
	 * color, so a ground-colored requirement costs nothing. Without it, an unseen column matched no color, every
	 * level looked equally costly, and the lab's first trip raised and withdrew grass for the whole band.
	 */
	public void groundColor(int color) {
		groundColor = color;
	}

	private Surface unknown() {
		return airplace ? new Surface(EMPTY, 0, List.of()) : new Surface(GROUND, groundColor, List.of());
	}

	/** Planner level of an empty column with airplace (nothing on the floor). */
	public static final int EMPTY = -1;
	private boolean airplace;

	/**
	 * Airplace (Cell#airplace): columns start empty on an untouched floor, every block is airplaced (no supports, nothing
	 * dug), and dead columns are mined right down to the floor.
	 */
	public void airplace(boolean on) {
		this.airplace = on;
		peak = null;
	}

	/** Items whose block falls when nothing holds it up (sand, gravel, concrete powder...); none by default. */
	private java.util.function.Predicate<String> falls = item -> false;

	/**
	 * Sets which items fall. With airplace a falling color over air gets one support block (filler) under it first, as
	 * the place engine does it.
	 */
	public void falls(java.util.function.Predicate<String> falls) {
		this.falls = falls == null ? item -> false : falls;
		peak = null;
	}

	/** Whether the color's palette item falls (tokens and unknown colors do not count). */
	private boolean fallingColor(int color) {
		return color >= 0 && color != ColumnReq.ANY && palette.containsKey(color) && falls.test(palette.get(color));
	}

	/** The level a dead column is mined down to. */
	public int floorLevel() {
		return airplace ? EMPTY : GROUND;
	}

	/** Edits to bring a column to level v with top col (statemachine_sim {@code cost}). */
	private int cost(Surface s, int v, int col) {
		int h0 = s.level();
		if (airplace) {
			// one airplaced block at v, after mining whatever is above it (and a wrong block at v)
			if (v == h0 && (col == ColumnReq.ANY || s.color() == col)) return 0;
			if (h0 < v) return 1;
			if (h0 == v) return 2;
			return h0 - v + (col == ColumnReq.ANY ? 0 : 2);
		}
		if (v == h0 && (col == ColumnReq.ANY || s.color() == col)) return 0;
		if (col == ColumnReq.ANY) return Math.abs(v - h0);
		if (h0 >= v) return h0 - v + 2;
		return v - h0;
	}

	/** True when the surface already satisfies the requirement. */
	public static boolean satisfied(Surface s, ColumnReq want) {
		return s != null && s.level() == want.level() && (want.any() || s.color() == want.color());
	}

	// ------------------------------------------------------------------ pixels, progress

	/** Pixel indexes ({@code x + 128 * y}) whose final write happens during this trip's rows. */
	public int[] finalizedPixels(Trip trip) { return finalized[trip.index()].clone(); }

	/**
	 * The first trip with a pixel whose map byte differs from the blueprint, ignoring {@code defects} (pixel indexes);
	 * {@code trips().size()} when all match. Resume (§7) starts here.
	 */
	public int firstMismatchTrip(byte[] map, Set<Integer> defects) {
		for (int t = 0; t < trips.size(); t++)
			for (int i : finalized[t])
				if (map[i] != blueprint[i] && (defects == null || !defects.contains(i))) return t;
		return trips.size();
	}

	/** Pixel indexes of the given trip's finalized pixels whose map byte differs from the blueprint. */
	public int[] mismatches(Trip trip, byte[] map) {
		return Arrays.stream(finalized[trip.index()]).filter(i -> map[i] != blueprint[i]).toArray();
	}

	// ------------------------------------------------------------------ recycling and demand

	/**
	 * Columns dead when this trip starts: some earlier trip needed them and no standing row of this or a later trip does.
	 * Every one of them is worth mining back while it stands (tight reuse: the depot holds one chest per item, so blocks
	 * left in finished columns are lost to the rest of the build), wherever it is behind the band.
	 */
	public List<Integer> dyingColumns(Trip trip) {
		int t = trip.index();
		List<Integer> out = new ArrayList<>();
		for (int k = 0; k < MapGeometry.KEYS; k++)
			if (lastNeed[k] >= 0 && lastNeed[k] < t) out.add(k);
		return out;
	}

	/** {@link #dyingColumns(Trip)} that stand above the floor in {@code world}: those worth mining back. */
	public List<Integer> dyingColumns(Trip trip, SurfaceView world) {
		return dyingColumns(trip, world, k -> false);
	}

	/**
	 * {@link #dyingColumns(Trip)} still standing: above the floor in {@code world}, or, where the world view cannot see
	 * the column (its chunk is not loaded, as the band usually is not from the depot), when {@code standing} says it was
	 * last seen standing.
	 */
	public List<Integer> dyingColumns(Trip trip, SurfaceView world, java.util.function.IntPredicate standing) {
		List<Integer> out = new ArrayList<>();
		for (int k : dyingColumns(trip)) {
			Surface s = world.at(px(k), py(k));
			if (s != null ? recyclable(s) : standing.test(k)) out.add(k);
		}
		return out;
	}

	/**
	 * Whether a dead column is worth a visit: it holds placed blocks ({@link #holdsPlaced}), or (on the ground) it is a
	 * hole the dirt dug out of it can go back into, so the dirt does not pile up in the depot and the platform is left
	 * flat for the next map.
	 */
	public boolean recyclable(Surface s) {
		return holdsPlaced(s) || s != null && !airplace && s.level() < GROUND;
	}

	/**
	 * Every column some trip needed that still holds placed blocks once all trips are done: the recovery pass after the
	 * last trip (cleanup {@code RECOVER}) mines them all back, so no block of the build stays on the platform.
	 */
	public List<Integer> leftStanding(SurfaceView world, java.util.function.IntPredicate standing) {
		List<Integer> out = new ArrayList<>();
		for (int k = 0; k < MapGeometry.KEYS; k++) {
			if (lastNeed[k] < 0) continue;
			Surface s = world.at(px(k), py(k));
			if (s != null ? recyclable(s) : standing.test(k)) out.add(k);
		}
		return out;
	}

	/** Blocks that turn into another block when a block is placed on them: grass and mycelium (dirt), nylium (netherrack). */
	private static final Set<String> DIES_COVERED = Set.of("minecraft:grass_block", "minecraft:mycelium",
		"minecraft:crimson_nylium", "minecraft:warped_nylium");

	/**
	 * Whether the block turns into another when one is placed on top of it: such a block is mined before anything goes on
	 * it (it would come back as dirt or netherrack, lost to its color: the lab's grass came back as stacks of dirt).
	 */
	public static boolean diesCovered(String item) {
		return item != null && DIES_COVERED.contains(item);
	}

	/** Map color of dirt; a dirt top is the ground as well. */
	public static final int DIRT_COLOR = 10;

	/**
	 * Whether a column still holds a block the build placed, so recycling it gives blocks back: anything above the floor,
	 * and (on the ground) a block that replaced the ground block at level 1. That sunk block is the top of every column
	 * left at level 1 with a color, most of a random image's columns: leaving it there lost thousands of blocks a map.
	 */
	public boolean holdsPlaced(Surface s) {
		return holdsPlaced(s, airplace, groundColor);
	}

	/**
	 * {@link #holdsPlaced(Surface)} for the editor, which has no planner: the ground's color is only needed when the
	 * column's blocks are unknown ({@code groundColor} {@code < 0}: grass).
	 */
	public static boolean holdsPlaced(Surface s, boolean airplace, int groundColor) {
		if (s == null) return false;
		if (s.level() > (airplace ? EMPTY : GROUND)) return true;
		if (airplace || s.level() < GROUND) return false;
		return !groundTop(s, groundColor);
	}

	/** Whether the top block of a level-1 column is the ground itself (grass, dirt and the like). */
	private static boolean groundTop(Surface s, int groundColor) {
		List<String> st = s.stack();
		if (st != null && st.size() == s.level() + 1) {
			String top = st.get(s.level());
			return top == null || DIRT.equals(rawDrop(top)) || top.equals("minecraft:air");
		}
		return s.color() == DIRT_COLOR || s.color() == (groundColor < 0 ? 1 : groundColor);
	}

	/**
	 * The {@code SCARCE} choice (§5.3) among {@code dying}: columns whose top color's item has {@code stock} (chest plus
	 * carried) below its remaining demand from this trip on plus one stack.
	 */
	public List<Integer> scarce(Trip trip, List<Integer> dying, SurfaceView world, Map<String, Integer> stock) {
		Map<String, Integer> dem = demand(trip.index(), trips.size() - trip.index());
		List<Integer> out = new ArrayList<>();
		for (int k : dying) {
			Surface s = world.at(px(k), py(k));
			if (s == null) continue;
			String item = palette.get(s.color());
			if (item == null || !dem.containsKey(item)) continue;
			if (stock.getOrDefault(item, 0) < dem.get(item) + STACK) out.add(k);
		}
		return out;
	}

	/** Remaining demand per item id over trips {@code from .. from+count-1} (estimates, from the plan with full recycling). */
	public Map<String, Integer> demand(int fromTrip, int count) {
		int[] sum = new int[64];
		for (int t = Math.max(0, fromTrip); t < Math.min(trips.size(), fromTrip + count); t++)
			for (int c = 0; c < 64; c++) {
				sum[c] += colorCount[t][c];
				// NORMAL pixels of the ground's color stay untouched ground (level 1 under a level-1 neighbor): no block
				if (!airplace && c == groundColor) sum[c] -= normalCount[t][c];
			}
		Map<String, Integer> out = new TreeMap<>();
		for (int c = 0; c < 64; c++) if (sum[c] > 0) out.merge(palette.get(c), sum[c], Integer::sum);
		return out;
	}

	/**
	 * Peak stock needed per item id for the whole build: a dry run of this executor with full recycling (§4.1 PLAN).
	 * Counts, per color, the most columns topped with it at once, and for the filler item the most support blocks above
	 * the ground at once; then {@code n * 1.1 + 8} as in {@code plan_peak}. Computed once, then cached.
	 */
	public synchronized Map<String, Integer> peakStock() {
		if (peak != null) return peak;
		final int FILL = -3;
		int[] level = new int[MapGeometry.KEYS], color = new int[MapGeometry.KEYS];
		Arrays.fill(level, floorLevel());
		Arrays.fill(color, airplace ? -1 : 1);               // empty, or the untouched grass
		SurfaceView view = (x, y) -> {
			int k = key(x, y);
			return new Surface(level[k], color[k], List.of());
		};
		int[] maxCol = new int[64];
		int maxFill = 0;
		for (Trip t : trips) {
			for (int k : dyingColumns(t, view)) {
				level[k] = floorLevel();
				color[k] = airplace ? -1 : DIRT_COLOR;       // mined back, dirt put back in the ground
			}
			for (Map.Entry<Integer, ColumnReq> e : requirements(t, view).entrySet()) {
				int k = e.getKey();
				ColumnReq w = e.getValue();
				if (level[k] == w.level() && (w.any() || color[k] == w.color())) continue;
				level[k] = w.level();
				color[k] = w.any() ? FILL : w.color();
			}
			int[] now = new int[64];
			int fill = 0;
			for (int k = 0; k < MapGeometry.KEYS; k++) {
				boolean placedColor = color[k] >= 0 && (airplace || level[k] >= 2 || color[k] != 1 && color[k] != DIRT_COLOR);   // not the ground
				if (placedColor) now[color[k]]++;
				// supports: blocks above the ground under a color top, or the whole stack of a reference; with airplace,
				// one block per reference and one under a falling color above level 0
				if (airplace) fill += color[k] == FILL || level[k] > 0 && fallingColor(color[k]) ? 1 : 0;
				else fill += Math.max(0, level[k] - GROUND - (placedColor && level[k] >= 2 ? 1 : 0));
			}
			for (int c = 0; c < 64; c++) maxCol[c] = Math.max(maxCol[c], now[c]);
			maxFill = Math.max(maxFill, fill);
		}
		Map<String, Integer> out = new TreeMap<>();
		for (int c = 0; c < 64; c++)
			if (maxCol[c] > 0 && palette.containsKey(c)) out.merge(palette.get(c), (int) (maxCol[c] * 1.1) + 8, Integer::sum);
		out.merge(filler, (int) (maxFill * 1.1) + 8, Integer::sum);
		peak = Collections.unmodifiableMap(out);
		return peak;
	}

	// ------------------------------------------------------------------ loads (split_loads, inventory_plan, fits)

	/** One column's edit as items: mined (top first), then placements in order (null = any support). */
	record Ops(List<String> mined, List<String> places) {
		static final Ops NONE = new Ops(List.of(), List.of());
	}

	/**
	 * A dead column mined back: every placed block, top first, down to the floor or, on the ground, down to a ground block
	 * at level 1 (a block sunk into the ground comes out too; the editor puts dirt back in the hole when it carries some,
	 * which the load does not count on).
	 */
	Ops deadOps(Surface s) {
		if (s == null) s = unknown();
		if (!holdsPlaced(s)) return Ops.NONE;
		List<String> mined = new ArrayList<>();
		if (airplace) {
			for (int lv = s.level(); lv > EMPTY; lv--) {
				String item = airplaceItemAt(s, lv);
				if (item != null) mined.add(drop(item));
			}
			return new Ops(mined, List.of());
		}
		List<String> st = editable(s, Math.max(0, s.level()));
		while (!st.isEmpty()) {
			String top = st.getLast();
			if (st.size() == GROUND && (top == null || DIRT.equals(rawDrop(top)))) break;
			mined.add(drop(st.removeLast()));
		}
		return mined.isEmpty() ? Ops.NONE : new Ops(mined, List.of());
	}

	/** {@code column_ops}: the items mined and placed to bring a column to {@code want}. */
	Ops columnOps(Surface s, ColumnReq req) {
		if (s == null) s = unknown();
		if (satisfied(s, req)) return Ops.NONE;
		if (airplace) return airplaceOps(s, req);
		List<String> places = new ArrayList<>();
		int cur = s.level();
		for (int i = cur; i < 0; i++) places.add(null);  // a deeper hole: fill up to level 0 first
		cur = Math.max(cur, 0);
		List<String> st = editable(s, cur);
		List<Integer> stColor = new ArrayList<>();
		for (int i = 0; i < st.size(); i++) stColor.add(i == st.size() - 1 ? s.color() : colorOfItem.getOrDefault(keys.apply(st.get(i)), UNKNOWN_COLOR));
		int want = req.level();
		int col = req.color();
		int keep;
		if (col != ColumnReq.ANY && st.size() >= want && want > 0 && stColor.get(want - 1) != col) keep = want - 1;
		else if (col != ColumnReq.ANY && st.size() == want && want > 0 && stColor.get(want - 1) == col) keep = want;
		else keep = Math.min(st.size(), want);
		// a kept top that dies under the next block (grass...) comes out too; the ground's own block at level 1 stays
		if (keep < want && keep > GROUND && diesCovered(st.get(keep - 1))) keep--;
		List<String> mined = new ArrayList<>();
		while (st.size() > keep) mined.add(drop(st.removeLast()));
		int size = st.size();
		while (size < want) {
			places.add(col != ColumnReq.ANY && size == want - 1 ? itemOf(col) : null);
			size++;
		}
		return new Ops(mined, places);
	}

	/**
	 * Airplace: mine every block above the wanted level (top first) and a wrong block at it, then airplace one
	 * block there. Blocks below the surface are known from the stack (levels 0..surface) or else taken as air.
	 */
	private Ops airplaceOps(Surface s, ColumnReq req) {
		int want = req.level(), col = req.color();
		List<String> mined = new ArrayList<>();
		for (int lv = s.level(); lv > want; lv--) {
			String item = airplaceItemAt(s, lv);
			if (item != null) mined.add(drop(item));
		}
		String at = s.level() >= want ? airplaceItemAt(s, want) : null;
		boolean keep = at != null && (col == ColumnReq.ANY || colorOfItem.getOrDefault(keys.apply(at), UNKNOWN_COLOR) == col
			|| want == s.level() && s.color() == col);
		if (at != null && !keep) mined.add(drop(at));
		if (keep) return new Ops(mined, List.of());
		// a block right under the new one that would die covered (grass...) comes out first
		String under = want > 0 ? airplaceItemAt(s, want - 1) : null;
		if (diesCovered(under)) mined.add(drop(under));
		List<String> places = new ArrayList<>();
		// a falling color over air: a support under it first (level 0 stands on the floor)
		if (want > 0 && fallingColor(col) && (under == null || diesCovered(under))) places.add(null);
		places.add(col == ColumnReq.ANY ? null : itemOf(col));
		return new Ops(mined, places);
	}

	/** Item of the block at a level of an airplace column, null for air or unknown. */
	private String airplaceItemAt(Surface s, int lv) {
		if (lv < 0 || lv > s.level()) return null;
		List<String> st = s.stack();
		if (st != null && st.size() == s.level() + 1) {
			String item = st.get(lv);
			return item == null || item.equals("minecraft:air") ? null : item;
		}
		if (lv == s.level()) return itemOf(s.color());
		return null;
	}

	/** Items of the blocks at levels 1..cur, bottom to top, from the stack when known. */
	private List<String> editable(Surface s, int cur) {
		List<String> st = new ArrayList<>(cur);
		List<String> known = s.stack();
		if (known != null && known.size() == s.level() + 1 && s.level() >= 0) {
			st.addAll(known.subList(1, known.size()));
			return st;
		}
		for (int lv = 1; lv <= cur; lv++) {
			if (lv < cur) st.add(filler);
			else {
				String item = palette.get(s.color());
				st.add(item != null ? item : lv == GROUND ? DIRT : filler);
			}
		}
		return st;
	}

	private String itemOf(int color) {
		String item = palette.get(color);
		return item != null ? item : filler;
	}

	/** Maps a mined item to what it counts as (a {@code color:N} token for colors asked for by token); identity by default. */
	private java.util.function.UnaryOperator<String> keys = java.util.function.UnaryOperator.identity();

	/** Sets how items are counted ({@code io.Items::key} in game; the planner stays free of game state). */
	public void keys(java.util.function.UnaryOperator<String> keys) {
		this.keys = keys == null ? java.util.function.UnaryOperator.identity() : keys;
	}

	/** What mining a block gives back, as counted. */
	private String drop(String item) {
		return keys.apply(rawDrop(item));
	}

	private static String rawDrop(String item) {
		if (item == null || item.equals("minecraft:grass_block") || item.equals("minecraft:farmland")
			|| item.equals("minecraft:dirt_path") || item.equals("minecraft:mycelium") || item.equals("minecraft:podzol")) return DIRT;
		return item;
	}

	private boolean fillerClass(String item) {
		return item.equals(filler) || item.equals(DIRT);
	}

	static int slots(Map<String, Integer> inv) {
		int n = 0;
		for (int v : inv.values()) if (v > 0) n += (v + STACK - 1) / STACK;
		return n;
	}

	/** Result of running a load's ops against an inventory. */
	record Run(int peak, Map<String, Integer> shortfall, Map<String, Integer> end) {}

	/** {@code fits.run}: mined blocks go into the inventory; supports take filler or dirt, then the biggest spare pile. */
	Run run(List<Ops> ops, Map<String, Integer> start, Set<String> colorItems) {
		Map<String, Integer> inv = new HashMap<>(start);
		int peak = slots(inv);
		Map<String, Integer> shortfall = new HashMap<>();
		for (Ops op : ops) {
			for (String b : op.mined()) inv.merge(b, 1, Integer::sum);
			peak = Math.max(peak, slots(inv));
			for (String t : op.places()) {
				if (t == null) t = support(inv, colorItems);
				int v = inv.merge(t, -1, Integer::sum);
				if (v < 0) shortfall.merge(t, -v, Math::max);
			}
		}
		return new Run(peak, shortfall, inv);
	}

	private String support(Map<String, Integer> inv, Set<String> colorItems) {
		String best = null;
		for (Map.Entry<String, Integer> e : inv.entrySet())
			if (e.getValue() > 0 && fillerClass(e.getKey()) && (best == null || e.getValue() > inv.get(best)
				|| e.getValue().equals(inv.get(best)) && e.getKey().compareTo(best) < 0)) best = e.getKey();
		if (best != null) return best;
		for (Map.Entry<String, Integer> e : inv.entrySet())
			if (e.getValue() > 0 && !colorItems.contains(e.getKey()) && (best == null || e.getValue() > inv.get(best)
				|| e.getValue().equals(inv.get(best)) && e.getKey().compareTo(best) < 0)) best = e.getKey();
		return best != null ? best : filler;
	}

	private static Set<String> colorItems(List<Ops> ops) {
		Set<String> out = new HashSet<>();
		for (Ops op : ops) for (String t : op.places()) if (t != null) out.add(t);
		return out;
	}

	/** {@code fits}: can these edits run on one load that starts empty and withdraws exactly the shortfall? */
	boolean fits(List<Ops> ops, int slots) {
		Set<String> colors = colorItems(ops);
		Run first = run(ops, Map.of(), colors);
		return run(ops, first.shortfall(), colors).peak() <= slots;
	}

	/**
	 * Split the trip's edits (requirements vs. world, plus the dead columns chosen for recycling) into loads that fit
	 * {@link #BLOCK_SLOTS}, ordered along the arc, alternating west and east of the lane.
	 * <p>
	 * Each load is one contiguous run of the trip's columns in edit order: slices of {@link #SLICE} columns west to east,
	 * north to south within a slice. Its edits list every required column of that run (columns already right are no-ops
	 * for EDIT, and AUDIT still checks them) plus its dead columns ({@code want} = (1, ANY)). {@code withdraw} is net of
	 * what the bot is expected to carry at that load's RESTOCK ({@code carried} for the first load, then the estimated
	 * leftovers), assuming RESTOCK first deposits everything but the load's colors and one stack each of filler and dirt;
	 * plus {@link #MARGIN} per color when slots allow.
	 * @param carried item id -> count the bot carries now
	 */
	public List<Load> loads(Trip trip, Map<Integer, ColumnReq> req, List<Integer> recycle, SurfaceView world,
							Map<String, Integer> carried) {
		// edits in order: slice, then north to south, then west to east
		List<ColumnEdit> all = new ArrayList<>();
		Set<Integer> required = req.keySet();
		for (Map.Entry<Integer, ColumnReq> e : req.entrySet()) all.add(new ColumnEdit(e.getKey(), e.getValue(), false));
		if (recycle != null)
			for (int k : recycle)
				if (!required.contains(k)) all.add(new ColumnEdit(k, new ColumnReq(floorLevel(), ColumnReq.ANY), true));
		all.sort((a, b2) -> {
			int sa = px(a.key()) / SLICE, sb = px(b2.key()) / SLICE;
			if (sa != sb) return Integer.compare(sa, sb);
			if (py(a.key()) != py(b2.key())) return Integer.compare(py(a.key()), py(b2.key()));
			return Integer.compare(px(a.key()), px(b2.key()));
		});
		Map<Integer, Ops> opsOf = new HashMap<>();
		for (ColumnEdit e : all) {
			Surface s = world == null ? null : world.at(px(e.key()), py(e.key()));
			opsOf.put(e.key(), e.dead() ? deadOps(s) : columnOps(s, e.want()));
		}

		// split greedily at slice boundaries; a slice too big for one load is split by columns
		int cap = BLOCK_SLOTS - 2;                    // two slots for a carried stack of filler and of dirt
		List<List<ColumnEdit>> groups = new ArrayList<>();
		List<ColumnEdit> cur = new ArrayList<>();
		List<Ops> curOps = new ArrayList<>();
		int i = 0;
		while (i < all.size()) {
			int slice = px(all.get(i).key()) / SLICE;
			int j = i;
			while (j < all.size() && px(all.get(j).key()) / SLICE == slice) j++;
			List<ColumnEdit> sl = all.subList(i, j);
			List<Ops> slOps = new ArrayList<>(curOps);
			for (ColumnEdit e : sl) slOps.add(opsOf.get(e.key()));
			if (fits(slOps, cap)) {
				cur.addAll(sl);
				curOps = slOps;
				i = j;
				continue;
			}
			if (!cur.isEmpty() && hasWork(curOps)) {
				groups.add(cur);
				cur = new ArrayList<>();
				curOps = new ArrayList<>();
				continue;
			}
			for (ColumnEdit e : sl) {
				Ops op = opsOf.get(e.key());
				List<Ops> next = new ArrayList<>(curOps);
				next.add(op);
				if (!fits(next, cap) && hasWork(curOps)) {
					groups.add(cur);
					cur = new ArrayList<>();
					next = new ArrayList<>(List.of(op));
				}
				cur.add(e);
				curOps = next;
			}
			i = j;
		}
		if (!cur.isEmpty()) {
			if (!hasWork(curOps) && !groups.isEmpty()) groups.getLast().addAll(cur);
			else groups.add(cur);
		}
		// drop loads with nothing to do by merging them into a neighbour (they only carry audits)
		List<List<ColumnEdit>> merged = new ArrayList<>();
		List<ColumnEdit> pending = new ArrayList<>();
		for (List<ColumnEdit> g : groups) {
			boolean work = false;
			for (ColumnEdit e : g) work |= opsOf.get(e.key()) != Ops.NONE;
			if (!work) {
				if (merged.isEmpty()) pending.addAll(g);
				else merged.getLast().addAll(g);
				continue;
			}
			List<ColumnEdit> withPending = new ArrayList<>(pending);
			withPending.addAll(g);
			pending.clear();
			merged.add(withPending);
		}
		if (merged.isEmpty()) {
			if (pending.isEmpty()) return List.of();
			merged.add(pending);
		}

		// order: alternate west and east of the lane, each side from the lane outward
		List<List<ColumnEdit>> west = new ArrayList<>(), east = new ArrayList<>();
		for (List<ColumnEdit> g : merged) {
			int sum = 0;
			for (ColumnEdit e : g) sum += px(e.key());
			(sum < MapGeometry.PX * g.size() ? west : east).add(g);
		}
		Collections.reverse(west);
		List<List<ColumnEdit>> ordered = new ArrayList<>();
		for (int w = 0, e = 0; w < west.size() || e < east.size(); ) {
			if (w < west.size()) ordered.add(west.get(w++));
			if (e < east.size()) ordered.add(east.get(e++));
		}

		// withdrawals along the chain of loads
		List<Load> out = new ArrayList<>();
		Map<String, Integer> inv = new HashMap<>();
		if (carried != null) carried.forEach((k, v) -> { if (v > 0) inv.put(k, v); });
		for (List<ColumnEdit> g : ordered) {
			List<Ops> ops = new ArrayList<>();
			for (ColumnEdit e : g) ops.add(opsOf.get(e.key()));
			Set<String> colors = colorItems(ops);
			Map<String, Integer> need = new HashMap<>();
			for (Ops op : ops) for (String t : op.places()) if (t != null) need.merge(t, 1, Integer::sum);
			Map<String, Integer> kept = new HashMap<>();
			for (Map.Entry<String, Integer> e : inv.entrySet()) {
				String k = e.getKey();
				if (colors.contains(k)) kept.put(k, Math.min(e.getValue(), need.get(k) + MARGIN));
				else if (fillerClass(k)) kept.put(k, Math.min(e.getValue(), STACK));
			}
			Run r = run(ops, kept, colors);
			if (run(ops, add(kept, r.shortfall()), colors).peak() > BLOCK_SLOTS) {
				kept.keySet().removeIf(k -> !colors.contains(k));
				r = run(ops, kept, colors);
			}
			Map<String, Integer> withdraw = new TreeMap<>(r.shortfall());
			for (String c : new java.util.TreeSet<>(colors)) {
				Map<String, Integer> more = new HashMap<>(withdraw);
				more.merge(c, MARGIN, Integer::sum);
				if (run(ops, add(kept, more), colors).peak() <= BLOCK_SLOTS) withdraw = new TreeMap<>(more);
			}
			withdraw.values().removeIf(v -> v <= 0);
			Run done = run(ops, add(kept, withdraw), colors);
			inv.clear();
			done.end().forEach((k, v) -> { if (v > 0) inv.put(k, v); });
			// the carried items not kept were deposited at this load's restock
			int firstSlice = px(g.getFirst().key()) / SLICE;
			int minX = 127, maxX = 0, maxY = -1;
			for (ColumnEdit e : g) {
				if (px(e.key()) / SLICE != firstSlice) continue;
				minX = Math.min(minX, px(e.key()));
				maxX = Math.max(maxX, px(e.key()));
				maxY = Math.max(maxY, py(e.key()));
			}
			out.add(new Load(out.size(), List.copyOf(g), Collections.unmodifiableMap(withdraw), (minX + maxX) / 2, maxY + 2));
		}
		return Collections.unmodifiableList(out);
	}

	private static boolean hasWork(List<Ops> ops) {
		for (Ops op : ops) if (op != Ops.NONE) return true;
		return false;
	}

	private static Map<String, Integer> add(Map<String, Integer> a, Map<String, Integer> b) {
		Map<String, Integer> out = new HashMap<>(a);
		b.forEach((k, v) -> out.merge(k, v, Integer::sum));
		return out;
	}

	/** Most block slots a load needs at once, starting from its withdrawal (for checks). */
	public int peakSlots(Load load, SurfaceView world) {
		List<Ops> ops = new ArrayList<>();
		for (ColumnEdit e : load.edits()) {
			Surface s = world.at(px(e.key()), py(e.key()));
			ops.add(e.dead() ? deadOps(s) : columnOps(s, e.want()));
		}
		return run(ops, load.withdraw(), colorItems(ops)).peak();
	}
}
