package plugin.kelvinlby.mapartist.build.service;

import com.zenith.Proxy;
import com.zenith.cache.data.entity.Entity;
import com.zenith.cache.data.entity.EntityPlayer;
import com.zenith.module.impl.KillAura;
import com.zenith.util.config.Config;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.interact.Hotbar;

import java.util.Set;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.MODULE;
import static com.zenith.Globals.PLAYER_LISTS;

/** Reading threats from the entity cache, and the activities that answer them (§6.2: mob, player, stranger, restart). */
public final class Threats {
	private Threats() {}

	private static double distSq(Entity e) {
		double dx = e.getX() - BOT.getX(), dy = e.getY() - BOT.getY(), dz = e.getZ() - BOT.getZ();
		return dx * dx + dy * dy + dz * dz;
	}

	/** The nearest hostile mob within {@code range} blocks, or null. */
	public static Entity hostileNear(double range) {
		Set<EntityType> hostile;
		try {
			hostile = MODULE.get(KillAura.class).getHostileEntities();
		} catch (RuntimeException e) {
			return null;
		}
		Entity best = null;
		double bestD = range * range;
		for (Entity e : CACHE.getEntityCache().getEntities().values()) {
			if (e instanceof EntityPlayer || !hostile.contains(e.getEntityType())) continue;
			double d = distSq(e);
			if (d <= bestD) {
				bestD = d;
				best = e;
			}
		}
		return best;
	}

	/** A player in the entity cache (visual range) who is not the bot and not on the friends list, or null. */
	public static EntityPlayer strangerNear() {
		for (EntityPlayer p : CACHE.getEntityCache().getPlayers().values()) {
			if (p.isSelfPlayer() || p.getEntityId() == CACHE.getPlayerCache().getEntityId()) continue;
			if (p.getUuid() != null && PLAYER_LISTS.getFriendsList().contains(p.getUuid())) continue;
			return p;
		}
		return null;
	}

	/** Selects hotbar 0 (map out of hand), then disconnects; ZenithProxy's AutoReconnect brings the bot back later. */
	public static Activity disconnect(Object owner, String reason) {
		return new Activity() {
			private int ticks;

			@Override
			public Status tick() {
				Hands.still(owner);
				if (!Hands.select(owner, Hands.PICKAXE) && ++ticks < 10) return Status.RUNNING;
				Proxy.getInstance().disconnect(reason);
				return Status.DONE;
			}

			@Override public void abort() {}
		};
	}

	/**
	 * Lets ZenithProxy's KillAura fight hostile mobs with the weapon until none is within 8 blocks for 3 s (at most
	 * 60 s). KillAura's settings are changed for the fight and put back after it, also on abort.
	 */
	public static Activity killAura() {
		return new Activity() {
			private Config.Client.Extra.KillAura saved;
			private long start, clearSince;

			@Override
			public Status tick() {
				Config.Client.Extra.KillAura k = CONFIG.client.extra.killAura;
				long now = System.currentTimeMillis();
				if (saved == null) {
					saved = new Config.Client.Extra.KillAura();
					copy(k, saved);
					k.enabled = true;
					k.targetHostileMobs = true;
					k.targetPlayers = false;
					k.switchWeapon = true;
					// One above the walk and the machine's stand-still request, so its attacks are not dropped
					k.actionPriority = Hands.CLICK_PRIORITY;
					MODULE.get(KillAura.class).syncEnabledFromConfig();
					start = now;
				}
				if (hostileNear(8) != null) clearSince = 0;
				else if (clearSince == 0) clearSince = now;
				if ((clearSince != 0 && now - clearSince >= 3_000) || now - start >= 60_000) {
					restore();
					return Status.DONE;
				}
				return Status.RUNNING;
			}

			private void restore() {
				if (saved == null) return;
				copy(saved, CONFIG.client.extra.killAura);
				saved = null;
				MODULE.get(KillAura.class).syncEnabledFromConfig();
				// The weapon may be in hand now: the pickaxe goes back
				if (Hotbar.selected() != Hands.PICKAXE) Hands.select(this, Hands.PICKAXE);
			}

			@Override public boolean atSafePoint() { return false; }
			@Override public void abort() { restore(); }
		};
	}

	private static void copy(Config.Client.Extra.KillAura from, Config.Client.Extra.KillAura to) {
		to.enabled = from.enabled;
		to.targetHostileMobs = from.targetHostileMobs;
		to.targetPlayers = from.targetPlayers;
		to.switchWeapon = from.switchWeapon;
		to.actionPriority = from.actionPriority;
	}
}
