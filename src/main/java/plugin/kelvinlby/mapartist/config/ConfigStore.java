package plugin.kelvinlby.mapartist.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Owns the plugin's config file.
 * <p>
 * Reads load the whole file in one go; writes go to a temp file in the same directory,
 * are fsynced, then atomically moved over the real file, so readers never see a partial file.
 * <p>
 * The file is loaded at launch, saved at shutdown, and saved immediately after every change
 * made through {@link #update} or {@link #replace} (i.e. every web UI edit).
 */
public final class ConfigStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path file;
    private volatile MapArtistConfig config = new MapArtistConfig();
    /** False until the file has been read or written once, so a failed load is never overwritten by defaults on shutdown. */
    private volatile boolean synced = false;

    public ConfigStore(Path file) {
        this.file = file.toAbsolutePath();
    }

    public boolean isSynced() {
        return synced;
    }

    public Path file() {
        return file;
    }

    /** Current config. Treat as read-only: change it through {@link #update} or {@link #replace}. */
    public MapArtistConfig get() {
        return config;
    }

    /** Loads the file, creating it with defaults if it does not exist. */
    public synchronized void load() throws IOException {
        if (Files.notExists(file)) {
            config = new MapArtistConfig();
            save();
            LOG.info("Created default config at {}", file);
            return;
        }
        config = parse(Files.readString(file, StandardCharsets.UTF_8));
        // rewrite so newly added fields appear in the file
        save();
    }

    /** Applies a mutation to the live config and saves it. */
    public synchronized void update(Consumer<MapArtistConfig> mutation) throws IOException {
        mutation.accept(config);
        save();
    }

    /** Replaces the whole config from JSON and saves it. Throws {@link JsonParseException} on bad input. */
    public synchronized void replace(String json) throws IOException {
        config = parse(json);
        save();
    }

    public String toJson() {
        return GSON.toJson(config);
    }

    public synchronized void save() throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(StandardCharsets.UTF_8.encode(toJson()));
                ch.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            synced = true;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static MapArtistConfig parse(String json) {
        MapArtistConfig parsed = GSON.fromJson(json, MapArtistConfig.class);
        if (parsed == null) throw new JsonParseException("Config is empty");
        return parsed;
    }
}
