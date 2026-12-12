package plugin.kelvinlby.mapartist.build;

import plugin.kelvinlby.mapartist.config.MapArtistConfig;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The station yard of doc/platform.md §2, derived from the agent's configured platform. Every position of a task comes
 * from here: the website sends only the blueprint, the palette and policies, never a coordinate.
 */
public final class Yard {
	private Yard() {}

	/** Restock chests per column: R0..R19 at x = cx+2, R20..R39 at cx+5, and so on every 3 blocks east. */
	public static final int CHESTS_PER_COLUMN = 20;

	/** Restock chest i: column {@code i / 20} at {@code cx + 2 + 3·column}, every other block south from {@code cz + 66}. */
	public static BlockPos restockChest(MapArtistConfig.Platform p, int i) {
		return new BlockPos(128 * p.a + 2 + 3 * (i / CHESTS_PER_COLUMN), p.groundY + 1, 128 * p.b + 66 + 2 * (i % CHESTS_PER_COLUMN));
	}

	/**
	 * Fills in the task's site from the platform: the cell, the restock chests (filler, {@code minecraft:map},
	 * {@code minecraft:glass_pane}, then the palette by color id, one chest per distinct item), the stations and the
	 * airplace setting. Anything the request carried there is replaced.
	 */
	public static void apply(BuildTask task, MapArtistConfig.Platform p) {
		int cx = 128 * p.a, cz = 128 * p.b, y = p.groundY + 1;
		task.platform = new BuildTask.Platform();
		task.platform.a = p.a;
		task.platform.b = p.b;
		task.platform.groundY = p.groundY;
		task.filler = p.filler;

		List<String> items = new ArrayList<>(List.of(p.filler, "minecraft:map", "minecraft:glass_pane"));
		items.addAll(new TreeMap<>(task.palette).values());
		Map<String, BlockPos> chests = new LinkedHashMap<>();
		int i = 0;
		for (String item : items) if (!chests.containsKey(item)) chests.put(item, restockChest(p, i++));
		task.restockChests = chests;

		task.dumpChest = new BlockPos(cx - 2, y, cz + 66);
		task.foodChest = new BlockPos(cx - 2, y, cz + 68);
		task.productChest = new BlockPos(cx - 2, y, cz + 70);
		task.cartographyTable = new BlockPos(cx - 2, y, cz + 72);
		task.xpBath = p.xpBath ? new BlockPos(cx - 3, y, cz + 76) : null;
		task.xpLeverInverted = p.xpLeverInverted;
		task.spawnPoint = new BlockPos(cx - 2, y, cz + 80);
		if (task.settings == null) task.settings = new BuildSettings();
		task.settings.airplace = p.airplace;
	}
}
