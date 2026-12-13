package plugin.kelvinlby.mapartist.build.edit;

import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.io.Items;
import plugin.kelvinlby.mapartist.interact.PlaceEngine;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.States;

import java.util.Comparator;
import java.util.List;

import static com.zenith.Globals.BOT;
import static com.zenith.feature.player.World.getBlockStateId;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Puts back the blocks a container walk's fallback dug out of this trip's columns (build-state-machine.md §5.4), once
 * the bot is out of where it dug: {@link #due} is asked every tick of such a walk (Containers.Mender); the walk then
 * stops and this places every dug block in reach from where the bot stands, farthest first (so a tunnel closes from
 * its far end), with an item of the same key (the drop the walk picked up, or any block of its color), and the walk
 * goes on. It never walks itself. A block it cannot put back (out of reach, none carried, no face, a falling block over
 * air) is left to the editor's live reads, AUDIT and VERIFY, as before.
 */
public final class DugMender implements Activity {
	/** A block a container walk started mining in a column of this trip: where, and what it was. */
	public record Dug(BlockPos pos, String block) {}

	/** Horizontal distance from the feet that keeps a block clear of the body (the walk is past it). */
	private static final double CLEAR = 1.5;
	/** Every dug block this far off: the bot is out of the pocket. */
	private static final double OUT = 2.5;
	/** Ticks per block, and ticks to wait for a sent placement to show. */
	private static final int BLOCK_TICKS = 60, SHOW_TICKS = 6;

	private final BuildContext ctx;
	private final List<Dug> dug;
	private final PlaceEngine placer;
	private final int[] rotate = new int[1];
	private Dug target;
	private int ticks, sentAt = -1, placed, left;
	private boolean done;

	/** @param dug the build's list of dug blocks, shared with the walker's mine listener (guarded by itself) */
	public DugMender(BuildContext ctx, List<Dug> dug) {
		this.ctx = ctx;
		this.dug = dug;
		this.placer = new PlaceEngine(this, Hands.INPUT_PRIORITY, Hands.INVENTORY_PRIORITY, ctx.cell.airplace());
	}

	/**
	 * Whether to stop the walk and mend now: a dug block clear of the body is about to leave reach, or every dug block is
	 * {@link #OUT} off. Blocks already out of reach (missed) are dropped from the list and left to the audit.
	 */
	public static boolean due(List<Dug> dug) {
		synchronized (dug) {
			if (dug.isEmpty()) return false;
			Vec3 eyes = Rotations.eyes();
			double reach = Rotations.reach();
			dug.removeIf(d -> {
				boolean gone = eyes.distanceTo(Vec3.atCenterOf(d.pos())) > reach + 0.5;
				if (gone) LOG.info("DugMender: {} at {} out of reach, left to the audit", d.block(), d.pos().toShortString());
				return gone;
			});
			boolean out = true, leaving = false;
			for (Dug d : dug) {
				double h = horizontal(d.pos());
				if (h < OUT) out = false;
				if (h >= CLEAR && eyes.distanceTo(Vec3.atCenterOf(d.pos())) > reach - 0.7) leaving = true;
			}
			return !dug.isEmpty() && (out || leaving);
		}
	}

	@Override
	public Status tick() {
		if (done) return Status.DONE;
		Hands.deselectMap(this);
		if (target == null) {
			target = next();
			if (target == null) return finish();
			ticks = 0;
			sentAt = -1;
		}
		BlockPos pos = target.pos();
		if (!States.isAir(getBlockStateId(pos.getX(), pos.getY(), pos.getZ()))) {
			placed++;
			drop(target);
			return Status.RUNNING;
		}
		if (++ticks > BLOCK_TICKS) {
			skip("not placed in time");
			return Status.RUNNING;
		}
		if (sentAt >= 0 && ticks - sentAt < SHOW_TICKS) return Status.RUNNING;
		String key = Items.key(Hands.id(target.block()));
		int held = Hands.holdItem(this, key, ctx.settings.tools, rotate);
		if (held < 0) {
			skip("none carried");
			return Status.RUNNING;
		}
		if (held == 0) return Status.RUNNING;
		PlaceEngine.Result r = placer.tick(new PlaceEngine.Request(pos, s -> key.equals(Items.key(s)), null), List.of());
		switch (r.status()) {
			case SENT -> sentAt = ticks;
			case NO_ITEM -> skip("none carried");
			case NO_FACE -> skip("no face to place against");
			case NEEDS_SUPPORT -> skip("would fall");
			default -> { }
		}
		return Status.RUNNING;
	}

	/** The farthest dug block clear of the body and about in reach, or null. */
	private Dug next() {
		Vec3 eyes = Rotations.eyes();
		double reach = Rotations.reach() + 0.5; // the place engine has the last word on reach (NO_FACE)
		synchronized (dug) {
			return dug.stream()
				.filter(d -> horizontal(d.pos()) >= CLEAR && eyes.distanceTo(Vec3.atCenterOf(d.pos())) <= reach)
				.max(Comparator.comparingDouble(d -> eyes.distanceTo(Vec3.atCenterOf(d.pos()))))
				.orElse(null);
		}
	}

	private static double horizontal(BlockPos p) {
		return Math.hypot(p.getX() + 0.5 - BOT.getX(), p.getZ() + 0.5 - BOT.getZ());
	}

	private void skip(String why) {
		LOG.info("DugMender: left {} at {} ({}), to the audit", target.block(), target.pos().toShortString(), why);
		left++;
		drop(target);
	}

	private void drop(Dug d) {
		synchronized (dug) {
			dug.remove(d);
		}
		target = null;
	}

	private Status finish() {
		done = true;
		LOG.info("DugMender: {} dug blocks put back, {} left", placed, left);
		return Status.DONE;
	}

	@Override
	public void abort() {
		done = true;
		target = null;
	}

	@Override
	public boolean atSafePoint() {
		return target == null;
	}
}
