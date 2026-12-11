package plugin.kelvinlby.mapartist.module;

import com.github.rfresh2.EventConsumer;
import com.zenith.event.client.ClientBotTick;
import com.zenith.module.api.Module;

import java.util.List;

import static com.github.rfresh2.EventConsumer.of;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.CONFIG;

public class MapArtistModule extends Module {
    @Override
    public boolean enabledSetting() {
        return CONFIG.get().settings.enabled;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(ClientBotTick.class, this::handleBotTick)
        );
    }

    @Override
    public void onEnable() {
        info("MapArtist enabled");
    }

    @Override
    public void onDisable() {
        info("MapArtist disabled");
    }

    private void handleBotTick(ClientBotTick event) {
        // TODO: map art logic
    }
}
