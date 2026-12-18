package plugin.kelvinlby.mapartist.config;

/**
 * Plugin configuration, serialized to JSON by {@link ConfigStore}.
 * <p>
 * All fields are public and mutable. Static inner classes become nested JSON objects.
 * Fields missing from the file keep the defaults declared here.
 * <p>
 * Two kinds of settings live here:
 * <ul>
 *   <li>{@link #api}, {@link #agentId} and {@link #platform}: local to this machine. Only editable in the file; never
 *   read or changed over the API.</li>
 *   <li>{@link #settings}: what the website may read and replace through {@code /v2/settings}.</li>
 * </ul>
 */
public class MapArtistConfig {
    /** Stable id of this agent, generated on first launch. The website uses it to recognise the agent at any address. */
    public String agentId = "";

    public final Api api = new Api();

    /** This agent's map-art platform (doc/platform.md). Local: never sent over the API, so coordinates stay on this machine. */
    public Platform platform = new Platform();
    /** How this agent breaks and places blocks (the server's rules and anticheat decide what works). Only edited in the file. */
    public Engine engine = new Engine();

    public Settings settings = new Settings();

    /**
     * Local: UUIDs ZenithProxy's whitelist auto-added when an account was swapped in ({@code account.AccountSwap}). They
     * are removed from the whitelist when that account is swapped out, so it cannot connect and control the next one.
     */
    public java.util.List<String> autoWhitelisted = new java.util.ArrayList<>();

    /**
     * The fixed site every task of this agent is built on: the map cell, its floor, and the station yard derived from them
     * (doc/platform.md §2, {@code build.Yard}). Only edited in the file, with ZenithProxy stopped.
     */
    public static class Platform {
        /** False until the fields below describe a built platform; the agent refuses tasks while false. */
        public boolean configured = false;
        /** Map cell: the map covers X [128a-64, 128a+63], Z [128b-64, 128b+63]. */
        public int a = 0;
        public int b = 0;
        /** Y of the floor block (the ground, or a platform of any block); stations stand on {@code groundY + 1}. */
        public int groundY = -61;
        /** Airplace every block on an untouched floor (the server must allow placing against air): four levels above it. */
        public boolean airplace = false;
        /** The xp bath of doc/platform.md §3 is built (feet block {@code (128a-3, groundY+1, 128b+76)}). */
        public boolean xpBath = false;
        /**
         * The xp bath runs while its lever is off (an inverted machine). False: it runs while the lever is on (powered),
         * as the bath of doc/platform.md §3 does.
         */
        public boolean xpLeverInverted = false;
        /** Filler item for supports and references; it sits in one of the restock chests, like every block. */
        public String filler = "minecraft:resin_block";
        /**
         * The restock chests, each {@code [x, y, z]}: the agent reads them all when a task starts (and after a supply
         * pause) and takes each color, the filler, maps and glass panes from whichever chest holds them. Empty: the
         * chest grid of doc/platform.md §2 ({@code Yard.GRID_CHESTS} spots, those without a chest skipped).
         */
        public java.util.List<int[]> restockChests = new java.util.ArrayList<>();
        /**
         * Stations built off the standard spots of doc/platform.md §2, each {@code [x, y, z]}; a missing (null) one stands at
         * its standard spot. For the xp bath this is the feet block, its lever in that block or the one above.
         */
        public Stations stations = new Stations();
    }

    /** Station positions that override the standard layout ({@code build.Yard}); null: the standard spot. */
    public static class Stations {
        public int[] dumpChest;
        public int[] foodChest;
        public int[] productChest;
        public int[] cartographyTable;
        public int[] anvil;
        public int[] xpBath;
        public int[] spawnPoint;
    }

    /**
     * The block engines ({@code interact.BreakEngine}, {@code interact.PlaceEngine}): bound to the agent and its server, the
     * same for every task. Only edited in the file, with ZenithProxy stopped. Air placing is {@link Platform#airplace}.
     */
    public static class Engine {
        /**
         * Breaking needs the look on each block. True: one block per tick ({@link #multiBreak} is treated as 1). False:
         * extra blocks go out as dig packets without turning to them.
         */
        public boolean rotationBreak = false;
        /** Blocks broken in one tick when the held tool (efficiency, haste, a beacon) breaks them instantly. At least 1. */
        public int multiBreak = 100;
        /**
         * Placing needs the look on each block. True: one manual placement at a time, turned to it ({@link #multiPlace} is
         * treated as 1). False: litematica-printer style, several placements a tick from the hotbar without turning.
         */
        public boolean rotationPlace = true;
        /** Placements per tick (and per 310 ms window) when {@link #rotationPlace} is false; the printer's default 9. */
        public int multiPlace = 9;
        /**
         * Long walks over a straight run of flat, clear floor start with an elytra sprint-jump bounce (no rockets) when
         * the kit has an elytra with durability for the trip; off: always walk.
         */
        public boolean elytraBounce = true;
    }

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
