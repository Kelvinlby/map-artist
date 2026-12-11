package plugin.kelvinlby.mapartist.build.io;

import com.zenith.cache.data.map.StoredMapData;

import java.util.Arrays;

import static com.zenith.Globals.CACHE;

/**
 * The bytes of a map id, from ZenithProxy's map data cache (build-state-machine.md §2).
 * <p>
 * Completeness is tracked from the map packets themselves (ZenithProxy's cache does not record which pixels arrived);
 * call {@link #init()} at plugin load so no packet is missed. ZenithProxy caches at most
 * {@code debug.server.cache.maxCachedMaps} (128) maps and clears them on disconnect.
 */
public final class MapView {
	private MapView() {}

	/** Starts listening to map packets. Idempotent; also done by the first call of any method here. */
	public static void init() {
		IoPackets.ensure();
	}

	private static StoredMapData stored(int mapId) {
		IoPackets.ensure();
		return CACHE.getMapDataCache().getMapDataMap().get(mapId);
	}

	/** A copy of the map's 16384 color bytes ({@code x + 128 * y}), or null when no data has arrived. */
	public static byte[] colors(int mapId) {
		StoredMapData d = stored(mapId);
		if (d == null || d.getData() == null) return null;
		byte[] data = d.getData();
		return Arrays.copyOf(data, 128 * 128);
	}

	/**
	 * True when the cache holds the whole 128x128 (a new holder gets the whole map first).
	 * <p>
	 * A map that was already cached before the listener was registered counts as complete. That is safe for resume:
	 * pixels never received are 0 (NONE), a byte no blueprint uses, so they show as mismatches and resume earlier.
	 */
	public static boolean complete(int mapId) {
		if (stored(mapId) == null) return false;
		int n = IoPackets.covered(mapId);
		return n < 0 || n >= 128 * 128;
	}

	/** The map id ({@code map_id} component) of the filled map in a player-inventory container slot, or null. */
	public static Integer mapIdIn(int slot) {
		return Items.mapId(Inventory.stack(slot));
	}

	/** Whether the map with this id is locked, or null when unknown. */
	public static Boolean locked(int mapId) {
		StoredMapData d = stored(mapId);
		return d == null ? null : d.isLocked();
	}

	/** Player-inventory container slots (9..45) holding a filled map with this id. */
	public static int[] slotsWith(int mapId) {
		int[] out = new int[37];
		int n = 0;
		for (int s = Inventory.MAIN_START; s <= Inventory.OFFHAND; s++) {
			Integer id = mapIdIn(s);
			if (id != null && id == mapId) out[n++] = s;
		}
		return Arrays.copyOf(out, n);
	}
}
