package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity.Status;
import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * HANDOVER (build-state-machine.md §6.6): before the agent swaps the Minecraft account, the account that is logged in
 * gives the task back, so that the next account finds everything in the stations:
 * <ol>
 *   <li>stop at once (deselect, walk cancelled);</li>
 *   <li>the task's map goes into the product chest (the next account takes it from there at FETCH_MAP); a locked map
 *       that is not delivered yet is delivered;</li>
 *   <li>the task's blocks go back into their restock chests (the dump chest for anything without one);</li>
 *   <li>RESTORE: tools and food back, the account's own items back from the dump chest, modules restored, control
 *       unlocked;</li>
 *   <li>the task waits {@code PAUSED(account swap)}. Once the next account is online it resumes through VALIDATE and
 *       the whole PREPARE (its own items dumped, kit equipped, the map fetched), then builds on from the map bytes.</li>
 * </ol>
 * A step that fails is reported and skipped: the swap goes on regardless.
 */
final class Handover {
	private Handover() {}

	static void tick(Run r) {
		TaskRecord rec = r.record;
		BuildTask t = rec.task;
		switch (r.stage) {
			case 0 -> {
				try {
					Game.deselectMap(r.machine);
					MapArtistPlugin.WALKER.cancel();
				} catch (RuntimeException e) {
					LOG.warn("MapArtist: handover stop failed", e);
				}
				r.stage = 1;
			}
			case 1 -> {
				Integer id = carriedMap(rec);
				if (id == null) {
					r.stage = 2;
					return;
				}
				int slot = MapView.slotsWith(id)[0];
				Status s = r.drive("handover-map", () -> Containers.put(t.productChest, slot));
				if (s == Status.RUNNING) return;
				if (s == Status.DONE && MapView.slotsWith(id).length == 0) {
					if (id.equals(rec.mapId) && rec.productMapId == null) rec.mapHandedOver = true;
					r.save();
				} else {
					r.warn("handover: could not put the map in the product chest", s == Status.FAILED ? r.finished.failure() : null);
					r.stage = 2;
				}
				// loop: a locked and an unlocked copy are both put away
			}
			case 2 -> {
				r.transfers = new ArrayList<>();
				r.transferIndex = 0;
				if (r.handoverBlocks) {
					Map<BlockPos, Map<String, Integer>> byChest = new LinkedHashMap<>();
					for (Map.Entry<String, Integer> e : Inventory.blocks().entrySet()) {
						BlockPos chest = t.restockChests.getOrDefault(e.getKey(), t.dumpChest);
						if (chest != null) byChest.computeIfAbsent(chest, c -> new LinkedHashMap<>()).put(e.getKey(), e.getValue());
					}
					r.transfers = new ArrayList<>(Game.tour(byChest.entrySet()));
				}
				r.stage = 3;
			}
			case 3 -> {
				if (r.transferIndex >= r.transfers.size()) {
					r.restoreStage = 0;
					r.stage = 4;
					return;
				}
				var tr = r.transfers.get(r.transferIndex);
				Status s = r.drive("handover-deposit-" + r.transferIndex, () -> Containers.deposit(tr.getKey(), tr.getValue()));
				if (s == Status.RUNNING) return;
				if (s == Status.FAILED) {
					if (!tr.getKey().equals(t.dumpChest)) r.transfers.add(new java.util.AbstractMap.SimpleEntry<>(t.dumpChest, tr.getValue()));
					else r.warn("handover: dump chest full, the account keeps some blocks", tr.getValue());
				}
				r.transferIndex++;
			}
			case 4 -> {
				if (EndPhase.restore(r)) r.stage = 5;
			}
			default -> r.machine.handoverDone(r, null);
		}
	}

	/** The task's map (unlocked, or the locked copy not delivered yet) still in the inventory, or null. */
	private static Integer carriedMap(TaskRecord rec) {
		if (rec.productMapId != null && MapView.slotsWith(rec.productMapId).length > 0) return rec.productMapId;
		if (rec.mapId != null && MapView.slotsWith(rec.mapId).length > 0) return rec.mapId;
		return null;
	}
}
