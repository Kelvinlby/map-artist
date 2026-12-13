package plugin.kelvinlby.mapartist.interact;

import com.zenith.Proxy;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.block.Block;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundPunchPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundSetCarriedItemPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundUseItemOnPacket;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.config.MapArtistConfig;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;
import static com.zenith.feature.player.World.getBlockStateId;

/**
 * The place engine: places blocks the way the agent's engine settings say ({@code config.engine.rotationPlace},
 * {@code multiPlace}; air placing is the platform's {@code airplace}, given to the constructor).
 *
 * <p><b>Manual</b> ({@code rotationPlace} on): one placement per call, as a player does it. The block item is held
 * (switched in from the hotbar), the look is turned to the clicked face, and the right click goes out through
 * ZenithProxy's input manager; with air placing the look goes out first and the use-item-on packet on the target itself
 * follows once the server has it.
 *
 * <p><b>Printer</b> ({@code rotationPlace} off): litematica-printer style. Each tick the target and then the other
 * requests are placed, up to {@code multiPlace} a tick and {@code multiPlace} per {@link #WINDOW_MS} ms, each with its
 * own use-item-on packet and no turn: the hotbar slot holding its item is selected with a held-item packet first when
 * it is not the held one, so blocks of different items go in the same tick as long as each is in the hotbar. The rest is
 * the printer's defaults, baked in: the hit is the point of the clicked face nearest the eyes (0.05 inside its edges)
 * within reach; a solid support's face must face the eyes (strict face check), an air placement may click any face of
 * the target itself; no line-of-sight raycast; a block is not tried again for {@link #BLOCK_TIMEOUT} ticks; full blocks
 * need no look (map art blocks keep their color whichever way they face).
 *
 * <p>Both modes: a falling block (sand, gravel, concrete powder...) is never placed over a cell it would fall through:
 * the call reports {@link Status#NEEDS_SUPPORT} and {@link #supportFor} names the cell to fill first. Nothing is
 * placed into the bot's body.
 *
 * <p>The engine knows nothing of tasks or walking: the caller stages the items into the hotbar, says what to place,
 * and watches the cells it reports sent (the server may refuse or revert them).
 */
public final class PlaceEngine {
	/** The printer's rolling interaction window (a margin over Paper's 300 ms). */
	public static final int WINDOW_MS = 310;
	/** The printer's ticks (of 50 ms) before the same block is tried again. */
	public static final int BLOCK_TIMEOUT = 10;
	/** Degrees the server's look may differ from a manual air placement's before the packet goes. */
	private static final float LOOK_TOLERANCE = 3;

	/**
	 * A block to place: the cell, the stacks that place it, and the neighbour to click against ({@code against} is the
	 * direction from the target to it; null: any solid neighbour). Air placing ignores {@code against}.
	 */
	public record Request(BlockPos target, Predicate<ItemStack> item, Direction against) {}

	public enum Status {
		/** A placement for the target went out. */
		SENT,
		/** Manual air placing: the look is turning to the target; call again next tick. */
		TURNING,
		/** Manual: the item is being switched into the hand; call again next tick. */
		SWITCHING,
		/** The item is not in the hotbar (manual: nor in the hand). */
		NO_ITEM,
		/** No face to click in reach (or the cell is in the bot's body, or not free). */
		NO_FACE,
		/** A falling block would fall: fill {@link #supportFor} first. */
		NEEDS_SUPPORT,
		/** Printer: the target waits for its block timeout, the rate window, or an inventory action under way. */
		WAIT
	}

	/** What a call did for the target, and every cell a placement went out for (the target first when sent). */
	public record Result(Status status, List<BlockPos> sent) {}

	private final Object owner;
	private final int inputPriority, inventoryPriority;
	private final boolean air;
	/** Cell -> System.nanoTime() of its last placement, for the block timeout. */
	private final Map<BlockPos, Long> timeouts = new HashMap<>();
	private final ArrayDeque<Long> window = new ArrayDeque<>();

	/**
	 * @param owner             owner of the input and inventory requests
	 * @param inputPriority     priority of the clicks and looks (above the walker's hold keys to win the tick)
	 * @param inventoryPriority priority of manual item switches
	 * @param air               air placing (the platform's {@code airplace}): blocks go into the air, no support clicked
	 */
	public PlaceEngine(Object owner, int inputPriority, int inventoryPriority, boolean air) {
		this.owner = owner;
		this.inputPriority = inputPriority;
		this.inventoryPriority = inventoryPriority;
		this.air = air;
	}

	/** Whether placements turn to each block (manual), from the agent's config. */
	public static boolean manual() {
		return settings().rotationPlace;
	}

