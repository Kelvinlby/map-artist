package plugin.kelvinlby.mapartist.build.io;

import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.network.codec.PacketCodecRegistries;
import com.zenith.network.codec.PacketHandlerCodec;
import com.zenith.network.codec.PacketHandlerStateCodec;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.level.map.MapData;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetContentPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundMapItemDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundSetTimePacket;

import java.util.BitSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongConsumer;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.EVENT_BUS;

/**
 * The inbound packets the io part listens to, through one client packet codec registered once (the way ZenithProxy's
 * modules do, on {@link PacketCodecRegistries#CLIENT_REGISTRY}). Handlers run on the network thread and only record.
 * <ul>
 *   <li>{@code ClientboundSetTimePacket}: game time samples for {@link TickClock};</li>
 *   <li>{@code ClientboundMapItemDataPacket}: which pixels of each map id have arrived since joining ({@link MapView#complete});</li>
 *   <li>{@code ClientboundContainerSetContentPacket}: that a container's contents arrived (containers wait for it after opening).</li>
 * </ul>
 */
final class IoPackets {
	private IoPackets() {}

	private static volatile boolean registered;
	/** Wall time (ms) of registration: maps already cached before it may have been received whole unseen. */
	static volatile long registeredAtMs;
	private static final Object OWNER = new Object();

	/** Map id -> pixels received since the last join. */
	private static final Map<Integer, BitSet> COVERAGE = new ConcurrentHashMap<>();
	/** Game time listeners (TickClocks), called with the packet's game time. */
	static final CopyOnWriteArrayList<LongConsumer> TIME = new CopyOnWriteArrayList<>();
	/** Disconnect listeners. */
	static final CopyOnWriteArrayList<Runnable> DISCONNECT = new CopyOnWriteArrayList<>();
	/** Container id of the last full contents packet, and a counter bumped on each. */
	static volatile int lastContentsContainer = -1;
	static volatile long contentsSerial;

	/** Registers the codec and the disconnect listener once. Safe to call from anywhere, any number of times. */
	static void ensure() {
		if (registered) return;
		synchronized (IoPackets.class) {
			if (registered) return;
			PacketHandlerCodec codec = PacketHandlerCodec.clientBuilder()
				.setId("map-artist-io")
				.setPriority(-10)
				.state(ProtocolState.GAME, PacketHandlerStateCodec.clientBuilder()
					.inbound(ClientboundSetTimePacket.class, (p, s) -> {
						long t = p.getGameTime();
						for (LongConsumer c : TIME) c.accept(t);
						return p;
					})
					.inbound(ClientboundMapItemDataPacket.class, (p, s) -> {
						cover(p.getMapId(), p.getData());
						return p;
					})
					.inbound(ClientboundContainerSetContentPacket.class, (p, s) -> {
						lastContentsContainer = p.getContainerId();
						contentsSerial++;
						return p;
					})
					.build())
				.build();
			PacketCodecRegistries.CLIENT_REGISTRY.register(codec);
			EVENT_BUS.subscribe(OWNER, of(ClientDisconnectEvent.class, e -> {
				COVERAGE.clear();
				lastContentsContainer = -1;
				for (Runnable r : DISCONNECT) r.run();
			}));
			registeredAtMs = System.currentTimeMillis();
			registered = true;
		}
	}

	private static void cover(int mapId, MapData data) {
		if (data == null) return;
		BitSet bits = COVERAGE.computeIfAbsent(mapId, k -> new BitSet(128 * 128));
		synchronized (bits) {
			for (int dx = 0; dx < data.getColumns(); dx++) {
				int x = data.getX() + dx;
				if (x < 0 || x >= 128) continue;
				for (int dy = 0; dy < data.getRows(); dy++) {
					int y = data.getY() + dy;
					if (y >= 0 && y < 128) bits.set(x + 128 * y);
				}
			}
		}
	}

	/** Pixels of the map received since joining, or -1 when no packet for it was seen. */
	static int covered(int mapId) {
		BitSet bits = COVERAGE.get(mapId);
		if (bits == null) return -1;
		synchronized (bits) {
			return bits.cardinality();
		}
	}
}
