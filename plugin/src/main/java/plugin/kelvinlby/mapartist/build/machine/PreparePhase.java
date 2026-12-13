package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.Activity.Status;
import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.Yard;
import plugin.kelvinlby.mapartist.build.control.ControlLock;
import plugin.kelvinlby.mapartist.build.control.ModuleGuard;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/** VALIDATE and PREPARE (build-state-machine.md §1, §4.1): LOCK_CONTROL .. CREATE_MAP. Every step is idempotent. */
final class PreparePhase {
	static final String MAP = "minecraft:map", GLASS_PANE = "minecraft:glass_pane", TOTEM = "minecraft:totem_of_undying";
	/** How far (horizontally) from the dump chest an account taking over a task may be: it walks the rest. */
	static final double NEAR_PLATFORM = 160;

	private PreparePhase() {}

	static void tick(Run r) {
		switch (r.record.state) {
			case VALIDATE -> validate(r);
			case LOCK_CONTROL -> lockControl(r);
			case GUARD_MODULES -> {
				r.record.savedModules = ModuleGuard.apply(r.record.savedModules);
				r.go(State.DUMP_INVENTORY);
			}
			case DUMP_INVENTORY -> kit(r, "dump", () -> r.services().dumpInventory(), State.EQUIP, true);
			case EQUIP -> kit(r, "equip", () -> r.services().equip(), State.SURVEY, false);
			case SURVEY -> survey(r);
			case FETCH_MAP -> fetchMap(r);
			case PLAN -> plan(r);
			case CREATE_MAP -> createMap(r);
			default -> { }
		}
	}

	// ------------------------------------------------------------------ VALIDATE

	private static void validate(Run r) {
		BuildTask t = r.record.task;
		List<String> problems = check(t);
		if (!problems.isEmpty()) {
			r.fail("invalid task: " + String.join("; ", problems));
			return;
		}
		if (r.record.mapId != null || r.record.productMapId != null) {
			// a task resumed by another account (account swap): that account logs in wherever it last was. Wait for
			// it to be brought to the platform instead of failing a half-built map (rechecked every 30 s).
			if (!Game.overworld() || t.dumpChest == null
				|| Math.hypot(Game.x() - t.dumpChest.getX(), Game.z() - t.dumpChest.getZ()) > NEAR_PLATFORM) {
				r.pause("account away from the platform", null);
				return;
			}
		} else if (!Game.overworld()) {
			r.fail("the bot is not in the overworld");
			return;
		}
		try {
			r.planner();
		} catch (IllegalArgumentException e) {
			r.fail("invalid blueprint: " + e.getMessage());
			return;
		}
		if (t.spawnPoint != null && t.dumpChest != null && dist(t.spawnPoint, t.dumpChest) > 50)
			r.warn("spawn point is far from the stations: a death can lose the map", Map.of("distance", (int) dist(t.spawnPoint, t.dumpChest)));
		r.go(State.LOCK_CONTROL);
	}

	/** The §1 input checks; empty when fine. */
	static List<String> check(BuildTask t) {
		List<String> p = new ArrayList<>();
		byte[] bp;
		try {
			bp = t.blueprintBytes();
		} catch (IllegalArgumentException e) {
			p.add(e.getMessage());
			return p;
		}
		p.addAll(BuildPlanner.validate(bp, t.palette));
		for (Map.Entry<Integer, String> e : t.palette.entrySet()) {
			Integer mc = WorldView.mapColor(e.getValue());
			if (mc == null || mc.intValue() != e.getKey()) p.add("palette " + e.getKey() + " -> " + e.getValue() + " gives color " + mc);
		}
		Integer fc = WorldView.mapColor(t.filler);
		if (fc == null || fc == 0) p.add("filler " + t.filler + " has no map color");
		if (t.chestSpots.isEmpty()) p.add("no restock chests configured");
		if (t.dumpChest == null) p.add("dumpChest missing");
		if (t.foodChest == null) p.add("foodChest missing");
		if (t.productChest == null) p.add("productChest missing");
		if (t.cartographyTable == null) p.add("cartographyTable missing");
		if (t.settings.shulkers != 0) p.add("settings.shulkers is not implemented: must be 0");
		Cell cell = t.cell();
		Map<String, BlockPos> stations = new LinkedHashMap<>();
		for (BlockPos pos : t.chestSpots) stations.put("restock chest at " + pos.toShortString(), pos);
		stations.put("dumpChest", t.dumpChest);
		stations.put("foodChest", t.foodChest);
		stations.put("productChest", t.productChest);
		stations.put("cartographyTable", t.cartographyTable);
		stations.put("anvil", t.anvil);
		stations.put("xpBath", t.xpBath);
		for (Map.Entry<String, BlockPos> e : stations.entrySet()) {
			BlockPos pos = e.getValue();
			if (pos == null) continue;
			if (cell.sampled(pos.getX(), pos.getZ())) p.add(e.getKey() + " is inside the sampled area");
			else if (pos.getX() == cell.centerX() && cell.pixelY(pos.getZ()) >= -1 && cell.pixelY(pos.getZ()) < 256)
				p.add(e.getKey() + " is on the lane");
		}
		return p;
	}

