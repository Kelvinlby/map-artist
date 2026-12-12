package plugin.kelvinlby.mapartist.build.machine;

import com.zenith.Proxy;
import com.zenith.cache.data.entity.EntityPlayer;
import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.SetHeldItem;
import com.zenith.feature.player.ClickTarget;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.dimension.DimensionData;
import com.zenith.mc.dimension.DimensionRegistry;
import com.zenith.mc.item.ItemRegistry;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.navigate.Walker;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;

/** The few ZenithProxy reads and requests the machine makes itself. Everything else goes through the build parts. */
final class Game {
	/** Inventory priority of the I1 deselect: above AutoTotem (13000), so nothing keeps the map in hand outside HOLD. */
	static final int DESELECT_PRIORITY = 15_000;

	private Game() {}

	/** Connected, past the queue, with a player entity. */
	static boolean online() {
		try {
			Proxy proxy = Proxy.getInstance();
			return proxy != null && proxy.isConnected() && !proxy.isInQueue() && CACHE.getPlayerCache().getThePlayer() != null;
		} catch (RuntimeException e) {
			return false;
		}
	}

	static boolean overworld() {
		DimensionData dim = CACHE.getChunkCache().getCurrentDimension();
		return dim != null && dim.id() == DimensionRegistry.OVERWORLD.get().id();
	}

	/** Health, or -1 when unknown. */
	static float health() {
		EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
		if (p == null || p.getHealth() == null) return -1;
		return p.getHealth();
	}

	static boolean alive() {
		return health() > 0 && !CACHE.getPlayerCache().isRespawning();
	}

	/** Position as last sent to the server (the player cache). */
	/**
	 * Chest visits in a short walking order: greedy nearest neighbour from the bot, so a depot of many chests is walked
	 * along once instead of back and forth in the order the items happen to come in.
	 */
	static <V> java.util.List<java.util.Map.Entry<plugin.kelvinlby.mapartist.navigate.geom.BlockPos, V>> tour(
			java.util.Collection<java.util.Map.Entry<plugin.kelvinlby.mapartist.navigate.geom.BlockPos, V>> visits) {
		var left = new java.util.ArrayList<>(visits);
		var out = new java.util.ArrayList<java.util.Map.Entry<plugin.kelvinlby.mapartist.navigate.geom.BlockPos, V>>(left.size());
		double x = x(), z = z();
		while (!left.isEmpty()) {
			int best = 0;
			double bestD = Double.MAX_VALUE;
			for (int i = 0; i < left.size(); i++) {
				var p = left.get(i).getKey();
				double dx = p.getX() + 0.5 - x, dz = p.getZ() + 0.5 - z, d = dx * dx + dz * dz;
				if (d < bestD) { bestD = d; best = i; }
			}
			var e = left.remove(best);
			out.add(e);
			x = e.getKey().getX() + 0.5;
			z = e.getKey().getZ() + 0.5;
		}
		return out;
	}

	static double x() { return CACHE.getPlayerCache().getX(); }

	static double z() { return CACHE.getPlayerCache().getZ(); }

	/** A server teleport (setback) that the client has not answered yet. */
	static boolean teleportPending() {
		return !CACHE.getPlayerCache().getTeleportQueue().isEmpty();
	}

	static int selected() {
		return Hotbar.selected();
	}

	/** Asks for hotbar {@code index} to be selected; no-op when it is. */
	static void select(Object owner, int index, int priority) {
		if (Hotbar.selected() == index) return;
		INVENTORY.submit(InventoryActionRequest.builder().owner(owner).priority(priority).actions(new SetHeldItem(index)).build());
	}

	/** I1: hotbar 0 at once, ahead of every module. */
	static void deselectMap(Object owner) {
		if (Hotbar.selected() == 8) select(owner, 0, DESELECT_PRIORITY);
	}

	/**
	 * I6: no movement keys, look kept where it is, no clicks, at the walker's priority. Lower-priority modules (AntiAFK
	 * 5000, SpawnPatrol, the pathfinder) are refused for this tick, including their look changes. A request submitted
	 * earlier this tick at the same priority (the walker, a placer) wins, since the input manager keeps the first.
	 */
	static void standStill(Object owner) {
		INPUTS.submit(InputRequest.builder().owner(owner).input(Input.builder().build())
			.yaw(BOT.getYaw()).pitch(BOT.getPitch()).priority(Walker.INPUT_PRIORITY).build());
	}

	/** Right-click the held item into the air (looking straight up), for CREATE_MAP; one above standStill, which
	 * comes first in the tick and would win a tie. */
	static void useHeldItem(Object owner) {
		INPUTS.submit(InputRequest.builder().owner(owner)
			.input(Input.builder().rightClick(true).leftClick(false).hand(Hand.MAIN_HAND).clickTarget(ClickTarget.None.INSTANCE)
				.clickRequiresRotation(false).build())
			.yaw(BOT.getYaw()).pitch(-90f).priority(Walker.INPUT_PRIORITY + 1).build());
	}

	static ItemStack stack(int slot) {
		return Hotbar.stack(slot);
	}

	/** Empty maps ({@code minecraft:map}) in a slot. */
	static int emptyMaps(int slot) {
		ItemStack s = Hotbar.stack(slot);
		return Hotbar.empty(s) || s.getId() != ItemRegistry.MAP.id() ? 0 : s.getAmount();
	}

	/** Item id with namespace, or null for an empty slot. */
	static String itemId(ItemStack s) {
		if (Hotbar.empty(s)) return null;
		var data = ItemRegistry.REGISTRY.get(s.getId());
		if (data == null) return null;
		String n = data.name();
		return n.contains(":") ? n : "minecraft:" + n;
	}
}
