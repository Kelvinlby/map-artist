package plugin.kelvinlby.mapartist.build.io;

import plugin.kelvinlby.mapartist.build.TaskRecord;

import java.nio.file.Path;

/** Owns {@code plugins/map-artist/task.json}: atomic writes (temp file, fsync, ATOMIC_MOVE), like ConfigStore. Thread-safe. */
public final class TaskStore {
	public static final Path FILE = Path.of("plugins", "map-artist", "task.json");

	public TaskStore(Path file) { throw new UnsupportedOperationException("TODO io"); }

	/** The stored record, or null when there is none. A corrupt file is renamed aside ({@code task.json.bad-<time>}) and null returned. */
	public TaskRecord load() { throw new UnsupportedOperationException("TODO io"); }

	public void save(TaskRecord record) { throw new UnsupportedOperationException("TODO io"); }

	/** Save at most every 5 s unless forced; call every tick. */
	public void saveIfDue(TaskRecord record) { throw new UnsupportedOperationException("TODO io"); }

	public void delete() { throw new UnsupportedOperationException("TODO io"); }
}
