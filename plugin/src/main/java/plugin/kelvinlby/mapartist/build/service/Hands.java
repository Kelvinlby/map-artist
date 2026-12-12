package plugin.kelvinlby.mapartist.build.service;

import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.SetHeldItem;
import com.zenith.feature.player.ClickTarget;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.mc.block.CollisionBox;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.interact.BlockPlacer;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;

import java.util.List;

import static com.zenith.Globals.BLOCK_DATA;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;
import static com.zenith.feature.player.World.getBlockStateId;

/**
 * Inputs and hotbar selection for service activities: at {@link Walker#INPUT_PRIORITY} (clicks one above) /
 * {@link Walker#INVENTORY_PRIORITY}, and never selecting hotbar 8 (the map, invariant I1).
 */
public final class Hands {
	private Hands() {}

	/** Hotbar index of the pickaxe and of the food. */
	public static final int PICKAXE = 0, FOOD = 7;

	/**
	 * Selects a hotbar index (never 8). Returns true once it is the selected one; otherwise sends the switch (if no other
	 * inventory request is running) and returns false.
	 */
	public static boolean select(Object owner, int hotbar) {
		if (hotbar < 0 || hotbar > 7) throw new IllegalArgumentException("hotbar " + hotbar + " may not be selected by a service");
		return Hotbar.hold(owner, Hotbar.HOTBAR_START + hotbar, Walker.INVENTORY_PRIORITY);
	}

	/** Selects hotbar 0 now, whatever else is queued (used to undo a map selection the same tick). */
	public static void deselectMap(Object owner) {
		INVENTORY.submit(InventoryActionRequest.builder().owner(owner).priority(Walker.INVENTORY_PRIORITY + 1)
			.actions(new SetHeldItem(PICKAXE)).build());
	}

	public static boolean mapSelected() {
		return Hotbar.selected() == Inventory.MAP - Hotbar.HOTBAR_START;
	}

	/** True while a container screen is open. */
	public static boolean containerOpen() {
		return CACHE.getPlayerCache().getInventoryCache().getOpenContainerId() != 0;
	}

	/** Stand still this tick. */
	public static void still(Object owner) {
		submit(owner, Input.builder().build(), null, Walker.INPUT_PRIORITY);
	}

	/**
	 * Priority of service clicks (eating, the lever): one above the walk and the machine's stand-still request, since
	 * ZenithProxy drops a request of equal priority to the one already submitted this tick.
	 */
	public static final int CLICK_PRIORITY = Walker.INPUT_PRIORITY + 1;

	/**
	 * Hold "use" with the main hand on nothing (eating), this tick, looking where nothing clickable is in reach: ZenithProxy
	 * still traces the crosshair, and a right click on a block in it clicks that block first (eating at the depot with
	 * the crosshair on the xp bath's lever flipped the lever at every meal and left the bath running).
	 */
	public static void use(Object owner) {
		submit(owner, Input.builder().rightClick(true).hand(Hand.MAIN_HAND).clickTarget(ClickTarget.None.INSTANCE)
			.clickRequiresRotation(true).build(), safeLook(), CLICK_PRIORITY);
	}

	/** Looks to try while eating, as (yaw, pitch): down, the four sides, up. */
	private static final float[][] LOOKS = {{0, 90}, {0, 0}, {90, 0}, {180, 0}, {-90, 0}, {0, -90}};

	/**
	 * A look whose line of sight within reach meets no clickable block (lever, button, door, chest, dispenser...): the
	 * first of {@link #LOOKS} that is clear; straight down when none is.
	 */
	static Rotations.Rotation safeLook() {
		Vec3 eyes = Rotations.eyes();
		double reach = Rotations.reach() + 0.5;
		for (float[] l : LOOKS) {
			double yaw = Math.toRadians(l[0]), pitch = Math.toRadians(l[1]);
			double dx = -Math.sin(yaw) * Math.cos(pitch), dy = -Math.sin(pitch), dz = Math.cos(yaw) * Math.cos(pitch);
			boolean clear = true;
			for (double t = 0.1; t <= reach; t += 0.2) {
				int x = (int) Math.floor(eyes.x() + dx * t), y = (int) Math.floor(eyes.y() + dy * t), z = (int) Math.floor(eyes.z() + dz * t);
				int st = getBlockStateId(x, y, z);
				if (st < 0 || plugin.kelvinlby.mapartist.navigate.walk.States.isAir(st)) continue;
				clear = !plugin.kelvinlby.mapartist.navigate.walk.States.clickable(st);
				break; // the first block in the line is the one a click would reach
			}
			if (clear) return new Rotations.Rotation(l[0], l[1]);
		}
		return new Rotations.Rotation(0, 90);
	}

	/** One right click on a block (a lever), looking at the middle of its shape. */
	public static void click(Object owner, BlockPos pos) {
		submit(owner, BlockPlacer.use(Input.builder(), pos).build(), Rotations.to(aim(pos)), CLICK_PRIORITY);
	}

	/** Whether the block's shape is in reach of the eyes. */
	public static boolean inReach(BlockPos pos) {
		return Rotations.eyes().distanceTo(aim(pos)) <= Rotations.reach();
	}

	/** The middle of the block's interaction shape (a lever is a small box on one face), else of the cube. */
	static Vec3 aim(BlockPos pos) {
		try {
			List<CollisionBox> boxes = BLOCK_DATA.getInteractionBoxesFromBlockStateId(getBlockStateId(pos.getX(), pos.getY(), pos.getZ()));
			if (boxes != null && !boxes.isEmpty()) {
				CollisionBox b = boxes.getFirst();
				return new Vec3(pos.getX() + (b.minX() + b.maxX()) / 2, pos.getY() + (b.minY() + b.maxY()) / 2, pos.getZ() + (b.minZ() + b.maxZ()) / 2);
			}
		} catch (RuntimeException ignored) {
			// fall back to the cube's middle
		}
		return Vec3.atCenterOf(pos);
	}

	private static void submit(Object owner, Input input, Rotations.Rotation look, int priority) {
		InputRequest.Builder b = InputRequest.builder().owner(owner).input(input).priority(priority);
		if (look != null) b.yaw(look.yaw()).pitch(look.pitch());
		INPUTS.submit(b.build());
	}

	/** The bot's feet block. */
	public static BlockPos feet() {
		return BlockPos.containing(BOT.getX(), BOT.getY() + 1.0E-5, BOT.getZ());
	}

	public static double distance(BlockPos pos) {
		double dx = BOT.getX() - (pos.getX() + 0.5), dy = BOT.getY() - pos.getY(), dz = BOT.getZ() - (pos.getZ() + 0.5);
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
