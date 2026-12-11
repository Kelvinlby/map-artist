package plugin.kelvinlby.mapartist.build.control;

/**
 * No player may control the bot while a task runs (build-state-machine.md §6.1, invariant I3). While locked:
 * <ul>
 *   <li>every login becomes a spectator login, whatever it asked for (mixin on {@code SLoginFinishedOutgoingHandler});</li>
 *   <li>a spectator's {@code swap} to controller is cancelled with a chat line (mixin on {@code ServerSession.transferToControllingPlayer});</li>
 *   <li>{@code server.spectator.allowSpectator} is forced on (saved and restored here);</li>
 *   <li>a controller already connected at {@link #lock} is moved to spectator (or disconnected with a message if its client cannot be transferred).</li>
 * </ul>
 * State is static so the mixins can read it. Thread-safe.
 */
public final class ControlLock {
	private ControlLock() {}

	/** Turn the lock on for a task. Idempotent. Kicks the current controller to spectator. */
	public static void lock(String taskId) { throw new UnsupportedOperationException("TODO control"); }

	/** Turn the lock off and restore allowSpectator. Idempotent. */
	public static void unlock() { throw new UnsupportedOperationException("TODO control"); }

	public static boolean locked() { throw new UnsupportedOperationException("TODO control"); }

	/** True when no player is the controlling player (I3 holds). */
	public static boolean noController() { throw new UnsupportedOperationException("TODO control"); }

	/** Called every tick while locked: re-applies the lock if something slipped through (moves a controller to spectator). */
	public static void enforce() { throw new UnsupportedOperationException("TODO control"); }
}
