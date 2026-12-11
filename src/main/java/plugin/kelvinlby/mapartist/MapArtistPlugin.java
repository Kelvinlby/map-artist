package plugin.kelvinlby.mapartist;

import com.zenith.plugin.api.Plugin;
import com.zenith.plugin.api.PluginAPI;
import com.zenith.plugin.api.ZenithProxyPlugin;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;
import plugin.kelvinlby.mapartist.command.MapArtistCommand;
import plugin.kelvinlby.mapartist.module.MapArtistModule;

@Plugin(
    id = BuildConstants.PLUGIN_ID,
    version = BuildConstants.VERSION,
    description = "Map Artist plugin for ZenithProxy",
    url = "https://github.com/Kelvinlby/map-artist",
    authors = {"kelvinlby"},
    mcVersions = {BuildConstants.MC_VERSION}, // to indicate any MC version: @Plugin(mcVersions = "*")
    mixins = {BuildConstants.MAVEN_GROUP + ".mixin.**"}
)
public class MapArtistPlugin implements ZenithProxyPlugin {
    public static MapArtistConfig PLUGIN_CONFIG;
    public static ComponentLogger LOG;

    @Override
    public void onLoad(PluginAPI pluginAPI) {
        LOG = pluginAPI.getLogger();
        LOG.info("MapArtist loading...");
        // initialize configs before modules or commands might need to read them
        PLUGIN_CONFIG = pluginAPI.registerConfig(BuildConstants.PLUGIN_ID, MapArtistConfig.class);
        pluginAPI.registerModule(new MapArtistModule());
        pluginAPI.registerCommand(new MapArtistCommand());
        LOG.info("MapArtist loaded!");
    }
}
