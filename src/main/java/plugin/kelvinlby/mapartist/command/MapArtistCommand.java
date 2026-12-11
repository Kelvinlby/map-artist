package plugin.kelvinlby.mapartist.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.zenith.command.api.Command;
import com.zenith.command.api.CommandCategory;
import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandUsage;
import com.zenith.discord.Embed;
import plugin.kelvinlby.mapartist.module.MapArtistModule;

import static com.zenith.Globals.MODULE;
import static com.zenith.command.brigadier.ToggleArgumentType.getToggle;
import static com.zenith.command.brigadier.ToggleArgumentType.toggle;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.PLUGIN_CONFIG;

public class MapArtistCommand extends Command {
    @Override
    public CommandUsage commandUsage() {
        return CommandUsage.builder()
            .name("mapArtist")
            .category(CommandCategory.MODULE)
            .description("""
                Map Artist module
                """)
            .usageLines(
                "on/off"
            )
            .build();
    }

    @Override
    public LiteralArgumentBuilder<CommandContext> register() {
        return command("mapArtist")
            .then(argument("toggle", toggle()).executes(c -> {
                PLUGIN_CONFIG.enabled = getToggle(c, "toggle");
                // sync so the module is actually toggled
                MODULE.get(MapArtistModule.class).syncEnabledFromConfig();
                c.getSource().getEmbed()
                    .title("MapArtist " + toggleStrCaps(PLUGIN_CONFIG.enabled));
            }));
    }

    @Override
    public void defaultEmbed(Embed embed) {
        embed
            .primaryColor()
            .addField("Enabled", toggleStr(PLUGIN_CONFIG.enabled));
    }
}