	/** Blocks one tick may place: 1 when manual, else {@code multiPlace}. */
	public static int perTick() {
		MapArtistConfig.Engine e = settings();
		return e.rotationPlace ? 1 : Math.max(1, e.multiPlace);
	}

	private static MapArtistConfig.Engine settings() {
		MapArtistConfig.Engine e = MapArtistPlugin.CONFIG == null ? null : MapArtistPlugin.CONFIG.get().engine;
		return e != null ? e : new MapArtistConfig.Engine();
	}

	/** Whether a block falls when nothing holds it up (sand, gravel, concrete powder, anvils...). */
	public static boolean falls(Block block) {
		return block != null && block.fallingBlock();
	}

	/** The cell that must be filled before {@code block} can stay at {@code target}, or null when none must. */
	public static BlockPos supportFor(BlockPos target, Block block) {
		if (!falls(block)) return null;
		BlockPos below = target.below();
		return States.replaceable(getBlockStateId(below.getX(), below.getY(), below.getZ())) ? below : null;
	}

	/**
	 * One call: places {@code target} (manual) or {@code target} and then {@code more} (printer). Call it each tick while
	 * the target should be placed; with manual placing, a {@link Status#SENT} wants the caller to wait for the result
	 * before calling again.
	 */
	public Result tick(Request target, List<Request> more) {
		return manual() ? manual(target) : printer(target, more);
	}

	// Manual

	private Result manual(Request r) {
		BlockPos pos = r.target();
		if (!BlockPlacer.free(pos) || Sight.inBody(pos)) return result(Status.NO_FACE);
		int slot = Hotbar.find(r.item(), false);
		if (slot < 0) return result(Status.NO_ITEM);
		if (supportFor(pos, Hotbar.blockOf(Hotbar.stack(slot))) != null) return result(Status.NEEDS_SUPPORT);
		if (!Hotbar.hold(owner, slot, inventoryPriority)) return result(Status.SWITCHING);
		Vec3 eyes = Rotations.eyes();
		if (air) {
			var face = Faces.toward(pos, eyes);
			Vec3 hit = Faces.middle(pos, face);
			if (eyes.distanceTo(hit) > Rotations.reach()) return result(Status.NO_FACE);
			Rotations.Rotation look = Rotations.to(hit);
			submit(Input.builder(), look);
			float dyaw = plugin.kelvinlby.mapartist.navigate.geom.Mth.wrapDegrees(BOT.getYaw() - look.yaw());
			if (Math.abs(dyaw) > LOOK_TOLERANCE || Math.abs(BOT.getPitch() - look.pitch()) > LOOK_TOLERANCE) return result(Status.TURNING);
			BlockPlacer.placing(pos);
			use(pos, face, hit);
			return new Result(Status.SENT, List.of(pos));
		}
		BlockPlacer.Placement p;
		if (r.against() != null) {
			p = BlockPlacer.against(pos, r.against(), null);
			if (!clickable(p.support()) || !BlockPlacer.inReach(p)) return result(Status.NO_FACE);
		} else {
			p = BlockPlacer.find(pos);
			if (p == null) return result(Status.NO_FACE);
		}
		submit(BlockPlacer.click(Input.builder(), p), p.rotation());
		return new Result(Status.SENT, List.of(pos));
	}

	// Printer

	/** A placement worked out: click {@code clicked} on {@code face} at {@code hit}. */
	private record Hit(BlockPos clicked, org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction face, Vec3 hit) {}

