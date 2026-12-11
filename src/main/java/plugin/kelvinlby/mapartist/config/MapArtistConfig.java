package plugin.kelvinlby.mapartist.config;

/**
 * Plugin configuration, serialized to JSON by {@link ConfigStore}.
 * <p>
 * All fields are public and mutable. Static inner classes become nested JSON objects.
 * Fields missing from the file keep the defaults declared here.
 */
public class MapArtistConfig {
    /** Whether the map art module is running. */
    public boolean enabled = false;

    public final Web web = new Web();

    public static class Web {
        /** Bind address. Keep on localhost unless the UI is protected some other way. */
        public String host = "127.0.0.1";
        public int port = 8686;
    }
}
