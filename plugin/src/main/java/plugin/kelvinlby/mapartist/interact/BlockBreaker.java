package plugin.kelvinlby.mapartist.interact;

import com.zenith.feature.player.ClickTarget;
import com.zenith.feature.player.Input;
import plugin.kelvinlby.mapartist.navigate.geom.AABB;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.List;

import static com.zenith.Globals.BOT;
import static com.zenith.feature.player.World.getBlockStateId;

/**
 * Mining one block with the bot: the best hotbar tool held, the look on the block, and a left click on it held tick
 * after tick (ZenithProxy's interaction manager keeps the dig going while the click stays on the same block).
 *
 * <p>Use: each tick, {@link #prepare} until it says the tool is in hand, then merge {@link #click} into the tick's input
 * request with {@link #aim}'s rotation. {@link #broken} says when the block is gone.
 */
public final class BlockBreaker {
	private BlockBreaker() {
	}

	/** Whether nothing is left to mine there: no collision shape and no fluid-free solid (air, grass, a flower...). */
	public static boolean broken(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		return States.isAir(s) || States.boxes(s, pos.getX(), pos.getY(), pos.getZ()).isEmpty() && States.replaceable(s);
	}

	/** The point the click aims at: the middle of the block's shape, or of the cube when it has none. */
	public static Vec3 point(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		List<AABB> boxes = States.boxes(s, pos.getX(), pos.getY(), pos.getZ());
		if (boxes.isEmpty()) return Vec3.atCenterOf(pos);
		return boxes.getFirst().getCenter().add(pos.getX(), pos.getY(), pos.getZ());
	}

	public static boolean inReach(BlockPos pos) {
		return Rotations.eyes().distanceTo(point(pos)) <= Rotations.reach();
	}

	public static Rotations.Rotation aim(BlockPos pos) {
		return Rotations.to(point(pos));
	}

	/**
	 * Gets the fastest hotbar tool into the hand. Returns true when it is held (or no tool helps: the hand as it is).
	 */
	public static boolean prepare(Object owner, BlockPos pos, int priority) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		int slot = Tools.bestHotbarSlot(States.block(s));
		return slot < 0 || Hotbar.hold(owner, slot, priority);
	}

	/** The left click on the block, to merge with the tick's movement keys. */
	public static Input.Builder click(Input.Builder keys, BlockPos pos) {
		return keys.leftClick(true).rightClick(false).clickRequiresRotation(true)
			.clickTarget(new ClickTarget.BlockPosition(pos.getX(), pos.getY(), pos.getZ()));
	}

	/** Whether the bot is mining this block now. */
	public static boolean mining(BlockPos pos) {
		return BOT.getInteractions().isDestroying(pos.getX(), pos.getY(), pos.getZ());
	}
}
