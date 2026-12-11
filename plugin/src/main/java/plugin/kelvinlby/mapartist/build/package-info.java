/**
 * The map-art build: one bot, one task, following {@code doc/build-state-machine.md}.
 * <p>
 * Shared contract (this package, owned by no single part): {@link plugin.kelvinlby.mapartist.build.BuildTask} (input),
 * {@link plugin.kelvinlby.mapartist.build.BuildSettings}, {@link plugin.kelvinlby.mapartist.build.TaskRecord} (persisted
 * state), {@link plugin.kelvinlby.mapartist.build.Cell} (coordinates), {@link plugin.kelvinlby.mapartist.build.Activity}
 * (a multi-tick step), {@link plugin.kelvinlby.mapartist.build.BuildContext} (everything a step can use) and
 * {@link plugin.kelvinlby.mapartist.build.TaskRunner} (what the agent API sees).
 * <p>
 * Parts: {@code plan} (BuildPlanner, pure), {@code control} (ControlLock, ModuleGuard), {@code io} (containers, map,
 * world, tick clock, task.json), {@code edit} (EDIT / COLLECT / AUDIT of one load), {@code service} (needs and their
 * handlers, §6), {@code machine} (the state machine itself).
 * <p>
 * Threading: everything here runs on the client tick thread ({@code ClientBotTick}), except {@link TaskRunner} calls from
 * the agent API, which must be thread-safe.
 */
package plugin.kelvinlby.mapartist.build;
