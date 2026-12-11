package plugin.kelvinlby.mapartist.build.io;

/** The bytes of a map id, from ZenithProxy's map data cache (build-state-machine.md §2). */
public final class MapView {
	private MapView() {}

	/** A copy of the map's 16384 color bytes ({@code x + 128 * y}), or null when no data has arrived. */
	public static byte[] colors(int mapId) { throw new UnsupportedOperationException("TODO io"); }

	/** True when the cache holds the whole 128x128 (a new holder gets the whole map first). */
	public static boolean complete(int mapId) { throw new UnsupportedOperationException("TODO io"); }

	/** The map id ({@code map_id} component) of the filled map in a player-inventory container slot, or null. */
	public static Integer mapIdIn(int slot) { throw new UnsupportedOperationException("TODO io"); }

	/** Whether the map with this id is locked, or null when unknown. */
	public static Boolean locked(int mapId) { throw new UnsupportedOperationException("TODO io"); }

	/** Player-inventory container slots (9..45) holding a filled map with this id. */
	public static int[] slotsWith(int mapId) { throw new UnsupportedOperationException("TODO io"); }
}
