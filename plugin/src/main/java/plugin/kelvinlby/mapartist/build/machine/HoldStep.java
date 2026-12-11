package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity.Status;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.build.service.ServiceLayer;
import plugin.kelvinlby.mapartist.navigate.Walker;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * HOLD (build-state-machine.md §5.5), one standing row at a time from {@code record.holdRow} to the trip's last row:
 * <ol>
 *   <li>walk to the standing block with the map not selected (in-place services may run before it);</li>
 *   <li>check the server-side position: {@code floor(x - centerX) = 0}, {@code floor(z - centerZ) = k - 64}, no
 *       teleport pending;</li>
 *   <li>select hotbar 8 and count server ticks (TickClock) only while hotbar 8 is selected; a module taking the hand
 *       pauses the count and the map is selected again;</li>
 *   <li>after {@code settings.holdTicks}: select hotbar 0, wait for it, next row.</li>
 * </ol>
 * A position change, a setback or damage aborts the row (hotbar 0 first) and holds it again from the start; an
 * emergency is handled by the machine's interrupt ({@link #abort}), which re-enters through TO_LANE at the same row.
 */
final class HoldStep {
	private static final int WALK = 0, CHECK = 1, HOLDING = 2, RELEASE = 3, ABORTED = 4;

	private HoldStep() {}

	/** I1: the map may be selected now (holding on the planned block). */
	static boolean mapAllowed(Run r) {
		return r.record.state == State.HOLD && r.stage == HOLDING && onRow(r, r.record.holdRow) && !Game.teleportPending();
	}

	/** Stop holding now: hotbar 0 first. The row is held again from the start. */
	static void abort(Run r) {
		Game.deselectMap(r.machine);
		if (r.stage == HOLDING) r.record.counters.reHolds++;
		r.stage = WALK;
		r.stageTicks = 0;
	}

	static boolean onRow(Run r, int row) {
		Cell cell = r.record.task.cell();
		return (int) Math.floor(Game.x() - cell.centerX()) == 0 && (int) Math.floor(Game.z() - cell.centerZ()) == row - 64;
	}

	static void tick(Run r) {
		TaskRecord rec = r.record;
		Trip trip = r.trip();
		if (trip == null) {
			r.go(State.NEXT_TRIP);
			return;
		}
		if (rec.holdRow < trip.firstRow() || rec.holdRow > trip.lastRow()) rec.holdRow = trip.firstRow();
		int row = rec.holdRow;
		Cell cell = rec.task.cell();
		switch (r.stage) {
			case WALK -> {
				Game.deselectMap(r.machine);
				if (Game.selected() == 8) return; // never move with the map in hand
				if (r.activity() == null) {
					var need = r.services().due(ServiceLayer.At.HOLD_GAP);
					if (need != null && need.inPlace()) {
						r.serviceReentry = State.HOLD;
						r.service = r.services().handle(need);
						return;
					}
				}
				Status s = r.drive("hold-walk-" + row, () -> new WalkStep(MapArtistPlugin.WALKER, cell.centerX(), null, cell.blockZ(row), WalkStep.HOLD));
				if (s == Status.DONE) {
					r.walkFails = 0;
					r.stage = CHECK;
					r.stageTicks = 0;
				} else if (s == Status.FAILED && ++r.walkFails >= 3) {
					r.walkFails = 0;
					r.pause("cannot reach standing row " + row + ": " + r.finished.failure(), null);
				}
			}
			case CHECK -> {
				if (!onRow(r, row) || Game.teleportPending()) {
					if (r.stageTicks > 40) r.stage = WALK;
					return;
				}
				int[] slots = MapView.slotsWith(rec.mapId);
				if (slots.length != 1 || slots[0] != Inventory.MAP) return; // I2 puts it back
				r.holdCount = 0;
				r.holdPrevSelected = false;
				r.lastHealth = Game.health();
				r.stage = HOLDING;
				r.stageTicks = 0;
			}
			case HOLDING -> {
				float health = Game.health();
				if (!onRow(r, row) || Game.teleportPending()) {
					abortRow(r, "position changed");
					return;
				}
				if (r.lastHealth >= 0 && health >= 0 && health < r.lastHealth - 0.01f) {
					abortRow(r, "damage");
					return;
				}
				r.lastHealth = health;
				Game.select(r.machine, 8, Walker.INVENTORY_PRIORITY);
				boolean selected = Game.selected() == 8;
				double now = r.machine.serverTime();
				if (selected) {
					if (r.holdPrevSelected) r.holdCount += Double.isNaN(now) ? 1 : Math.max(0, now - r.holdPrevTime);
					r.holdPrevTime = now;
				}
				r.holdPrevSelected = selected;
				if (r.holdCount >= rec.task.settings.holdTicks) {
					Game.deselectMap(r.machine);
					r.stage = RELEASE;
					r.stageTicks = 0;
				}
			}
			case RELEASE -> {
				Game.deselectMap(r.machine);
				if (Game.selected() == 8) return;
				rec.counters.holds++;
				if (row >= trip.lastRow()) {
					rec.holdRow = trip.lastRow() + 1;
					r.go(State.VERIFY);
				} else {
					rec.holdRow = row + 1;
					r.save();
					r.stage = WALK;
					r.stageTicks = 0;
				}
			}
			default -> { // ABORTED: wait for hotbar 0, then the same row again
				Game.deselectMap(r.machine);
				if (Game.selected() != 8) {
					r.stage = WALK;
					r.stageTicks = 0;
				}
			}
		}
	}

	private static void abortRow(Run r, String why) {
		Game.deselectMap(r.machine);
		r.record.counters.reHolds++;
		LOG.info("MapArtist: hold of row {} aborted ({}), holding it again", r.record.holdRow, why);
		r.stage = ABORTED;
		r.stageTicks = 0;
	}
}
