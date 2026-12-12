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
 * Ages of item drops: when each item entity was first seen in ZenithProxy's entity cache. The server despawns a drop
 * after {@code settings.dropDespawnSeconds} (a server setting, 300 s in vanilla); the build collects before that. A drop
 * that was already lying there when first seen counts from then, so its age is a lower bound. Scanned once per client
 * tick by the build machine; client tick thread only.
 */
public final class Drops {
	private static final Map<Integer, Long> FIRST_SEEN = new HashMap<>();
	/** Drops the collector tried every standing cell for: not counted as due again (no collect-edit loop over them). */
	private static final Set<Integer> ABANDONED = new HashSet<>();

	private Drops() {}

	/** Records new item entities and forgets the ones gone. */
	public static void scan() {
		long now = System.currentTimeMillis();
		Set<Integer> present = new HashSet<>();
		for (Entity e : CACHE.getEntityCache().getEntities().values()) {
			if (e == null || e.getEntityType() != EntityType.ITEM || e.isRemoved()) continue;
			present.add(e.getEntityId());
			FIRST_SEEN.putIfAbsent(e.getEntityId(), now);
		}
		FIRST_SEEN.keySet().retainAll(present);
		ABANDONED.retainAll(present);
	}

	/** Milliseconds since the drop was first seen (0 when not seen yet). */
	public static long ageMillis(int entityId) {
		Long t = FIRST_SEEN.get(entityId);
		return t == null ? 0 : System.currentTimeMillis() - t;
	}

	/** The age of the oldest drop in the box, in milliseconds (0 when there is none). */
	public static long oldestMillis(BlockPos min, BlockPos max) {
		long oldest = 0;
		for (WorldView.Drop d : WorldView.drops(min, max))
			if (!ABANDONED.contains(d.entityId())) oldest = Math.max(oldest, ageMillis(d.entityId()));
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
