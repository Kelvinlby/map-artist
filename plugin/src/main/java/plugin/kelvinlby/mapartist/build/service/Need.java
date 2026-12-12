package plugin.kelvinlby.mapartist.build.service;

/** A service need (build-state-machine.md §6.2). */
public record Need(Kind kind, Priority priority, String detail) {
	/** 0 EMERGENCY interrupts anything (HOLD too); 1 DUE_NOW at the next safe point; 2 DUE_AT_DEPOT at SERVICE_STOP. */
	public enum Priority { EMERGENCY, DUE_NOW, DUE_AT_DEPOT }

	public enum Kind {
		HUNGRY, VERY_HUNGRY, FOOD_LOW, TOOL_LOW, TOOL_CRITICAL, TOOL_MISSING, LEVER_ON, TOTEM_MISSING, LOW_HEALTH,
		MOB_ATTACK, PLAYER_ATTACK, STRANGER, DEATH, MAP_MOVED, MAP_SELECTED, SERVER_RESTARTING, INVENTORY_FULL,
		/** The kit's elytra missing, to mend, or worn out (only with engine.elytraBounce). */
		ELYTRA
	}

	/** Needs that need no walking (may run between holds, §6). */
	public boolean inPlace() { return kind == Kind.HUNGRY || kind == Kind.VERY_HUNGRY || kind == Kind.MAP_MOVED || kind == Kind.MAP_SELECTED; }
}
