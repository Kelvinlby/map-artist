package plugin.kelvinlby.mapartist.build;

/**
 * A step that takes many ticks (walk to a chest and withdraw, edit a load, eat, mend...). The machine calls
 * {@link #tick()} once per {@code ClientBotTick} until it returns DONE or FAILED. Never blocks.
 */
public interface Activity {
	enum Status { RUNNING, DONE, FAILED }

	Status tick();

	/** Why it failed, for logs and the PAUSED/FAILED reason. Null unless {@link #tick()} returned FAILED. */
	default String failure() { return null; }

	/**
	 * When FAILED: the supply that ran out (item id), if that was the cause, so the machine can pause with
	 * {@code supply: <item>}. Null otherwise.
	 */
	default String missingItem() { return null; }

	/**
	 * Stop now and leave a safe state: walker cancelled or released, containers closed, map not selected, lever off if
	 * in reach (else {@link TaskRecord#leverOn} stays set). Idempotent.
	 */
	void abort();

	/** True between atomic steps (between column edits, not mid-click or with a container open), where a need may interrupt. */
	default boolean atSafePoint() { return true; }
}
