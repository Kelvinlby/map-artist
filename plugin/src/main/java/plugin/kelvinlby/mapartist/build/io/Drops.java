package plugin.kelvinlby.mapartist.build.io;

import com.zenith.cache.data.entity.Entity;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.zenith.Globals.CACHE;

/**
 * Ages of the item drops on the platform: every drop that appears there is tracked from the moment it is first seen, with
 * its last known position, and stays tracked while it is out of view (its chunk unloaded), so walking away and back,
 * or a restart (the list is saved in the task record), does not restart its clock: the item's real age is not sent to
 * clients. Drops elsewhere (other people's) are ignored. A tracked drop is forgotten when it is missing within
 * {@link #TRACKING_RANGE} of the bot (picked up, merged or despawned: the server sends items only that close, far less
 * than the chunk view distance), or once it is older than the lifetime (despawned wherever it lay).
 * <p>
 * The server despawns a drop after {@code settings.dropDespawnSeconds}; the build collects before that. A drop first
 * seen far off or after a gap in scanning (not one the bot saw fall: its own breaks drop within reach) may be older than
 * it looks and is taken as half its lifetime old. Scanned once per client tick by the build machine; client tick thread
 * only.
 */
public final class Drops {
	/** A tracked drop: when it was first seen (wall clock) and where it was last seen. */
	public record Tracked(int id, long bornMs, double x, double y, double z) {}

	private static final Map<Integer, Tracked> TRACKED = new HashMap<>();
	/** Drops the collector tried every standing cell for: not counted as due again (no collect-edit loop over them). */
	private static final Set<Integer> ABANDONED = new HashSet<>();
	/** Distance within which a new drop counts as one the bot saw fall (its own breaks are within reach). */
	private static final double WATCH_RANGE = 8;
	/** A pause in scanning longer than this means drops first seen next may be old. */
	private static final long GAP_MILLIS = 5_000;
	/** A tracked id seen again further than this from where it was is another entity (ids are reused after a server restart). */
	private static final double SAME_DROP = 4;
	private static long lastScan;
	/** Within this horizontal distance every item is sent to the client, so a tracked drop missing there is gone. */
	private static final double TRACKING_RANGE = 24;
	/** Which (x, z) block columns are the platform; nothing until the build sets it. */
	private static java.util.function.BiPredicate<Integer, Integer> platform = (x, z) -> false;

	private Drops() {}

	/** Sets the platform's area (the cell, its north strip, the lane and the depot, with a margin). */
	public static void platform(java.util.function.BiPredicate<Integer, Integer> area) {
		platform = area == null ? (x, z) -> false : area;
	}

	/** The tracked drops, to save in the task record. */
	public static java.util.List<Tracked> export() {
		return java.util.List.copyOf(TRACKED.values());
	}

	/** Restores the tracked drops saved in the task record (after a restart). */
	public static void restore(java.util.List<Tracked> saved) {
		TRACKED.clear();
		if (saved != null) for (Tracked t : saved) if (t != null) TRACKED.put(t.id(), t);
	}

	/** Records new drops on the platform, moves the ones seen again, and forgets the ones gone. */
	public static void scan() {
		long now = System.currentTimeMillis();
		long life = lifetimeMillis();
		boolean gap = lastScan == 0 || now - lastScan > GAP_MILLIS;
		lastScan = now;
		Set<Integer> present = new HashSet<>();
		double bx = com.zenith.Globals.BOT.getX(), bz = com.zenith.Globals.BOT.getZ();
		for (Entity e : CACHE.getEntityCache().getEntities().values()) {
			if (e == null || e.getEntityType() != EntityType.ITEM || e.isRemoved()) continue;
			if (!platform.test((int) Math.floor(e.getX()), (int) Math.floor(e.getZ()))) continue;
			present.add(e.getEntityId());
			Tracked t = TRACKED.get(e.getEntityId());
			if (t != null && Math.hypot(e.getX() - t.x(), e.getZ() - t.z()) <= SAME_DROP + Math.abs(e.getY() - t.y())) {
				TRACKED.put(t.id(), new Tracked(t.id(), t.bornMs(), e.getX(), e.getY(), e.getZ()));
				continue;
			}
			boolean unwatched = gap || Math.hypot(e.getX() - bx, e.getZ() - bz) > WATCH_RANGE;
			TRACKED.put(e.getEntityId(), new Tracked(e.getEntityId(), unwatched ? now - life / 2 : now, e.getX(), e.getY(), e.getZ()));
		}
		// gone only where the server would still be sending it: items reach a client within the entity tracking range
		// (Spigot's misc range, 32 by default), far less than the chunk view distance, so a drop missing from a loaded
		// chunk further off may simply not be sent
		TRACKED.values().removeIf(t -> !present.contains(t.id())
			&& (now - t.bornMs() > life || Math.hypot(t.x() - bx, t.z() - bz) <= TRACKING_RANGE));
		ABANDONED.retainAll(TRACKED.keySet());
	}

	/** Milliseconds since the drop was first seen (0 when not seen yet). */
	public static long ageMillis(int entityId) {
		Tracked t = TRACKED.get(entityId);
		return t == null ? 0 : System.currentTimeMillis() - t.bornMs();
	}

	/** The age of the oldest drop in the box, in milliseconds (0 when there is none). */
	public static long oldestMillis(BlockPos min, BlockPos max) {
		long oldest = 0, now = System.currentTimeMillis();
		// tracked drops, in view or not
		for (Tracked t : TRACKED.values()) {
			if (ABANDONED.contains(t.id())) continue;
			if (t.x() < min.getX() || t.x() >= max.getX() + 1 || t.z() < min.getZ() || t.z() >= max.getZ() + 1) continue;
			if (t.y() < min.getY() || t.y() >= max.getY() + 1) continue;
			oldest = Math.max(oldest, now - t.bornMs());
		}
		return oldest;
	}

	/** The collector gave up on this drop (no standing cell reaches it). */
	public static void abandon(int entityId) {
		ABANDONED.add(entityId);
	}

	/** The server's drop lifetime from the agent's settings, in milliseconds. */
	public static long lifetimeMillis() {
		return MapArtistPlugin.CONFIG.get().settings.dropDespawnSeconds * 1000L;
	}
}
