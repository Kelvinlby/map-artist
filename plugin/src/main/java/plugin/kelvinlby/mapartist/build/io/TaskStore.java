package plugin.kelvinlby.mapartist.build.io;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import plugin.kelvinlby.mapartist.build.TaskRecord;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Owns {@code plugins/map-artist/task.json}: atomic writes (temp file, fsync, ATOMIC_MOVE), like ConfigStore. Thread-safe.
 * <p>
 * Gson (ZenithProxy's 2.14) serializes records such as {@code BlockPos} and {@code TaskRecord.ItemCount} natively.
 * A failed save is logged and retried by the next {@link #saveIfDue}; {@link #save} rethrows it as
 * {@link UncheckedIOException}.
 */
public final class TaskStore {
	public static final Path FILE = Path.of("plugins", "map-artist", "task.json");
	/** Least time between two {@link #saveIfDue} writes. */
	public static final long SAVE_INTERVAL_MS = 5_000;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create(); // no serializeNulls: a null JsonObject field (savedModules) does not read back

	private final Path file;
	private long lastSaveMs;

	public TaskStore(Path file) {
		this.file = file.toAbsolutePath();
	}

	public Path file() {
		return file;
	}

	/** The stored record, or null when there is none. A corrupt file is renamed aside ({@code task.json.bad-<time>}) and null returned. */
	public synchronized TaskRecord load() {
		if (Files.notExists(file)) return null;
		String json;
		try {
			json = Files.readString(file, StandardCharsets.UTF_8);
		} catch (IOException e) {
			LOG.error("Could not read {}", file, e);
			return null;
		}
		try {
			TaskRecord record = GSON.fromJson(json, TaskRecord.class);
			if (record == null || record.task == null) throw new IllegalStateException("no task in the record");
			if (record.state == null) record.state = TaskRecord.State.VALIDATE;
			if (record.counters == null) record.counters = new TaskRecord.Counters();
			if (record.verifiedTrips == null) record.verifiedTrips = new java.util.ArrayList<>();
			if (record.defects == null) record.defects = new java.util.ArrayList<>();
			if (record.originalItems == null) record.originalItems = new java.util.ArrayList<>();
			return record;
		} catch (RuntimeException e) {
			Path aside = file.resolveSibling(file.getFileName() + ".bad-" + System.currentTimeMillis());
			LOG.error("Corrupt {} ({}); moving it to {}", file, e.toString(), aside);
			try {
				Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
			} catch (IOException io) {
				LOG.error("Could not move the corrupt task file aside", io);
			}
			return null;
		}
	}

	/** Writes the record now. Throws UncheckedIOException when the write fails. */
	public synchronized void save(TaskRecord record) {
		try {
			write(GSON.toJson(record));
			lastSaveMs = System.currentTimeMillis();
		} catch (IOException e) {
			throw new UncheckedIOException("could not save " + file, e);
		}
	}

	/** Save at most every 5 s unless forced; call every tick. Never throws (a failure is logged and retried). */
	public synchronized void saveIfDue(TaskRecord record) {
		long now = System.currentTimeMillis();
		if (now - lastSaveMs < SAVE_INTERVAL_MS) return;
		try {
			save(record);
		} catch (RuntimeException e) {
			lastSaveMs = now; // retry in 5 s rather than every tick
			LOG.error("Could not save the task record", e);
		}
	}

	public synchronized void delete() {
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			LOG.error("Could not delete {}", file, e);
		}
	}

	/** The JSON the store writes for a record (for logs and tests). */
	public static String toJson(TaskRecord record) {
		return GSON.toJson(record);
	}

	public static TaskRecord fromJson(String json) {
		return GSON.fromJson(json, TaskRecord.class);
	}

	private void write(String json) throws IOException {
		Files.createDirectories(file.getParent());
		Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
		try {
			try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				var buf = StandardCharsets.UTF_8.encode(json);
				while (buf.hasRemaining()) ch.write(buf);
				ch.force(true);
			}
			try {
				Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
	}
}
