package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.config.MapArtistConfig;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The station yard of doc/platform.md §2, derived from the agent's configured platform. Every position of a task comes
 * from here: the website sends only the blueprint, the palette and policies, never a coordinate. What each restock chest
 * holds is not configured: the agent reads the chests at PREPARE.SURVEY and {@link #assign}s keys to them.
 */
public final class Yard {
	private Yard() {}

	/** Restock chests per column of the default grid: R0..R19 at x = cx+2, R20..R39 at cx+5, and so on every 3 blocks east. */
	public static final int CHESTS_PER_COLUMN = 20;
	/** Spots of the default grid used when the config lists no restock chests: 4 columns. */
	public static final int GRID_CHESTS = 4 * CHESTS_PER_COLUMN;

	/** Grid spot i: column {@code i / 20} at {@code cx + 2 + 3·column}, every other block south from {@code cz + 66}. */
	public static BlockPos restockChest(MapArtistConfig.Platform p, int i) {
		return new BlockPos(128 * p.a + 2 + 3 * (i / CHESTS_PER_COLUMN), p.groundY + 1, 128 * p.b + 66 + 2 * (i % CHESTS_PER_COLUMN));
	}

	/** The restock chest spots: the config's list, or the default grid when it lists none. Malformed entries are skipped. */
	public static List<BlockPos> chestSpots(MapArtistConfig.Platform p) {
		Set<BlockPos> out = new LinkedHashSet<>();
		if (p.restockChests != null && !p.restockChests.isEmpty()) {
			for (int[] c : p.restockChests) if (c != null && c.length == 3) out.add(new BlockPos(c[0], c[1], c[2]));
		} else {
			for (int i = 0; i < GRID_CHESTS; i++) out.add(restockChest(p, i));
		}
		return new ArrayList<>(out);
	}

	/**
	 * Fills in the task's site from the platform: the cell, the restock chest spots, the stations and the airplace
	 * setting. Anything the request carried there is replaced; which chest holds what is left to PREPARE.SURVEY.
	 */
	public static void apply(BuildTask task, MapArtistConfig.Platform p) {
		int cx = 128 * p.a, cz = 128 * p.b, y = p.groundY + 1;
		task.platform = new BuildTask.Platform();
		task.platform.a = p.a;
		task.platform.b = p.b;
		task.platform.groundY = p.groundY;
		task.filler = p.filler;
		task.chestSpots = chestSpots(p);
		task.restockChests = new LinkedHashMap<>();

		MapArtistConfig.Stations s = p.stations != null ? p.stations : new MapArtistConfig.Stations();
		task.dumpChest = at(s.dumpChest, new BlockPos(cx - 2, y, cz + 66));
		task.foodChest = at(s.foodChest, new BlockPos(cx - 2, y, cz + 68));
		task.productChest = at(s.productChest, new BlockPos(cx - 2, y, cz + 70));
		task.cartographyTable = at(s.cartographyTable, new BlockPos(cx - 2, y, cz + 72));
		task.anvil = at(s.anvil, new BlockPos(cx - 2, y, cz + 74));
		task.xpBath = p.xpBath ? at(s.xpBath, new BlockPos(cx - 3, y, cz + 76)) : null;
		task.xpLeverInverted = p.xpLeverInverted;
		task.spawnPoint = at(s.spawnPoint, new BlockPos(cx - 2, y, cz + 80));
		if (task.settings == null) task.settings = new BuildSettings();
		task.settings.airplace = p.airplace;
	}

	/** A configured station position {@code [x, y, z]}, else the standard spot. */
	private static BlockPos at(int[] pos, BlockPos standard) {
		return pos != null && pos.length == 3 ? new BlockPos(pos[0], pos[1], pos[2]) : standard;
	}

	/**
	 * Which chest each key is taken from and put back into, from what the chests hold (by key): the chest with the most of
	 * it (the first read on a tie). A key no chest holds gets an empty chest of its own while one is left, so what the
	 * build mines back has a home the next survey finds; else it has none (a supply pause asks for it).
	 */
	public static Map<String, BlockPos> assign(Collection<String> keys, List<TaskRecord.ChestRead> chests) {
		Map<String, BlockPos> out = new LinkedHashMap<>();
		Set<BlockPos> used = new LinkedHashSet<>();
		List<String> missing = new ArrayList<>();
		for (String key : new LinkedHashSet<>(keys)) {
			BlockPos best = null;
			int most = 0;
			for (TaskRecord.ChestRead c : chests) {
				int n = c.items.getOrDefault(key, 0);
				if (n > most) {
					most = n;
					best = c.pos;
				}
			}
			if (best != null) {
				out.put(key, best);
				used.add(best);
			} else {
				missing.add(key);
			}
		}
		List<BlockPos> empty = new ArrayList<>();
		for (TaskRecord.ChestRead c : chests) {
			boolean none = c.items.values().stream().allMatch(n -> n == null || n <= 0);
			if (none && !used.contains(c.pos)) empty.add(c.pos);
		}
		for (int i = 0; i < missing.size() && i < empty.size(); i++) out.put(missing.get(i), empty.get(i));
		return out;
	}

	/** Another chest than {@code not} last read holding some of the key (the most), or null. */
	public static BlockPos another(String key, BlockPos not, List<TaskRecord.ChestRead> chests) {
		BlockPos best = null;
		int most = 0;
		for (TaskRecord.ChestRead c : chests) {
			int n = c.items.getOrDefault(key, 0);
			if (n > most && !c.pos.equals(not)) {
				most = n;
				best = c.pos;
			}
		}
		return best;
	}
}
