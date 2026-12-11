package plugin.kelvinlby.mapartist.mixin;

import com.zenith.network.server.ServerSession;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import plugin.kelvinlby.mapartist.build.control.ControlLock;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * ControlLock, swaps (build-state-machine.md §6.1): while locked, both {@code transferToControllingPlayer} overloads do
 * nothing but tell the session why. Covers the {@code swap} command ({@code SpectatorSwapCommand}), the spectator chat
 * swap ({@code ServerChatSpectatorHandler}) and CoordObfuscation's reconnect of a controller.
 */
@Mixin(ServerSession.class)
public abstract class ServerSessionMixin {
	@Inject(method = "transferToControllingPlayer()V", at = @At("HEAD"), cancellable = true)
	private void mapArtist$refuseSwap(CallbackInfo ci) {
		if (!ControlLock.locked()) return;
		ServerSession self = (ServerSession) (Object) this;
		LOG.info("Control locked (task {}): refusing swap of {} to controller", ControlLock.taskId(), self.getName());
		self.sendAsyncMessage(Component.text(ControlLock.lockedMessage(), NamedTextColor.RED));
		ci.cancel();
	}

	@Inject(method = "transferToControllingPlayer(Ljava/lang/String;I)V", at = @At("HEAD"), cancellable = true)
	private void mapArtist$refuseSwapTo(String address, int port, CallbackInfo ci) {
		if (!ControlLock.locked()) return;
		ServerSession self = (ServerSession) (Object) this;
		LOG.info("Control locked (task {}): refusing swap of {} to controller", ControlLock.taskId(), self.getName());
		self.sendAsyncMessage(Component.text(ControlLock.lockedMessage(), NamedTextColor.RED));
		ci.cancel();
	}
}
