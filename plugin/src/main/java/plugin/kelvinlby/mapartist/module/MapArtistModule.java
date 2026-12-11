package plugin.kelvinlby.mapartist.module;

import com.github.rfresh2.EventConsumer;
import com.zenith.event.client.ClientBotTick;
import com.zenith.module.api.Module;
import plugin.kelvinlby.mapartist.build.machine.BuildMachine;

import java.util.List;

import static com.github.rfresh2.EventConsumer.of;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.CONFIG;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.MACHINE;

/**
 * Drives the build machine. {@code settings.enabled} is the task's run switch: while the module is enabled the
 * machine ticks on every ClientBotTick; disabling it pauses a running task (PAUSED manual: map deselected, walk
 * stopped, AntiAFK allowed) and enabling it resumes the task from the map bytes. See {@link BuildMachine}.
 */
public class MapArtistModule extends Module {
    /**
     * After the walker (0), so the machine's stand-still input loses to a walk submitted this tick, and before
     * ZenithProxy's input manager (-10000) reads the tick's requests.
     */
    private static final int TICK_PRIORITY = -100;

    @Override
    public boolean enabledSetting() {
        return CONFIG.get().settings.enabled;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(ClientBotTick.class, TICK_PRIORITY, this::handleBotTick)
        );
    }

    @Override
    public void onEnable() {
        info("MapArtist enabled");
        if (MACHINE != null) MACHINE.setEnabled(true);
    }

    @Override
    public void onDisable() {
        info("MapArtist disabled");
        if (MACHINE != null) MACHINE.setEnabled(false);
    }

    private void handleBotTick(ClientBotTick event) {
        BuildMachine machine = MACHINE;
        if (machine == null) return;
        try {
            machine.tick();
        } catch (Throwable t) {
            LOG.error("MapArtist: build machine tick failed", t);
        }
    }
}
