package plugin.kelvinlby.mapartist.navigate;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zenith.mc.block.Block;
import com.zenith.mc.block.BlockRegistry;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Development harness for testing the walker against a local server: off unless the environment variable
 * {@code MAPARTIST_WALKLAB} or the file {@code plugins/map-artist/walklab.port} (in ZenithProxy's working directory)
 * holds a port, then a plain-text HTTP endpoint on 127.0.0.1 at that port.
 * <ul>
 *   <li>{@code GET /walk?x=&y=&z=[&mode=&mine=&place=&interact=&noFall=&timeout=]}: walks there, answers when done</li>
 *   <li>{@code GET /state}: the bot's position, ground, pose, held slot and the walker's status</li>
 *   <li>{@code GET /cancel}: stops a walk, or lets go of the block held after one</li>
 *   <li>{@code GET /wear}: a carried elytra shift-clicked onto the chest (for servers without {@code /item}, such as
 *       Folia); answers with what the chest slot then holds</li>
 *   <li>{@code GET /bounce?x=&z=[&timeout=]}: a walk to the column that starts with an elytra bounce (as the build's, but
 *       outside a task: needs a worn elytra and a flat runway); answers with the walk's result and the bounce's speeds</li>
 * </ul>
 * Not part of the agent protocol; never started in normal use.
 */
public final class WalkLab {
	private WalkLab() {
	}

	public static void startIfAsked(Walker walker) {
		String port = System.getenv("MAPARTIST_WALKLAB");
		java.nio.file.Path file = java.nio.file.Path.of("plugins", "map-artist", "walklab.port");
		if ((port == null || port.isBlank()) && java.nio.file.Files.isRegularFile(file)) {
			try {
				port = java.nio.file.Files.readString(file);
			} catch (IOException e) {
				LOG.error("Walk lab: cannot read {}", file, e);
			}
		}
		if (port == null || port.isBlank()) return;
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(port.trim())), 0);
			server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
			server.createContext("/walk", ex -> walk(ex, walker));
			server.createContext("/bounce", ex -> bounce(ex, walker));
			server.createContext("/wear", WalkLab::wear);
			server.createContext("/bouncetrace", ex -> send(ex, String.join("\n", Measured.TICKS)));
			server.createContext("/state", ex -> send(ex, state(walker)));
			server.createContext("/trace", ex -> send(ex, String.join("\n", walker.trace())));
			server.createContext("/cancel", ex -> {
				walker.cancel();
				send(ex, "cancelled");
			});
			server.start();
			LOG.warn("Walk lab listening on 127.0.0.1:{} (MAPARTIST_WALKLAB is set)", port.trim());
		} catch (Exception e) {
			LOG.error("Walk lab failed to start", e);
		}
	}

	private static void walk(HttpExchange ex, Walker walker) throws IOException {
		Map<String, String> q = query(ex);
		try {
			int x = Integer.parseInt(q.get("x")), z = Integer.parseInt(q.get("z"));
			Integer y = q.containsKey("y") ? Integer.valueOf(q.get("y")) : null;
			Walker.Options d = Walker.Options.DEFAULT;
			Set<Block> avoid = new HashSet<>();
			if (q.containsKey("avoid")) for (String n : q.get("avoid").split(",")) avoid.add(BlockRegistry.REGISTRY.get(n));
			Walker.Options o = new Walker.Options(
				q.containsKey("mode") ? Mode.valueOf(q.get("mode").toUpperCase(Locale.ROOT)) : d.mode(),
				bool(q, "mine", d.mine()), bool(q, "place", d.place()), bool(q, "interact", d.interact()), bool(q, "inventory", d.inventory()),
				d.scaffold(), avoid, bool(q, "noFall", d.noFall()), d.stuckMillis(), bool(q, "hold", d.hold()));
			long timeout = q.containsKey("timeout") ? Long.parseLong(q.get("timeout")) : 120;
			long start = System.currentTimeMillis();
			var future = walker.walkTo(x, y, z, o);
			Walker.Result r;
			try {
				r = future.get(timeout, TimeUnit.SECONDS);
			} catch (java.util.concurrent.TimeoutException te) {
				walker.cancel();
				r = new Walker.Result(Walker.Outcome.FAILED, "lab timeout, last status: " + walker.status());
			}
			send(ex, String.format(Locale.ROOT, "%s %s in %.1fs | %s", r.outcome(), r.message(), (System.currentTimeMillis() - start) / 1000.0, state(walker)));
		} catch (Exception e) {
			send(ex, "error: " + e);
		}
	}

	/** The bounce of the last /bounce walk, measured from the bot's position every tick. */
	private static final class Measured implements Walker.Leg {
		private final plugin.kelvinlby.mapartist.navigate.bounce.BounceLeg leg;
		private double lastX = Double.NaN, lastZ, distance, max;
		private int ticks, glideTicks;
		private boolean parked;
		private final java.util.ArrayDeque<Double> window = new java.util.ArrayDeque<>();
		private double windowSum, bestWindow;
		volatile String report = "no bounce";
		/** The last 80 ticks: ground, gliding, sprint, pose, vertical and horizontal speed. */
		static final java.util.concurrent.ConcurrentLinkedDeque<String> TICKS = new java.util.concurrent.ConcurrentLinkedDeque<>();

		Measured(double gx, double gz, int floorY) {
			leg = new plugin.kelvinlby.mapartist.navigate.bounce.BounceLeg(this, Walker.INPUT_PRIORITY + 1, gx, gz, floorY);
		}

		@Override
		public boolean tick() {
			double x = BOT.getX(), z = BOT.getZ();
			if (!Double.isNaN(lastX) && !parked) {
				double d = Math.hypot(x - lastX, z - lastZ);
				ticks++;
				distance += d;
				max = Math.max(max, d);
				if (BOT.isFallFlying()) glideTicks++;
				window.addLast(d);
				windowSum += d;
				if (window.size() > 40) windowSum -= window.removeFirst();
				if (window.size() == 40) bestWindow = Math.max(bestWindow, windowSum / 40);
			}
			lastX = x;
			lastZ = z;
			TICKS.addLast(String.format(Locale.ROOT, "%d ground %s glide %s sprint %s pose %s y %.3f vy %.3f h %.3f",
				ticks, BOT.isOnGround(), BOT.isFallFlying(), BOT.isSprinting(), BOT.getPose(), BOT.getY(), BOT.getVelocity().getY(),
				Math.hypot(BOT.getVelocity().getX(), BOT.getVelocity().getZ())));
			while (TICKS.size() > 80) TICKS.removeFirst();
			boolean over = leg.tick();
			if (leg.status().startsWith("parking")) parked = true;
			report = String.format(Locale.ROOT,
				"bounce %d ticks %.1f m, avg %.1f b/s (%.0f km/h), best 2 s %.1f b/s (%.0f km/h), max tick %.2f b/t, gliding %d%% | %s",
				ticks, distance, ticks == 0 ? 0 : distance / ticks * 20, ticks == 0 ? 0 : distance / ticks * 72, bestWindow * 20, bestWindow * 72,
				max, ticks == 0 ? 0 : glideTicks * 100 / ticks, leg.status());
			return over;
		}

		@Override public void abort() {}

		@Override public String status() { return leg.status(); }
	}

	private static void bounce(HttpExchange ex, Walker walker) throws IOException {
		Map<String, String> q = query(ex);
		try {
			int x = Integer.parseInt(q.get("x")), z = Integer.parseInt(q.get("z"));
			long timeout = q.containsKey("timeout") ? Long.parseLong(q.get("timeout")) : 120;
			int floorY = (int) Math.floor(BOT.getY() + 1.0E-5);
			Measured[] m = new Measured[1];
			walker.flight((goal, options) -> m[0] = new Measured(goal.x() + 0.5, goal.z() + 0.5, floorY));
			long start = System.currentTimeMillis();
			var future = walker.walkTo(x, null, z, Walker.Options.WALK_ONLY);
			walker.flight(null);
			Walker.Result r;
			try {
				r = future.get(timeout, TimeUnit.SECONDS);
			} catch (java.util.concurrent.TimeoutException te) {
				walker.cancel();
				r = new Walker.Result(Walker.Outcome.FAILED, "lab timeout, last status: " + walker.status());
			}
			send(ex, String.format(Locale.ROOT, "%s in %.1fs | %s | %s", r.outcome(), (System.currentTimeMillis() - start) / 1000.0,
				m[0] == null ? "no bounce" : m[0].report, state(walker)));
		} catch (Exception e) {
			walker.flight(null);
			send(ex, "error: " + e);
		}
	}

	private static void wear(HttpExchange ex) throws IOException {
		var inv = CACHE.getPlayerCache().getPlayerInventory();
		int slot = -1;
		for (int i = 9; i <= 44 && i < inv.size(); i++) {
			var s = inv.get(i);
			var data = s == null || s.getAmount() <= 0 ? null : com.zenith.mc.item.ItemRegistry.REGISTRY.get(s.getId());
			if (data != null && data.name().equals("elytra")) slot = i;
		}
		if (slot >= 0 && (inv.get(6) == null || inv.get(6).getAmount() <= 0)) {
			com.zenith.Globals.INVENTORY.submit(com.zenith.feature.inventory.InventoryActionRequest.builder().owner(WalkLab.class)
				.priority(Walker.INVENTORY_PRIORITY).actions(new com.zenith.feature.inventory.actions.ShiftClick(slot,
					org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction.LEFT_CLICK)).build());
			try {
				Thread.sleep(1000);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
		}
		var chest = CACHE.getPlayerCache().getPlayerInventory().get(6);
		var data = chest == null || chest.getAmount() <= 0 ? null : com.zenith.mc.item.ItemRegistry.REGISTRY.get(chest.getId());
		send(ex, "chest " + (data == null ? "empty" : data.name()) + (slot < 0 ? " (no elytra carried)" : ""));
	}

	private static String state(Walker walker) {
		return String.format(Locale.ROOT, "pos %.3f %.3f %.3f ground %s pose %s sprint %s held %d hp %.1f walking %s holding %s status %s",
			BOT.getX(), BOT.getY(), BOT.getZ(), BOT.isOnGround(), BOT.getPose(), BOT.isSprinting(),
			CACHE.getPlayerCache().getHeldItemSlot(), CACHE.getPlayerCache().getThePlayer().getHealth(), walker.active(), walker.holding(), walker.status());
	}

	private static boolean bool(Map<String, String> q, String key, boolean fallback) {
		return q.containsKey(key) ? Boolean.parseBoolean(q.get(key)) : fallback;
	}

	private static Map<String, String> query(HttpExchange ex) {
		Map<String, String> out = new HashMap<>();
		String raw = ex.getRequestURI().getRawQuery();
		if (raw == null) return out;
		for (String part : raw.split("&")) {
			int i = part.indexOf('=');
			if (i > 0) out.put(part.substring(0, i), URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8));
		}
		return out;
	}

	private static void send(HttpExchange ex, String body) throws IOException {
		byte[] bytes = (body + "\n").getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
		ex.sendResponseHeaders(200, bytes.length);
		try (var out = ex.getResponseBody()) {
			out.write(bytes);
		}
	}
}
