package plugin.kelvinlby.mapartist.interact;

import com.zenith.Proxy;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.block.Block;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPlayerActionPacket;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.config.MapArtistConfig;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.feature.player.World.getBlockStateId;

/**
 * The break engine: mines one target block per call, and in the same tick as many more blocks as the agent's engine
 * settings allow ({@code config.engine}: {@code rotationBreak}, {@code multiBreak}).
 *
 * <p>Call {@link #tick} once per client tick while the target stands. The target is always mined the vanilla way: the
 * fastest allowed hotbar tool held, the look on the block, the left click held through ZenithProxy's input manager
 * (which keeps a slow dig going). When that tool breaks the target in one tick and {@code rotationBreak} is off, up to
 * {@code multiBreak - 1} candidate blocks the same tool also breaks in one tick, in reach and in sight, go out in the
 * same tick as dig packets without turning to them, numbered from ZenithProxy's block-prediction sequence so the
 * server's acks stay in step. With {@code rotationBreak} on, {@code multiBreak} counts as 1.
 *
 * <p>The engine knows nothing of tasks or walking: the caller says what to break and checks that the target is in
 * reach, and watches the blocks it reports sent (the server may refuse or revert them).
 */
public final class BreakEngine {
	public enum Status {
		/** The click is on the target this tick. */
		BREAKING,
		/** The tool is being switched into the hand; call again next tick. */
		SWITCHING,
		/** No allowed hotbar stack can break the target. */
		NO_TOOL
	}

	/**
	 * What a tick did: the status, the ticks the held tool needs for the target (-1 when none can break it), and the
	 * extra blocks a dig packet went out for.
	 */
	public record Result(Status status, int ticks, List<BlockPos> extra) {}

	private final Object owner;
	private final int inputPriority, inventoryPriority;

	/**
	 * @param owner             owner of the input and inventory requests
	 * @param inputPriority     priority of the click (above the walker's hold keys to win the tick)
	 * @param inventoryPriority priority of tool switches
	 */
	public BreakEngine(Object owner, int inputPriority, int inventoryPriority) {
		this.owner = owner;
		this.inputPriority = inputPriority;
		this.inventoryPriority = inventoryPriority;
	}

	/** Blocks one tick may break, from the agent's config: 1 with {@code rotationBreak}, else {@code multiBreak}. */
	public static int perTick() {
		MapArtistConfig.Engine e = settings();
		return e.rotationBreak ? 1 : Math.max(1, e.multiBreak);
	}

	private static MapArtistConfig.Engine settings() {
		MapArtistConfig.Engine e = MapArtistPlugin.CONFIG == null ? null : MapArtistPlugin.CONFIG.get().engine;
		return e != null ? e : new MapArtistConfig.Engine();
	}

	/** The container slot of the fastest allowed hotbar stack for the block (an empty one is the hand), and its ticks (-1: none can). */
	public static int[] tool(BlockPos pos, Predicate<ItemStack> tools) {
		Block block = States.block(getBlockStateId(pos.getX(), pos.getY(), pos.getZ()));
		int slot = Tools.bestHotbarSlot(block, tools);
		int ticks = slot < 0 ? -1 : Tools.breakTicks(block, Hotbar.stack(slot));
		return new int[] {slot, ticks};
	}

	/**
	 * One tick of breaking {@code target}.
	 *
	 * @param tools  hotbar stacks allowed as the tool (null stands for the empty hand)
	 * @param more   extra blocks to break this tick, in groups: each group in order, and a group ends at its first block
	 *               that cannot go (for a stack mined from the top, the blocks under one left standing wait for it)
	 * @param accept the caller's own test for an extra block (room for its drop, not already under way...)
	 */
	public Result tick(BlockPos target, Predicate<ItemStack> tools, List<List<BlockPos>> more, Predicate<BlockPos> accept) {
		int[] t = tool(target, tools);
		int slot = t[0], ticks = t[1];
		if (ticks < 0) return new Result(Status.NO_TOOL, -1, List.of());
		if (slot >= 0 && !Hotbar.hold(owner, slot, inventoryPriority)) return new Result(Status.SWITCHING, ticks, List.of());
		Rotations.Rotation look = BlockBreaker.aim(target);
		Input.Builder keys = BlockBreaker.click(Input.builder(), target);
		INPUTS.submit(InputRequest.builder().owner(owner).input(keys.build()).yaw(look.yaw()).pitch(look.pitch()).priority(inputPriority).build());
		int max = perTick();
		if (ticks != 1 || max < 2 || more == null || more.isEmpty()) return new Result(Status.BREAKING, ticks, List.of());
		ItemStack held = Hotbar.held();
		Vec3 eyes = Rotations.eyes();
		List<BlockPos> batch = new ArrayList<>();
		batch.add(target);
		outer:
		for (List<BlockPos> group : more) {
			for (BlockPos pos : group) {
				if (batch.size() >= max) break outer;
				if (batch.contains(pos)) continue;
				if (!instant(pos, held, eyes, batch) || accept != null && !accept.test(pos)) break;
				batch.add(pos);
			}
		}
		List<BlockPos> sent = batch.subList(1, batch.size());
		var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler();
		var client = Proxy.getInstance().getClient();
		for (BlockPos pos : sent) {
			try (var p = prediction.startPredicting()) {
				client.sendAsync(new ServerboundPlayerActionPacket(PlayerAction.START_DESTROY_BLOCK,
					pos.getX(), pos.getY(), pos.getZ(), Faces.toward(pos, eyes), p.currentSequence()));
			}
		}
		return new Result(Status.BREAKING, ticks, List.copyOf(sent));
	}

	/** Whether an extra block can go: breakable in one tick with the held stack, in reach and sight, not under the bot. */
	private static boolean instant(BlockPos pos, ItemStack held, Vec3 eyes, List<BlockPos> batch) {
		if (Sight.underBot(pos)) return false;
		int state = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		if (States.isAir(state) || States.destroySpeed(state) < 0) return false;
		if (Tools.breakTicks(States.block(state), held) != 1) return false;
		if (!Tools.dropsItself(States.block(state), held)) return false;
		if (Tools.allowed != null && !Hotbar.empty(held) && !Tools.allowed.test(held)) return false;
		Vec3 hit = BlockBreaker.point(pos);
		if (eyes.distanceTo(hit) > Rotations.reach() - 0.05) return false;
		BlockPos[] ignore = new BlockPos[batch.size() + 1];
		for (int i = 0; i < batch.size(); i++) ignore[i] = batch.get(i);
		ignore[batch.size()] = pos;
		return Sight.clear(eyes, hit, ignore);
	}
}
