package plugin.kelvinlby.mapartist.mixin;

import com.zenith.network.server.ServerSession;
import com.zenith.network.server.handler.shared.outgoing.SLoginFinishedOutgoingHandler;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import plugin.kelvinlby.mapartist.build.control.ControlLock;

import java.util.concurrent.TimeUnit;

import static com.zenith.Globals.EXECUTOR;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * ControlLock, logins (build-state-machine.md §6.1): while locked, {@code tryControllerLogin} logs the player in as a
 * spectator instead of taking the controller slot. Every login path that could make a controller goes through it:
 * {@code CONTROLLER_OR_SPECTATOR} (either order of {@code preferLoginAsController}) and {@code CONTROLLER} (the transfer
 * cookie of a swap), so the latter becomes a spectator too instead of being refused.
 */
@Mixin(SLoginFinishedOutgoingHandler.class)
public abstract class SLoginFinishedOutgoingHandlerMixin {
	@Shadow
	private boolean trySpectatorLogin(ServerSession session, GameProfile profile) {
		throw new AssertionError();
	}

	@Inject(method = "tryControllerLogin", at = @At("HEAD"), cancellable = true)
	private void mapArtist$spectatorWhileLocked(ServerSession session, GameProfile profile, CallbackInfoReturnable<Boolean> cir) {
		if (!ControlLock.locked()) return;
		// a spectator attempt that already failed has disconnected the session; do not try again
		if (!session.isConnected()) {
			cir.setReturnValue(false);
			return;
		}
		LOG.info("Control locked (task {}): logging {} in as spectator", ControlLock.taskId(), profile.getName());
		boolean ok = trySpectatorLogin(session, profile);
		if (ok) {
			// after the spectator has finished joining
			EXECUTOR.schedule(() -> {
				if (session.isConnected()) session.sendAsyncMessage(Component.text(ControlLock.lockedMessage(), NamedTextColor.RED));
			}, 3, TimeUnit.SECONDS);
		}
		cir.setReturnValue(ok);
	}
}
