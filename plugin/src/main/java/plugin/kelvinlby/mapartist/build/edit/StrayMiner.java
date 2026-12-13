package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Items;
import plugin.kelvinlby.mapartist.interact.BreakEngine;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static com.zenith.Globals.BOT;
import static com.zenith.feature.player.World.getBlockStateId;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The recovery pass's stray blocks (build-state-machine.md §5.8): every block the bot placed outside the map's columns
 * that still stands ({@code record.strays}) is mined back, highest first: walk next to it (no mining, no scaffolding on
 * the way), break it with the break engine under the same tool rules as the editor, next. Mined positions leave the
 * record; one with no tool that gives it back, or no standing cell in reach after {@link #WALKS} walks, is left and
 * reported. The drops are collected by the COLLECT that follows.
 */
public final class StrayMiner implements Activity {
	private static final int WALKS = 3, WALK_TICKS = 300, BREAK_TICKS = 400;
	private static final Walker.Options WALK = new Walker.Options(Mode.BALANCED, false, false, false, false, Set.of(), Set.of(), false, 8_000, true);

	private final BuildContext ctx;
	private final List<BlockPos> targets;
	private final BreakEngine breaker = new BreakEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY);
	private int index, walks, ticks, mined, left;
	private CompletableFuture<Walker.Result> walk;
	private boolean done;

	public StrayMiner(BuildContext ctx, List<BlockPos> strays) {
		this.ctx = ctx;
		this.targets = new ArrayList<>(strays);
		targets.sort(Comparator.comparingInt(BlockPos::getY).reversed());
	}

	@Override
	public Status tick() {
		if (done) return Status.DONE;
		Hands.deselectMap(this);
		while (index < targets.size() && gone(targets.get(index))) {
			ctx.record.strays.remove(targets.get(index));
			index++;
			mined++;
			walks = 0;
			ticks = 0;
		}
		if (index >= targets.size()) return finish();
		BlockPos pos = targets.get(index);
		if (walk != null && !walk.isDone()) {
			if (++ticks > WALK_TICKS) {
				ctx.walker.cancel();
				walk = null;
			}
			return Status.RUNNING;
		}
		walk = null;
		Vec3 eyes = Rotations.eyes();
		if (eyes.distanceTo(Vec3.atCenterOf(pos)) <= Rotations.reach() - 0.3) {
			BreakEngine.Result r = breaker.tick(pos, this::toolAllowed, List.of(), p -> true);
			if (r.status() == BreakEngine.Status.NO_TOOL || ++ticks > BREAK_TICKS) skip(pos, r.status() == BreakEngine.Status.NO_TOOL ? "no tool that gives it back" : "not broken");
			return Status.RUNNING;
		}
		if (walks >= WALKS) {
			skip(pos, "no standing cell in reach");
			return Status.RUNNING;
		}
		BlockPos stand = stand(pos);
		if (stand == null) {
			skip(pos, "no standing cell near it");
			return Status.RUNNING;
		}
		walks++;
		ticks = 0;
		walk = ctx.walker.walkTo(stand.getX(), stand.getY(), stand.getZ(), WALK);
		return Status.RUNNING;
	}

	private void skip(BlockPos pos, String why) {
		LOG.info("StrayMiner: left the stray block at {} ({})", pos.toShortString(), why);
		left++;
		index++;
		walks = 0;
		ticks = 0;
	}

	/** The nearest standing cell (feet block) within two blocks of the target, not the target's own column. */
	private BlockPos stand(BlockPos pos) {
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int dx = -2; dx <= 2; dx++)
			for (int dz = -2; dz <= 2; dz++) {
				if (dx == 0 && dz == 0) continue;
				int x = pos.getX() + dx, z = pos.getZ() + dz;
				int feet = Hands.feetY(x, z, pos.getY() + 2, pos.getY() - 3, Integer.MIN_VALUE);
				if (feet == Integer.MIN_VALUE) continue;
				double d = Math.hypot(x + 0.5 - BOT.getX(), z + 0.5 - BOT.getZ()) + Math.abs(dx) + Math.abs(dz);
				if (d < bestD) {
					bestD = d;
					best = new BlockPos(x, feet, z);
				}
			}
		return best;
	}

	private static boolean gone(BlockPos pos) {
		int s = getBlockStateId(pos.getX(), pos.getY(), pos.getZ());
		return s >= 0 && States.isAir(s);
	}

	private boolean toolAllowed(org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack st) {
		if (st == null) return true;
		String id = Hands.itemId(st);
		return id != null && !id.equals("minecraft:filled_map") && (Items.durability(st) < 0 || Items.durability(st) > ctx.settings.toolReserve);
	}

	private Status finish() {
		done = true;
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		LOG.info("StrayMiner: {} stray blocks mined back, {} left", mined, left);
		return Status.DONE;
	}

	/** Positions mined and positions left, for the report. */
	public int mined() { return mined; }
	public int left() { return left; }

	@Override
	public void abort() {
		if (walk != null && !walk.isDone()) ctx.walker.cancel();
		walk = null;
		done = true;
	}

	@Override
	public boolean atSafePoint() {
		return walk == null;
	}
}
