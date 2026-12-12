package plugin.kelvinlby.mapartist;

import com.zenith.plugin.api.Plugin;
import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.machine.BuildMachine;
import plugin.kelvinlby.mapartist.navigate.WalkLab;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.config.ConfigStore;
import plugin.kelvinlby.mapartist.module.MapArtistModule;
import plugin.kelvinlby.mapartist.api.AgentApiServer;

import java.nio.file.Path;

@Plugin(
    id = BuildConstants.PLUGIN_ID,
    version = BuildConstants.VERSION,
    description = "mapart automation plugin for zenith proxy",
    url = "https://github.com/Kelvinlby/map-artist",
    authors = {"kelvinlby"},
    mcVersions = {BuildConstants.MC_VERSION},
    mixins = {BuildConstants.MAVEN_GROUP + ".mixin.**"}
)
public class MapArtistPlugin implements ZenithProxyPlugin {
    /** Config file, relative to ZenithProxy's working directory. */
    public static final Path CONFIG_FILE = Path.of("plugins", BuildConstants.PLUGIN_ID, "config.json");

    public static ComponentLogger LOG;
    public static ConfigStore CONFIG;
    public static AgentApiServer API;
    /** The walking navigator: walks the bot to a block, mining, bridging and opening doors on the way. */
    public static Walker WALKER;
    /** The build machine (one map-art task at a time); null until created at load. The agent API reads it. */
    public static plugin.kelvinlby.mapartist.build.TaskRunner TASKS;
    /** The same machine as {@link #TASKS}, for the module (ticks, enabled state); null if it could not be created. */
    public static BuildMachine MACHINE;
    /** Account swap (ZenithProxy's own device-code login); null if it could not be created. */
    public static plugin.kelvinlby.mapartist.account.AccountSwap ACCOUNTS;

    @Override
    public void onLoad(PluginAPI pluginAPI) {
        LOG = pluginAPI.getLogger();
        LOG.info("MapArtist loading...");

        // config must be loaded before the module or API server read it
        CONFIG = new ConfigStore(CONFIG_FILE);
        try {
            CONFIG.load();
        } catch (Exception e) {
            LOG.error("Failed to load config from {}, using defaults (file left untouched)", CONFIG.file(), e);
        }

        WALKER = new Walker();
        try {
            MapView.init();
        } catch (Exception e) {
            LOG.error("Failed to start the map data view", e);
        }
        // the machine before the module: registering the module may enable it at once, which resumes a stored task
        try {
            MACHINE = new BuildMachine();
            TASKS = MACHINE;
            MACHINE.loadStored();
        } catch (Exception e) {
            LOG.error("Failed to create the build machine; tasks are unavailable", e);
        }
        try {
            ACCOUNTS = new plugin.kelvinlby.mapartist.account.AccountSwap();
        } catch (Exception e) {
            LOG.error("Failed to set up account swapping", e);
        }
        pluginAPI.registerModule(new MapArtistModule());
        WalkLab.startIfAsked(WALKER);

        API = new AgentApiServer(CONFIG);
        try {
            API.start();
        } catch (Exception e) {
            LOG.error("Failed to start agent API on {}:{}", CONFIG.get().api.host, CONFIG.get().api.port, e);
        }

        // ZenithProxy's stop ends in System.exit, so a shutdown hook covers proxy stop as well as SIGTERM
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("map-artist-shutdown").unstarted(MapArtistPlugin::shutdown));

        LOG.info("MapArtist loaded!");
    }

    private static void shutdown() {
        API.stop();
        if (MACHINE != null) MACHINE.shutdown();
        WALKER.shutdown();
        if (!CONFIG.isSynced()) return; // load failed and nothing was edited: keep the user's file as is
        try {
            CONFIG.save();
        } catch (Exception e) {
            LOG.error("Failed to save config on shutdown", e);
        }
    }
}