	private Result printer(Request target, List<Request> more) {
		long now = System.nanoTime();
		timeouts.values().removeIf(t -> now - t >= BLOCK_TIMEOUT * 50_000_000L);
		while (!window.isEmpty() && now - window.peekFirst() >= WINDOW_MS * 1_000_000L) window.removeFirst();
		int max = perTick();
		Vec3 eyes = Rotations.eyes();
		int selected = Hotbar.selected();
		List<BlockPos> sent = new ArrayList<>();
		Status status = null;
		List<Request> all = new ArrayList<>(1 + (more == null ? 0 : more.size()));
		all.add(target);
		if (more != null) all.addAll(more);
		var client = Proxy.getInstance().getClient();
		for (Request r : all) {
			boolean first = r == target;
			if (sent.size() >= max || window.size() >= max) {
				if (first) status = Status.WAIT;
				break;
			}
			BlockPos pos = r.target();
			if (sent.contains(pos)) continue;
			if (timeouts.containsKey(pos)) {
				if (first) status = Status.WAIT;
				continue;
			}
			if (!BlockPlacer.free(pos) || Sight.inBody(pos)) {
				if (first) status = Status.NO_FACE;
				continue;
			}
			int slot = hotbarSlot(r.item(), selected);
			if (slot < 0) {
				if (first) status = Status.NO_ITEM;
				continue;
			}
			if (supportFor(pos, Hotbar.blockOf(Hotbar.stack(Hotbar.HOTBAR_START + slot))) != null) {
				if (first) status = Status.NEEDS_SUPPORT;
				continue;
			}
			Hit h = solve(r, eyes);
			if (h == null) {
				if (first) status = Status.NO_FACE;
				continue;
			}
			if (slot != selected) {
				// an inventory action under way owns the held slot; ours waits for it
				if (INVENTORY.hasActiveRequest()) {
					if (first) status = Status.WAIT;
					continue;
				}
				client.sendAsync(new ServerboundSetCarriedItemPacket(slot));
				selected = slot;
			}
			BlockPlacer.placing(pos);
			use(h.clicked(), h.face(), h.hit());
			timeouts.put(pos, now);
			window.addLast(now);
			sent.add(pos);
			if (first) status = Status.SENT;
		}
		return new Result(status == null ? Status.WAIT : status, List.copyOf(sent));
	}

	/**
	 * Whether a block can be clicked to place against when the caller chose it: anything standing that opens nothing on
	 * a click (a slab or carpet top too, as the printer allows).
	 */
	private static boolean clickable(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		return !States.replaceable(s) && !States.clickable(s) && !States.boxes(s, pos.getX(), pos.getY(), pos.getZ()).isEmpty();
	}

	/** The hotbar index holding a stack the test accepts, the selected one first; -1 when none. */
	private static int hotbarSlot(Predicate<ItemStack> item, int selected) {
		ItemStack held = Hotbar.stack(Hotbar.HOTBAR_START + selected);
		if (!Hotbar.empty(held) && item.test(held)) return selected;
		for (int i = 0; i < 9; i++) {
			ItemStack s = Hotbar.stack(Hotbar.HOTBAR_START + i);
			if (!Hotbar.empty(s) && item.test(s)) return i;
		}
		return -1;
	}

	/**
	 * The nearest valid click for a request: with air placing, any face of the target itself; else a face of a solid
	 * neighbour (the one asked for, or any) that faces the eyes. Null when none is in reach.
	 */
	private Hit solve(Request r, Vec3 eyes) {
		BlockPos pos = r.target();
		double reach = Rotations.reach();
		Hit best = null;
		double bestD = Double.MAX_VALUE;
		if (air) {
			for (var face : org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.values()) {
				Vec3 hit = Faces.nearest(pos, face, eyes);
				double d = eyes.distanceTo(hit);
				if (d < 1e-3 || d > reach || d >= bestD) continue;
				bestD = d;
				best = new Hit(pos, face, hit);
			}
			return best;
		}
		for (Direction d : Direction.values()) {
			if (r.against() != null && d != r.against()) continue;
			BlockPos support = pos.relative(d);
			if (r.against() != null ? !clickable(support) : !BlockPlacer.solidFace(support)) continue;
			var face = org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction.valueOf(d.getOpposite().name());
			Vec3 hit = Faces.nearest(support, face, eyes);
			if (eyes.subtract(hit).dot(Faces.normal(face)) <= 0) continue; // strict face check
			double dist = eyes.distanceTo(hit);
			if (dist > reach || dist >= bestD) continue;
			bestD = dist;
			best = new Hit(support, face, hit);
		}
		return best;
	}

	/** Sends a use-item-on of the held stack on a block face, numbered from ZenithProxy's prediction sequence, and the swing. */
	private static void use(BlockPos clicked, org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction face, Vec3 hit) {
		var prediction = CACHE.getChunkCache().getBlockStatePredictionHandler();
		var client = Proxy.getInstance().getClient();
		try (var p = prediction.startPredicting()) {
			client.sendAsync(new ServerboundUseItemOnPacket(clicked.getX(), clicked.getY(), clicked.getZ(), face, Hand.MAIN_HAND,
				(float) (hit.x() - clicked.getX()), (float) (hit.y() - clicked.getY()), (float) (hit.z() - clicked.getZ()), false, false,
				p.currentSequence()));
		}
		client.sendAsync(ServerboundPunchPacket.INSTANCE);
	}

	private void submit(Input.Builder keys, Rotations.Rotation look) {
		INPUTS.submit(InputRequest.builder().owner(owner).input(keys.build()).yaw(look.yaw()).pitch(look.pitch()).priority(inputPriority).build());
	}

	private static Result result(Status s) {
		return new Result(s, List.of());
	}
}
