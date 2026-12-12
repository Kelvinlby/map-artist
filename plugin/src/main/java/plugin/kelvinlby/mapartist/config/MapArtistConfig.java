package plugin.kelvinlby.mapartist.config;

/**
 * Plugin configuration, serialized to JSON by {@link ConfigStore}.
 * <p>
 * All fields are public and mutable. Static inner classes become nested JSON objects.
 * Fields missing from the file keep the defaults declared here.
 * <p>
 * Two kinds of settings live here:
 * <ul>
 *   <li>{@link #api} and {@link #agentId}: local to this machine. Only editable in the file; never changed over the API.</li>
 *   <li>{@link #settings}: what the website may read and replace through {@code /v1/settings}.</li>
 * </ul>
 */
public class MapArtistConfig {
    /** Stable id of this agent, generated on first launch. The website uses it to recognise the agent at any address. */
    public String agentId = "";

    public final Api api = new Api();

    public Settings settings = new Settings();

    public static class Api {
        /** Bind address. Keep on localhost unless the website runs on another machine and the port is protected (firewall, VPN, tunnel). */
        public String host = "127.0.0.1";
        public int port = 8686;
        /** Bearer token the website must send. Generated on first launch; paste it into the website when adding this agent. */
        public String token = "";
    }

    /** Settings the website controls. */
    public static class Settings {
        /** Whether the map art module is running. */
        public boolean enabled = false;
        /**
         * Seconds a dropped item lies on the ground before the server removes it (a server setting; 300 in vanilla, often
         * shorter on busy servers). Every mined block is collected well within it. 10..3600.
         */
        public int dropDespawnSeconds = 180;
    }
}
