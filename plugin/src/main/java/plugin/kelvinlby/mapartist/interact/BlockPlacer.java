package plugin.kelvinlby.mapartist.interact;

import com.zenith.feature.player.ClickTarget;
import com.zenith.feature.player.Input;
import com.zenith.mc.block.Block;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.function.Predicate;

import static com.zenith.feature.player.World.getBlockStateId;

/**
 * Placing one block with the bot: a block item held, a face of a neighbouring block clicked so the new block goes into
 * the target cell. A placement is a right click on {@link Placement#support} at {@link Placement#hit}, looked at
 * exactly: ZenithProxy's raycast must land on that face of that block.
 *
 * <p>Use: {@link #find} (or {@link #against} for a face the caller chose), {@link #prepare} until the item is held,
 * then merge {@link #click} into the tick's input request with the placement's rotation. {@link #placed} says when the
 * block is there.
 */
public final class BlockPlacer {
	private BlockPlacer() {
	}

	/**
	 * A way to place into {@code target}: click {@code face} of {@code support} (the face toward the target) at
	 * {@code hit}, looking {@code rotation}.
	 */
	public record Placement(BlockPos target, BlockPos support, Direction face, Vec3 hit, Rotations.Rotation rotation) {}

	/** Whether the cell can take a block: air or something replaceable, no fluid source in the way of a dry block. */
	public static boolean free(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		return States.replaceable(s);
	}

	/** Whether a block now stands in the cell (anything not replaceable). */
	public static boolean placed(BlockPos pos) {
		return !free(pos);
	}

	/** Whether a block's face can be clicked to place against: a full cube that opens nothing on a click. */
	public static boolean solidFace(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		return !States.isAir(s) && States.fullBlock(s) && !States.clickable(s);
	}

	/** Clicking {@code against}'s neighbour on the side toward {@code target}, at {@code hit} (null: the face's middle). */
	public static Placement against(BlockPos target, Direction against, Vec3 hit) {
		BlockPos support = target.relative(against);
		Direction face = against.getOpposite();
		Vec3 point = hit != null ? hit : Vec3.atCenterOf(target).add(against.getUnitVec3().scale(0.5));
		return new Placement(target, support, face, point, Rotations.to(point));
	}

	/**
	 * The nearest way to place into {@code target} from where the eyes are now: a solid neighbour whose face toward the
	 * target faces the eyes and is within reach. Null when there is none.
	 */
	public static Placement find(BlockPos target) {
		Vec3 eyes = Rotations.eyes();
		Placement best = null;
		double bestD = Double.MAX_VALUE;
		for (Direction d : Direction.values()) {
			BlockPos support = target.relative(d);
			if (!solidFace(support)) continue;
			Vec3 hit = Vec3.atCenterOf(target).add(d.getUnitVec3().scale(0.5));
			// The clicked face points from the support toward the target: the eyes must be on that side of it.
			Vec3 normal = d.getOpposite().getUnitVec3();
			if (eyes.subtract(hit).dot(normal) <= 0.01) continue;
			double dist = eyes.distanceTo(hit);
			if (dist > Rotations.reach() || dist >= bestD) continue;
			bestD = dist;
			best = new Placement(target, support, d.getOpposite(), hit, Rotations.to(hit));
		}
		return best;
	}

	public static boolean inReach(Placement p) {
		return Rotations.eyes().distanceTo(p.hit()) <= Rotations.reach();
	}

	/** A stack that places one of {@code blocks}. */
	public static Predicate<ItemStack> places(Predicate<Block> blocks) {
		return stack -> {
			Block b = Hotbar.blockOf(stack);
			return b != null && blocks.test(b);
		};
	}

	/**
	 * Gets a stack the test accepts into the hand, from the hotbar or (with {@code inventory}) the main inventory.
	 * Returns 1 when it is held, 0 while the switch is on its way, -1 when there is none.
	 */
	public static int prepare(Object owner, Predicate<ItemStack> item, boolean inventory, int priority) {
		int slot = Hotbar.find(item, inventory);
		if (slot < 0) return -1;
		return Hotbar.hold(owner, slot, priority) ? 1 : 0;
	}

	/** The right click placing it, from the main hand, to merge with the tick's movement keys. */
	/**
	 * Told of every block placement sent (the walker's scaffold, the place engine's clicks and packets), with the position
	 * the block goes to: the build records those outside the map so its recovery pass can take them back. May be null.
	 */
	public static volatile java.util.function.Consumer<BlockPos> onPlace;

	/** Reports a placement to {@link #onPlace}. */
	public static void placing(BlockPos target) {
		var l = onPlace;
		if (l != null && target != null) {
			try {
				l.accept(target);
			} catch (RuntimeException ignored) {
				// a listener failure must not stop the placement
			}
		}
	}

	public static Input.Builder click(Input.Builder keys, Placement p) {
		placing(p.target());
		return keys.rightClick(true).leftClick(false).hand(Hand.MAIN_HAND).clickRequiresRotation(true)
			.clickTarget(new ClickTarget.BlockPosition(p.support().getX(), p.support().getY(), p.support().getZ()));
	}

	/** A right click on a block itself (a door, gate or trapdoor to flip) at {@code hit}. */
	public static Input.Builder use(Input.Builder keys, BlockPos pos) {
		return keys.rightClick(true).leftClick(false).hand(Hand.MAIN_HAND).clickRequiresRotation(true)
			.clickTarget(new ClickTarget.BlockPosition(pos.getX(), pos.getY(), pos.getZ()));
	}
}