	private static double dist(BlockPos a, BlockPos b) {
		double dx = a.getX() - b.getX(), dz = a.getZ() - b.getZ();
		return Math.sqrt(dx * dx + dz * dz);
	}

	// ------------------------------------------------------------------ PREPARE

	private static void lockControl(Run r) {
		if (r.stage == 0) {
			ControlLock.lock(r.record.task.taskId);
			r.record.controlLocked = true;
			r.save();
			r.stage = 1;
		}
		if (ControlLock.noController()) r.go(State.GUARD_MODULES);
		else if (r.stageTicks == 200) LOG.warn("MapArtist: a controller is still connected 10 s after the lock");
	}

	/** DUMP_INVENTORY / EQUIP: run the service layer's activity. */
	private static void kit(Run r, String key, java.util.function.Supplier<Activity> make, State next, boolean failOnError) {
		Status s = r.drive(key, make);
		if (s == Status.DONE) r.go(next);
		else if (s == Status.FAILED) {
			Activity a = r.finished;
			// EQUIP: no pickaxe / totem / food -> supply pause; DUMP_INVENTORY: dump chest full -> FAILED (§4.1)
			if (a.missingItem() != null && !failOnError) r.pause("supply: " + a.missingItem(), a.missingItem());
			else r.fail(key + ": " + a.failure());
		}
	}

	private static void fetchMap(Run r) {
		TaskRecord rec = r.record;
		if (rec.productMapId != null && MapView.slotsWith(rec.productMapId).length == 0) {
			r.go(State.CLEANUP); // locked and delivered before an account swap
			return;
		}
		if (rec.mapId != null && rec.mapHandedOver && MapView.slotsWith(rec.mapId).length == 0) {
			// an account swap put the task's map in the product chest: take that one, not an empty map
			Status s = r.drive("fetch-task-map", () -> Containers.takeMap(rec.task.productChest, rec.mapId, Inventory.MAP));
			if (s == Status.RUNNING) return;
			if (MapView.slotsWith(rec.mapId).length > 0) {
				rec.mapHandedOver = false;
				r.save();
				r.go(State.PLAN);
			} else {
				r.pause("task map not in the product chest" + (s == Status.FAILED ? " (" + r.finished.failure() + ")" : ""), null);
			}
			return;
		}
		if (rec.mapId != null && rec.mapHandedOver) {
			rec.mapHandedOver = false;
			r.save();
		}
		if (r.record.mapId != null || Game.emptyMaps(Inventory.MAP) > 0) {
			r.go(State.PLAN);
			return;
		}
		BlockPos chest = r.record.task.restockChests.get(MAP);
		if (chest == null) {
			r.pause("supply: " + MAP, MAP); // no chest holds one: the survey after the pause finds it in any of them
			return;
		}
		Status s = r.drive("fetch-map", () -> Containers.take(chest, MAP::equals, slot -> 0, 1, Inventory.MAP));
		if (s == Status.DONE) {
			if (Game.emptyMaps(Inventory.MAP) > 0) r.go(State.PLAN);
			else r.pause("supply: " + MAP, MAP);
		} else if (s == Status.FAILED) {
			Activity a = r.finished;
			if (a.missingItem() != null) r.pause("supply: " + a.missingItem(), a.missingItem());
			else r.pause("supply: " + MAP + " (" + a.failure() + ")", MAP); // take() names no missing item
		}
	}

