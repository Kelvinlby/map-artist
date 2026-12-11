package plugin.kelvinlby.mapartist.build.control;

import com.zenith.Proxy;
import com.zenith.event.client.ClientTickEvent;
import com.zenith.network.server.ServerSession;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.Map;
import java.util.WeakHashMap;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.EVENT_BUS;
import static com.zenith.Globals.EXECUTOR;
import static com.zenith.Globals.saveConfigAsync;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * No player may control the bot while a task runs (build-state-machine.md §6.1, invariant I3). While locked:
 * <ul>
 *   <li>every login becomes a spectator login, whatever it asked for (mixin on {@code SLoginFinishedOutgoingHandler});</li>
 *   <li>a spectator's {@code swap} to controller is cancelled with a chat line (mixin on {@code ServerSession.transferToControllingPlayer});</li>
 *   <li>{@code server.spectator.allowSpectator} is forced on (saved and restored here);</li>
 *   <li>a controller already connected at {@link #lock} is moved to spectator (or disconnected with a message if its client cannot be transferred).</li>
 * </ul>
 * State is static so the mixins can read it. Thread-safe.
 * <p>
 * {@link #enforce()} also runs on every {@code ClientTickEvent} while locked: the machine's own {@code ClientBotTick}
 * stops as soon as a player controls the bot, so it cannot be the only thing that notices one.
 * <p>
 * The allowSpectator value saved here lives in memory only. {@link ModuleGuard} also records it in
 * {@code TaskRecord.savedModules} and hands it back after a restart ({@link #restoreAllowSpectatorTo}).
 */
public final class ControlLock {
	private ControlLock() {}

	/** Chat line sent to a spectator whose swap is refused. */
	public static String lockedMessage() {
		String id = taskId;
		return "MapArtist task " + (id == null ? "?" : id) + " is running; control is locked";
	}

	/** Time a transfer to spectator may take before the controller is disconnected instead. */
	private static final long TRANSFER_TIMEOUT_MS = 5_000;
	private static final Object LISTENER = new Object();

	private static volatile boolean locked;
	private static volatile String taskId;
	/** allowSpectator as it was before the lock; null when unknown. Guarded by the class lock. */
	private static Boolean savedAllowSpectator;
	/** Controllers being moved to spectator, with when the move started. Guarded by itself. */
	private static final Map<ServerSession, Long> moving = new WeakHashMap<>();

	/** Turn the lock on for a task. Idempotent. Kicks the current controller to spectator. */
	public static void lock(String taskId) {
		synchronized (ControlLock.class) {
			ControlLock.taskId = taskId;
			if (!locked) {
				savedAllowSpectator = CONFIG.server.spectator.allowSpectator;
				if (!savedAllowSpectator) {
					// otherwise the spectator fallback of a login would disconnect the player instead
					CONFIG.server.spectator.allowSpectator = true;
					saveConfigAsync();
				}
				locked = true;
				EVENT_BUS.subscribe(LISTENER, of(ClientTickEvent.class, e -> enforce()));
				LOG.info("Control locked for task {}", taskId);
			}
		}
		enforce();
	}

	/** Turn the lock off and restore allowSpectator. Idempotent. */
	public static void unlock() {
		synchronized (ControlLock.class) {
			if (!locked) return;
			locked = false;
			EVENT_BUS.unsubscribe(LISTENER);
			if (savedAllowSpectator != null && CONFIG.server.spectator.allowSpectator != savedAllowSpectator) {
				CONFIG.server.spectator.allowSpectator = savedAllowSpectator;
				saveConfigAsync();
			}
			savedAllowSpectator = null;
			LOG.info("Control unlocked (task {})", taskId);
			taskId = null;
		}
		synchronized (moving) {
			moving.clear();
		}
	}

	public static boolean locked() {
		return locked;
	}

	/** The task holding the lock, or null. */
	public static String taskId() {
		return taskId;
	}

	/** True when no player is the controlling player (I3 holds). */
	public static boolean noController() {
		Proxy proxy = Proxy.getInstance();
		return proxy == null || proxy.getCurrentPlayer().get() == null;
	}

	/** Called every tick while locked: re-applies the lock if something slipped through (moves a controller to spectator). */
	public static void enforce() {
		if (!locked) return;
		if (!CONFIG.server.spectator.allowSpectator) {
			synchronized (ControlLock.class) {
				if (!locked) return;
				// someone switched it off while locked: remember their choice for the unlock, force it on again
				savedAllowSpectator = false;
				CONFIG.server.spectator.allowSpectator = true;
				saveConfigAsync();
			}
		}
		Proxy proxy = Proxy.getInstance();
		if (proxy == null) return;
		ServerSession controller = proxy.getCurrentPlayer().get();
		if (controller == null) return;
		long now = System.currentTimeMillis();
		Long since;
		synchronized (moving) {
			since = moving.get(controller);
			if (since == null) moving.put(controller, now);
		}
		if (since == null) {
			moveToSpectator(controller);
		} else if (now - since > TRANSFER_TIMEOUT_MS) {
			synchronized (moving) {
				moving.put(controller, now);
			}
			LOG.warn("Controller {} still in control {} ms after a transfer; disconnecting", controller.getName(), now - since);
			EXECUTOR.execute(() -> controller.disconnect(lockedMessage()));
		}
	}

	/** Moves a controller to spectator. Off the tick thread: {@code transfer} waits up to 1 s for the packet. */
	private static void moveToSpectator(ServerSession controller) {
		String name = controller.getName();
		if (!controller.canTransfer()) {
			// ZenithProxy's own swap refuses clients older than 1.20.6 (no transfer packet): disconnect them instead
			LOG.info("Disconnecting controller {}: client {} cannot be transferred to spectator", name, controller.getMCVersion());
			EXECUTOR.execute(() -> controller.disconnect(lockedMessage() + ". Your client is too old to be moved to spectator; reconnect to spectate."));
			return;
		}
		LOG.info("Moving controller {} to spectator", name);
		EXECUTOR.execute(() -> {
			try {
				controller.sendAsyncMessage(Component.text(lockedMessage() + "; moving you to spectator", NamedTextColor.RED));
				controller.transferToSpectator();
			} catch (Throwable t) {
				LOG.warn("Transfer of {} to spectator failed, disconnecting", name, t);
				controller.disconnect(lockedMessage());
			}
		});
	}

	/** allowSpectator as it was before {@link #lock}, or null when not locked. Used by {@link ModuleGuard} to persist it. */
	public static synchronized Boolean savedAllowSpectator() {
		return locked ? savedAllowSpectator : null;
	}

	/**
	 * Sets the value {@link #unlock} restores allowSpectator to (after a restart the in-memory save holds the forced
	 * {@code true}; ModuleGuard knows the real one). No-op when not locked.
	 */
	public static synchronized void restoreAllowSpectatorTo(boolean value) {
		if (locked) savedAllowSpectator = value;
	}
}
