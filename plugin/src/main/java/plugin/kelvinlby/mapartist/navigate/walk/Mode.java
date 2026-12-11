package plugin.kelvinlby.mapartist.navigate.walk;

/** How much speed a walk trades for its sprint and jumps. */
public enum Mode {
	/** Fastest: sprints, and sprint-jumps along straight level runs where the jump lands on the way. */
	PERFORMANCE,
	/** Sprints; jumps priced a little dearer. */
	BALANCED,
	/** Never sprints; jumps and parkour priced high. */
	EFFICIENCY
}