	/**
	 * SURVEY: read every restock chest spot (the config's list; a spot that is loaded and holds no container is skipped),
	 * then take each key (palette value, filler, map, glass pane) from the chest holding the most of it ({@link Yard#assign}).
	 * Runs when a task starts and again on resuming from a supply pause, so the operator may put a block in any chest.
	 */
	private static void survey(Run r) {
		BuildTask t = r.record.task;
		switch (r.stage) {
			case 0 -> {
				r.transfers = new ArrayList<>();
				for (BlockPos pos : t.chestSpots) {
					String b = WorldView.block(pos);
					if (b != null && !container(b)) continue;
					r.transfers.add(new AbstractMap.SimpleEntry<>(pos, Map.of()));
				}
				r.transfers = new ArrayList<>(Game.tour(r.transfers));
				r.transferIndex = 0;
				r.record.chests.clear();
				r.chestStock.clear();
				r.stage = 1;
			}
			case 1 -> {
				if (r.transferIndex >= r.transfers.size()) {
					r.stage = 2;
					return;
				}
				BlockPos chest = r.transfers.get(r.transferIndex).getKey();
				Status s = r.drive("survey-" + r.transferIndex, () -> Containers.peek(chest));
				if (s == Status.RUNNING) return;
				if (s == Status.DONE) recordContents(r, chest, ((Containers.Result) r.finished).contents());
				else LOG.info("MapArtist: restock chest spot {} not read: {}", chest.toShortString(), r.finished.failure());
				r.transferIndex++;
			}
			default -> {
				Set<String> keys = new LinkedHashSet<>(List.of(t.filler, MAP, GLASS_PANE));
				keys.addAll(new java.util.TreeMap<>(t.palette).values());
				t.restockChests = Yard.assign(keys, r.record.chests);
				LOG.info("MapArtist: survey read {} restock chests; chests for {} of {} keys", r.record.chests.size(),
					t.restockChests.size(), keys.size());
				State next = r.record.afterSurvey != null ? r.record.afterSurvey : State.FETCH_MAP;
				r.record.afterSurvey = null;
				r.go(next);
			}
		}
	}

	/** A block a restock chest may be: a chest, trapped chest, barrel or shulker box. */
	private static boolean container(String block) {
		return block.endsWith("chest") || block.endsWith("barrel") || block.endsWith("shulker_box");
	}

	/** PLAN: the planner, then the up-front stock check against the restock chests (read at SURVEY) and supply requests. */
	private static void plan(Run r) {
		BuildPlanner planner = r.planner();
		BuildTask t = r.record.task;
		switch (r.stage) {
			case 0 -> {
				// the restock chests were read at SURVEY: only the dump chest's tools and totems are left to count
				r.transfers = new ArrayList<>();
				r.transfers.add(new AbstractMap.SimpleEntry<>(t.dumpChest, Map.of()));
				r.transferIndex = 0;
				r.stage = 1;
			}
			case 1 -> {
				if (r.transferIndex >= r.transfers.size()) {
					r.stage = 2;
					return;
				}
				BlockPos chest = r.transfers.get(r.transferIndex).getKey();
				Status s = r.drive("peek-" + r.transferIndex, () -> Containers.peek(chest));
				if (s == Status.RUNNING) return;
				if (s == Status.DONE) recordContents(r, chest, ((Containers.Result) r.finished).contents());
				else r.warn("could not read a chest at PLAN", Map.of("chest", chest.toString(), "why", String.valueOf(r.finished.failure())));
				r.transferIndex++;
			}
			default -> {
				Map<String, Integer> shortfall = new LinkedHashMap<>();
				Map<String, Integer> carried = Inventory.blocks();
				for (Map.Entry<String, Integer> e : planner.peakStock().entrySet()) {
					// a key no chest holds counts as none in stock: the operator may put it into any restock chest
					int inChest = r.chestStock.getOrDefault(e.getKey(), 0);
					int have = inChest + carried.getOrDefault(e.getKey(), 0);
					if (have < e.getValue()) shortfall.put(e.getKey(), e.getValue() - have + 32);
				}
				if (r.dumpTotems >= 0 && r.dumpTotems + (Inventory.totemInOffhand() ? 1 : 0) < 2) shortfall.put(TOTEM, 2);
				if (r.dumpPickaxes >= 0 && r.dumpPickaxes + (Inventory.toolDurability() >= 0 ? 1 : 0) < 2)
					shortfall.put("minecraft:diamond_pickaxe", 1);
				if (!shortfall.isEmpty()) {
					r.ctx().reporter.supply(shortfall);
					r.lastSupply = shortfall;
				}
				r.go(State.CREATE_MAP);
			}
		}
	}

	/**
	 * Contents of a chest just read: a restock chest's are kept (TaskRecord.chests) and chestStock is the sum of every
	 * restock chest's, by key; the dump chest's tools and totems are counted.
	 */
	static void recordContents(Run r, BlockPos chest, Map<String, Integer> contents) {
		if (contents == null) return;
		BuildTask t = r.record.task;
		if (t.chestSpots.contains(chest)) {
			r.record.chests.removeIf(c -> c.pos.equals(chest));
			r.record.chests.add(new TaskRecord.ChestRead(chest, contents));
			r.chestStock.clear();
			for (TaskRecord.ChestRead c : r.record.chests) c.items.forEach((k, n) -> r.chestStock.merge(k, n, Integer::sum));
		}
		if (chest.equals(t.dumpChest)) {
			r.dumpTotems = contents.getOrDefault(TOTEM, 0);
			int picks = 0;
			for (Map.Entry<String, Integer> e : contents.entrySet()) if (e.getKey().endsWith("_pickaxe")) picks += e.getValue();
			r.dumpPickaxes = picks;
		}
	}

