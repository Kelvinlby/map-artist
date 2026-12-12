package plugin.kelvinlby.mapartist.build.io;

import com.zenith.cache.data.entity.Entity;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.HashSet;
import java.util.Set;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;

/**
 * Whether the xp bath runs, from what it does, not from its lever: a thrown xp bottle appearing near it. A machine may
 * start on the lever going on or going off, or react to its changes rather than its position, so only its effect tells
 * on from off. Entities reach the client only within the tracking range, so the bath is sensed only while the bot is
 * near it ({@link #near}). Scanned once per client tick by the service layer; client tick thread only.
 */
public final class XpSense {
	/** Bottles seen near the bath (entity ids), so each counts once when it appears. */
	private static final Set<Integer> SEEN = new HashSet<>();
	/** Distance from the bath within which a bottle counts as its. */
	private static final double RANGE = 8;
	/** Distance from the bath within which the bot sees its bottles. */
	private static final double SENSE_RANGE = 20;
	private static long lastBottle;

	private XpSense() {}

	/** Notes new xp bottles near the bath. */
	public static void scan(BlockPos bath) {
		if (bath == null) return;
		double cx = bath.getX() + 0.5, cy = bath.getY() + 1, cz = bath.getZ() + 0.5;
		Set<Integer> present = new HashSet<>();
		for (Entity e : CACHE.getEntityCache().getEntities().values()) {
			if (e == null || e.getEntityType() != EntityType.EXPERIENCE_BOTTLE || e.isRemoved()) continue;
			double dx = e.getX() - cx, dy = e.getY() - cy, dz = e.getZ() - cz;
			if (dx * dx + dy * dy + dz * dz > RANGE * RANGE) continue;
			present.add(e.getEntityId());
			if (SEEN.add(e.getEntityId())) lastBottle = System.currentTimeMillis();
		}
		SEEN.retainAll(present);
	}

	/** When the last new bottle appeared near the bath (wall clock ms), 0 if never. */
	public static long lastBottle() {
		return lastBottle;
	}

	/** Whether the bot is near enough to the bath to see its bottles. */
	public static boolean near(BlockPos bath) {
		if (bath == null) return false;
		double dx = BOT.getX() - (bath.getX() + 0.5), dz = BOT.getZ() - (bath.getZ() + 0.5);
		return dx * dx + dz * dz <= SENSE_RANGE * SENSE_RANGE;
	}

	/** Whether a bottle appeared within the last {@code millis}. */
	public static boolean firedWithin(long millis) {
		return lastBottle > 0 && System.currentTimeMillis() - lastBottle < millis;
	}
}