	/**
	 * CREATE_MAP: on the lane's first standing block inside the cell, select hotbar 8 holding exactly one empty map, use
	 * it, deselect at once, record the new map id and wait for its data.
	 */
	/** A slot 9..44 other than hotbar 8 holding a filled map, or -1. */
	private static int filledMapSlot() {
		for (int s = Inventory.MAIN_START; s < Inventory.OFFHAND; s++) if (s != Inventory.MAP && MapView.mapIdIn(s) != null) return s;
		return -1;
	}

	private static void createMap(Run r) {
		TaskRecord rec = r.record;
		Cell cell = rec.task.cell();
		if (rec.mapId != null && r.stage < 4) r.stage = 4;
		switch (r.stage) {
			case 0 -> {
				List<Trip> trips = r.planner().trips();
				int k0 = Math.max(0, Math.min(127, trips.isEmpty() ? 0 : trips.get(0).firstRow()));
				Status s = r.drive("create-walk", () -> new WalkStep(MapArtistPlugin.WALKER, cell.centerX(), null, cell.blockZ(k0), WalkStep.HOLD));
				if (s == Status.DONE) {
					r.walkFails = 0;
					r.stage = 1;
				} else if (s == Status.FAILED && ++r.walkFails >= 3) {
					r.walkFails = 0;
					r.pause("cannot reach the lane: " + r.finished.failure(), null);
				}
			}
			case 1 -> {
				int x = (int) Math.floor(Game.x()), z = (int) Math.floor(Game.z());
				if (!Game.overworld() || !cell.inside(x, z) || Game.teleportPending()) {
					// the map would bind to another cell
					LOG.warn("MapArtist: not inside the cell for CREATE_MAP ({}, {}), walking again", x, z);
					r.stage = 0;
					return;
				}
				// A stack of empty maps works too: with more than one, the filled map lands in another slot and stage 3
				// swaps it into hotbar 8; the leftover empty maps go back to their chest afterwards. (Splitting a stack
				// needs cursor clicks, which ZenithProxy cannot predict: see Containers.key.)
				if (Game.emptyMaps(Inventory.MAP) == 0) {
					r.go(State.FETCH_MAP);
					return;
				}
				r.stage = 2;
				r.stageTicks = 0;
			}
			case 2 -> {
				r.createMapUse = true;
				Game.select(r.machine, 8, Walker.INVENTORY_PRIORITY);
				if (Game.selected() == 8) {
					Game.useHeldItem(r.machine);
					r.stage = 3;
					r.stageTicks = 0;
				} else if (r.stageTicks > 100) {
					r.createMapUse = false;
					r.pause("could not select the map", null);
				}
			}
			case 3 -> {
				Integer id = MapView.mapIdIn(Inventory.MAP);
				if (id == null && filledMapSlot() >= 0) {
					// made from a stack: the filled map is elsewhere. Never use the stack again (a second map).
					r.createMapUse = false;
					Game.deselectMap(r.machine);
					Status s = r.drive("create-arrange", Containers::arrange);
					if (s == Status.FAILED) r.pause("cannot move the new map to hotbar 8: " + r.finished.failure(), null);
					return;
				}
				if (id != null) {
					r.createMapUse = false;
					Game.deselectMap(r.machine);
					rec.mapId = id;
					rec.tripIndex = 0;
					rec.loadIndex = 0;
					rec.holdRow = -1;
					rec.verifiedTrips.clear();
					r.save();
					LOG.info("MapArtist: created map {}", id);
					r.stage = 4;
					r.stageTicks = 0;
					return;
				}
				if (r.stageTicks % 20 == 0 && Game.selected() == 8 && filledMapSlot() < 0) Game.useHeldItem(r.machine);
				if (r.stageTicks > 100) {
					r.createMapUse = false;
					Game.deselectMap(r.machine);
					r.pause("using the empty map gave no filled map", null);
				}
			}
			default -> {
				Game.deselectMap(r.machine);
				if (Inventory.count(MAP) > 0) {
					BlockPos chest = rec.task.restockChests.get(MAP);
					Status s = r.drive("create-extra", () -> Containers.depositAll(chest, MAP::equals));
					if (s == Status.FAILED) {
						r.warn("could not put back the extra empty maps: " + r.finished.failure(), Map.of());
						r.stage = 5;
					}
					if (r.stage != 5) return;
				}
				if (MapView.complete(rec.mapId)) {
					r.clearTrip();
					r.go(State.NEXT_TRIP);
				} else if (r.stageTicks > 400) {
					r.warn("no complete map data 20 s after CREATE_MAP; continuing", Map.of("mapId", rec.mapId));
					r.clearTrip();
					r.go(State.NEXT_TRIP);
				}
			}
		}
	}
}
