package plugin.kelvinlby.mapartist.build.machine;

import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.Activity.Status;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.Cell;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.Yard;
import plugin.kelvinlby.mapartist.build.edit.Audit;
import plugin.kelvinlby.mapartist.build.edit.Collector;
import plugin.kelvinlby.mapartist.build.edit.ColumnEditor;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Drops;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.plan.BuildPlanner;
import plugin.kelvinlby.mapartist.build.plan.ColumnEdit;
import plugin.kelvinlby.mapartist.build.plan.ColumnReq;
import plugin.kelvinlby.mapartist.build.plan.Load;
import plugin.kelvinlby.mapartist.build.plan.MapGeometry;
import plugin.kelvinlby.mapartist.build.plan.Surface;
import plugin.kelvinlby.mapartist.build.plan.SurfaceView;
import plugin.kelvinlby.mapartist.build.plan.Trip;
import plugin.kelvinlby.mapartist.build.service.ServiceLayer;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/** The trip loop of BUILD (build-state-machine.md §5.2-§5.4): NEXT_TRIP .. AUDIT, then TO_LANE. */
final class BuildPhase {
	/** Supply look-ahead (§6.2): trips of demand checked at each RESTOCK. */
	private static final int LOOK_AHEAD = 4;
	/** AUDIT rounds per load before the machine moves on (Audit itself gives a column up after 3). */
	private static final int MAX_AUDIT_ROUNDS = 6;
	/** Depot needs handled at one SERVICE_STOP before the load goes on anyway (a need that never clears). */
	private static final int MAX_DEPOT_NEEDS = 10;
	/** Rounds of clearing columns for drops out of reach per load (each round brings the drops at least a block lower). */
	private static final int MAX_UNCOVER_ROUNDS = 4;

	private BuildPhase() {}

	static void tick(Run r) {
		switch (r.record.state) {
			case NEXT_TRIP -> nextTrip(r);
			case SERVICE_STOP -> serviceStop(r);
			case RESTOCK -> restock(r);
			case TO_BAND -> toBand(r);
			case EDIT -> edit(r);
			case COLLECT -> collect(r);
			case AUDIT -> audit(r);
			case TO_LANE -> toLane(r);
			default -> { }
		}
	}

	// ------------------------------------------------------------------ NEXT_TRIP

	private static void nextTrip(Run r) {
		TaskRecord rec = r.record;
		BuildPlanner planner = r.planner();
		List<Trip> trips = planner.trips();
		if (rec.tripIndex == trips.size() && rec.task.settings.cleanup == BuildSettings.Cleanup.RECOVER) {
			startRecovery(r);
			return;
		}
		if (rec.tripIndex >= trips.size()) {
			r.go(State.FINAL_VERIFY);
			return;
		}
		Trip trip = trips.get(rec.tripIndex);
		BuildContext ctx = r.ctx();
		r.clearTrip();
		r.remainingDemand = planner.demand(trip.index(), trips.size() - trip.index());
		groundColor(r, planner);
		SurfaceView view = view(r);
		r.req = planner.requirements(trip, view);
		observe(r, null);
		List<Integer> recycle = switch (rec.task.settings.recycle) {
			case NONE -> List.of();
			case ALL -> planner.dyingColumns(trip, view, rec::standing);
			case SCARCE -> planner.scarce(trip, planner.dyingColumns(trip, view), view, stock(r));
		};
		r.loads = planner.loads(trip, r.req, recycle, view, Inventory.blocks());
		keepBand(r);
		LOG.info("MapArtist: trip {}/{} rows {}..{}: {} loads, {} recycled columns", trip.index() + 1, trips.size(),
			trip.firstRow(), trip.lastRow(), r.loads.size(), recycle.size());
		if (rec.holdRow >= 0 || r.loads.isEmpty()) {
			// loads done before a resume (or nothing to edit): hold the trip's rows (again)
			rec.holdRow = trip.firstRow();
			r.go(State.TO_LANE);
			return;
		}
		rec.loadIndex = Math.min(Math.max(0, rec.loadIndex), r.loads.size() - 1);
		startLoad(r, r.loads.get(rec.loadIndex));
	}

	/**
	 * Tells the walker which blocks are the trip's own work, so walks go round them instead of digging through (grass
	 * mines in a tick with the kit's shovel, so a path through the band cost nothing, and every block dug out had to be
	 * placed again before its drop was collected: loads ran out of grass). Kept: for each required column, the block at
	 * its wanted surface, and on the ground every block from the hole level up to it.
	 */
	static void keepBand(Run r) {
		Cell cell = r.record.task.cell();
		Map<Long, Integer> tops = new HashMap<>();
		if (r.req != null)
			for (var e : r.req.entrySet()) {
				int k = e.getKey();
				long xz = xz(cell.blockX(MapGeometry.px(k)), cell.blockZ(MapGeometry.py(k)));
				tops.put(xz, cell.surfaceY(e.getValue().level()));
			}
		boolean air = cell.airplace();
		int low = cell.surfaceY(0);
		Map<Long, Integer> snapshot = Map.copyOf(tops);
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.keep = snapshot.isEmpty() ? null : (x, y, z) -> {
			Integer top = snapshot.get(xz(x, z));
			return top != null && (air ? y == top : y >= low && y <= top);
		};
		// the trip's columns are every column its pixels depend on (each chain with its north reference): container walks
		// place nowhere in them and put back what they dig out of them (DugMender)
		r.passColumns = snapshot.isEmpty() ? null : java.util.Set.copyOf(snapshot.keySet());
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.noPlace = snapshot.isEmpty() ? null : (x, y, z) -> snapshot.containsKey(xz(x, z));
		synchronized (r.dug) {
			r.dug.clear(); // last trip's columns no longer matter
		}
	}

	/** A block column (x, z) packed into one long. */
	static long xz(int x, int z) {
		return ((long) x << 32) | (z & 0xffffffffL);
	}

	/** {@link Load#index()} of the recovery pass's last stop: everything carried goes back into the chests. */
	static final int FINAL_DEPOSIT = -2;

	/**
	 * The recovery pass (cleanup {@code RECOVER}, §5.8), once every trip is held: every column the build touched that
	 * still holds a placed block (the last trips' bands, dead columns left out of reach, blocks sunk into the ground) is
	 * mined back in loads like a trip's dead columns, its drops collected, and at the end everything carried goes back
	 * into its chest. No standing row follows, so it cannot touch the map. It is derived from the world and the record's
	 * {@code standing} columns, so a resume simply runs it again.
	 */
	private static void startRecovery(Run r) {
		TaskRecord rec = r.record;
		BuildPlanner planner = r.planner();
		BuildContext ctx = r.ctx();
		r.clearTrip();
		rec.holdRow = -1;
		r.remainingDemand = Map.of();
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.keep = null; // every block comes out now
		plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner.noPlace = null; // no hold follows: no pixel to protect
		r.passColumns = null;
		synchronized (r.dug) {
			r.dug.clear();
		}
		observe(r, null);
		SurfaceView view = view(r);
		List<Integer> left = planner.leftStanding(view, rec::standing);
		Trip last = planner.trips().getLast();
		r.loads = left.isEmpty() ? List.of()
			: planner.loads(new Trip(planner.trips().size(), last.lastRow(), last.lastRow()), Map.of(), left, view, Inventory.blocks());
		LOG.info("MapArtist: recovery round {}: {} columns still hold blocks, {} loads, {} stray blocks recorded", r.recoveryRounds + 1,
			left.size(), r.loads.size(), rec.strays.size());
		if (rec.loadIndex >= 0 && rec.loadIndex < r.loads.size()) {
			startLoad(r, r.loads.get(rec.loadIndex));
		} else {
			afterColumns(r);
		}
	}

	/** Rounds of column loads in the recovery pass: a column one round could not reach is tried again from new stands. */
	private static final int MAX_RECOVERY_ROUNDS = 3;
	/** {@link Load#index()} of the recovery pass's stray phase. */
	static final int STRAYS = -3;

	/** After the map's columns: the stray blocks placed outside them (once), then the final deposit. */
	private static void afterColumns(Run r) {
		List<BlockPos> strays;
		synchronized (r.record) {
			strays = List.copyOf(r.record.strays);
		}
		if (r.straysDone || strays.isEmpty()) {
			finalDeposit(r);
			return;
		}
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos p : strays) {
			minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
			minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
			minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
		}
		r.strayBox = new BlockPos[] {new BlockPos(minX - 4, minY - 2, minZ - 4), new BlockPos(maxX + 4, maxY + 3, maxZ + 4)};
		LOG.info("MapArtist: recovery: {} stray blocks outside the map to take back", strays.size());
		r.clearTrip();
		r.strayPhase = true;
		r.load = new Load(STRAYS, List.of(), Map.of(), MapGeometry.PX, 0);
		r.pending = null;
		r.go(State.EDIT);
	}

	private static void finalDeposit(Run r) {
		startLoad(r, new Load(FINAL_DEPOSIT, List.of(), Map.of(), MapGeometry.PX, 0));
	}

	private static boolean recovering(Run r) {
		return r.record.tripIndex == r.planner().trips().size();
	}

	private static void startLoad(Run r, Load load) {
		r.load = load;
		r.loadStocked = false;
		r.pending = null;
		r.audit = null;
		r.auditRounds = 0;
		r.editFailures = 0;
		r.depotNeed = null;
		r.depotHandled = 0;
		r.depotCollected = false;
		r.go(State.SERVICE_STOP);
	}

	/** Known stock per item: last seen chest contents plus what is carried (for recycling and the surplus test). */
	static Map<String, Integer> stock(Run r) {
		Map<String, Integer> out = new HashMap<>(r.chestStock);
		Inventory.blocks().forEach((k, v) -> out.merge(k, v, Integer::sum));
		return out;
	}

	// ------------------------------------------------------------------ SERVICE_STOP

	private static void serviceStop(Run r) {
		ServiceLayer services = r.services();
		if (r.stage == 0 && r.activity() == null && dropsBeforeDepot(r, Drops.lifetimeMillis() / 3)) return;
		if (r.stage == 0) {
			services.planAhead(minesEstimate(r, r.load), metersEstimate(r, r.load));
			r.depotHandled = 0;
			r.stage = 1;
		}
		if (r.activity() == null) {
			r.depotNeed = r.depotHandled < MAX_DEPOT_NEEDS ? services.due(ServiceLayer.At.DEPOT) : null;
			if (r.depotNeed == null) {
				r.go(State.RESTOCK);
				return;
			}
			r.depotHandled++;
		}
		Status s = r.drive("depot-" + r.depotNeed.kind(), () -> services.handle(r.depotNeed));
		if (s == Status.FAILED) {
			Activity a = r.finished;
			if (a.missingItem() != null) r.pause("supply: " + a.missingItem(), a.missingItem());
			else r.pause(r.depotNeed.kind() + ": " + a.failure(), null);
		}
	}

	private static int minesEstimate(Run r, Load load) {
		if (load == null) return 0;
		int n = 0;
		for (ColumnEdit e : load.edits()) {
			Surface s = r.ctx().world.at(MapGeometry.px(e.key()), MapGeometry.py(e.key()));
			if (s == null) continue;
			int want = e.dead() ? 1 : e.want().level();
			n += Math.max(0, s.level() - want);
			if (!e.dead() && s.level() >= want && !e.want().any() && s.color() != e.want().color()) n++;
		}
		return n;
	}

	private static double metersEstimate(Run r, Load load) {
		if (load == null) return 0;
		Cell cell = r.record.task.cell();
		double dx = cell.blockX(load.approachPx()) - Game.x(), dz = cell.blockZ(load.approachPy()) - Game.z();
		return 2 * Math.sqrt(dx * dx + dz * dz) + 2 * load.edits().size();
	}

	/** Tells the planner the untouched ground's color, read under the bot (it stands on the ground at the depot). */
	private static void groundColor(Run r, BuildPlanner planner) {
		var cell = r.record.task.cell();
		if (cell.airplace()) return; // the floor is untouched: unseen columns are empty
		var s = r.ctx().world.at(cell.pixelX((int) Math.floor(Game.x())), cell.pixelY((int) Math.floor(Game.z())));
		if (s != null && s.level() == BuildPlanner.GROUND && s.color() > 0) planner.groundColor(s.color());
	}

	// ------------------------------------------------------------------ RESTOCK

	/**
	 * Deposit everything but the load's colors and one stack each of filler and dirt (the planner's withdrawal assumes
	 * that), by type into the restock chests (dump chest for items without one); withdraw the load's items; ask for
	 * supply when the next trips' demand is above the known stock.
	 */
	private static void restock(Run r) {
		BuildTask t = r.record.task;
		switch (r.stage) {
			case 0 -> {
				Set<String> keep = loadItems(r);
				// of a color the load places, keep what its columns can use (one block each) plus a margin: blocks mined
				// back from recycled columns would otherwise fill the slots the load's other colors need
				Map<String, Integer> gross = grossColors(r);
				Map<BlockPos, Map<String, Integer>> byChest = new LinkedHashMap<>();
				for (Map.Entry<String, Integer> e : Inventory.blocks().entrySet()) {
					String item = e.getKey();
					int carried = e.getValue(), keepN;
					if (keep.contains(item)) keepN = gross.getOrDefault(item, 0) + BuildPlanner.STACK / 4
						+ r.load.withdraw().getOrDefault(item, 0);
					else if (r.load.index() == FINAL_DEPOSIT) keepN = 0; // the build is over: every block goes back
					else if (item.equals(t.filler) || item.equals(BuildPlanner.DIRT)) keepN = BuildPlanner.STACK;
					else keepN = 0;
					if (carried <= keepN) continue;
					BlockPos chest = t.restockChests.getOrDefault(item, t.dumpChest);
					byChest.computeIfAbsent(chest, c -> new LinkedHashMap<>()).put(item, carried - keepN);
				}
				r.transfers = new ArrayList<>(Game.tour(byChest.entrySet()));
				r.transferIndex = 0;
				r.stage = 1;
			}
			case 1 -> {
				if (r.transferIndex >= r.transfers.size()) {
					if (r.load.index() == FINAL_DEPOSIT) {
						// recovery done: on to FINAL_VERIFY
						r.record.tripIndex = r.planner().trips().size() + 1;
						r.record.loadIndex = 0;
						r.clearTrip();
						r.go(State.NEXT_TRIP);
						return;
					}
					r.stage = 2;
					return;
				}
				var tr = r.transfers.get(r.transferIndex);
				Status s = r.drive("deposit-" + r.transferIndex, () -> Containers.deposit(tr.getKey(), tr.getValue()));
				if (s == Status.RUNNING) return;
				if (s == Status.DONE) {
					PreparePhase.recordContents(r, tr.getKey(), ((Containers.Result) r.finished).contents());
				} else if (!tr.getKey().equals(t.dumpChest)) {
					r.warn("restock chest full: depositing into the dump chest", Map.of("items", tr.getValue()));
					r.transfers.add(new AbstractMap.SimpleEntry<>(t.dumpChest, tr.getValue()));
				} else {
					r.warn("dump chest full: keeping the items", tr.getValue());
				}
				r.transferIndex++;
			}
			case 2 -> {
				// Load.withdraw is already net of what the bot carries: take it as is, once per load; a later RESTOCK of
				// the same load (an edit ran out) only takes the extra items
				Map<String, Integer> want = new LinkedHashMap<>(r.loadStocked ? Map.of() : r.load.withdraw());
				r.extraWithdraw.forEach((k, v) -> want.merge(k, v, Integer::sum));
				if (!r.loadStocked) topUpColors(r, want);
				Map<BlockPos, Map<String, Integer>> byChest = new LinkedHashMap<>();
				for (Map.Entry<String, Integer> e : want.entrySet()) {
					int need = e.getValue();
					if (need <= 0) continue;
					BlockPos chest = t.restockChests.get(e.getKey());
					if (chest == null) chest = Yard.another(e.getKey(), null, r.record.chests);
					if (chest == null) {
						if (r.load.withdraw().getOrDefault(e.getKey(), 0) > 0 || r.extraWithdraw.containsKey(e.getKey())) {
							// no chest holds it: wait for supply (the survey after the pause finds it in any restock chest)
							r.pause("supply: " + e.getKey(), e.getKey());
							return;
						}
						continue;
					}
					t.restockChests.put(e.getKey(), chest);
					byChest.computeIfAbsent(chest, c -> new LinkedHashMap<>()).put(e.getKey(), need);
				}
				r.transfers = new ArrayList<>(Game.tour(byChest.entrySet()));
				r.transferIndex = 0;
				r.stage = 3;
			}
			case 3 -> {
				if (r.transferIndex >= r.transfers.size()) {
					r.extraWithdraw.clear();
					r.loadStocked = true;
					r.stage = 4;
					return;
				}
				var tr = r.transfers.get(r.transferIndex);
				Status s = r.drive("withdraw-" + r.transferIndex, () -> Containers.withdraw(tr.getKey(), tr.getValue()));
				if (s == Status.RUNNING) return;
				Activity a = r.finished;
				if (a instanceof Containers.Result res) PreparePhase.recordContents(r, tr.getKey(), res.contents());
				if (s == Status.FAILED) {
					String missing = a.missingItem();
					BlockPos other = missing == null ? null : Yard.another(missing, tr.getKey(), r.record.chests);
					if (other != null) {
						// that chest ran dry; another one held it when last read: take it from there
						LOG.info("MapArtist: {} ran out in its chest; taking it from another restock chest", missing);
						t.restockChests.put(missing, other);
						r.save();
						r.stage = 2;
						return;
					}
					if (missing != null && (r.load.withdraw().getOrDefault(missing, 0) > 0 || r.extraWithdraw.containsKey(missing))) {
						// this load needs it (§6.2 restock chest empty): wait for supply
						r.pause("supply: " + missing, missing);
						return;
					}
					for (String item : tr.getValue().keySet()) {
						if (r.extraWithdraw.containsKey(item)) {
							// an edit stopped for want of it: going back to the band without it would only stop again
							r.pause("restock: " + a.failure(), null);
							return;
						}
					}
					r.warn("withdraw failed: " + a.failure(), tr.getValue());
				}
				r.transferIndex++;
			}
			default -> {
				Map<String, Integer> soon = r.planner().demand(r.record.tripIndex, LOOK_AHEAD);
				Map<String, Integer> shortfall = new LinkedHashMap<>();
				for (Map.Entry<String, Integer> e : soon.entrySet()) {
					int inChest = r.chestStock.getOrDefault(e.getKey(), 0); // every restock chest was read at SURVEY
					int have = inChest + Inventory.count(e.getKey());
					if (have < e.getValue()) shortfall.put(e.getKey(), e.getValue() - have + BuildPlanner.STACK);
				}
				if (!shortfall.isEmpty() && !shortfall.keySet().equals(r.lastSupply.keySet())) r.ctx().reporter.supply(shortfall);
				r.lastSupply = shortfall;
				r.depotCollected = false;
				Map<String, Integer> carried = new java.util.TreeMap<>();
				for (String item : loadItems(r)) carried.put(item, Inventory.count(item));
				LOG.info("MapArtist: load {} of trip {} stocked: carried {}, planned withdraw {}, load columns wanting {}",
					r.load.index(), r.record.tripIndex + 1, carried, r.load.withdraw(), grossColors(r));
				r.go(State.TO_BAND);
			}
		}
	}

	/**
	 * A net under the planner's withdrawal, which comes from a snapshot of the band that may be stale (taken out of view,
	 * or before a resume): every column of the load needs at most one block of its own color, so each color is topped up
	 * to the number of the load's columns wanting it (bounded by the chest), while the block slots allow.
	 */
	/** Per palette item, the load's columns that want its color (each needs at most one block of it). */
	private static Map<String, Integer> grossColors(Run r) {
		BuildTask t = r.record.task;
		Map<String, Integer> gross = new java.util.TreeMap<>();
		for (ColumnEdit e : r.load.edits()) {
			if (e.dead() || e.want().any()) continue;
			String item = t.palette.get(e.want().color());
			if (item != null) gross.merge(item, 1, Integer::sum);
		}
		return gross;
	}

	private static void topUpColors(Run r, Map<String, Integer> want) {
		Map<String, Integer> gross = grossColors(r);
		Map<String, Integer> after = new HashMap<>(Inventory.blocks());
		want.forEach((k, v) -> after.merge(k, v, Integer::sum));
		int slots = 0;
		for (int n : after.values()) slots += (n + BuildPlanner.STACK - 1) / BuildPlanner.STACK;
		for (Map.Entry<String, Integer> e : gross.entrySet()) {
			String item = e.getKey();
			int have = after.getOrDefault(item, 0), add = e.getValue() - have;
			Integer inChest = r.chestStock.get(item);
			if (inChest != null) add = Math.min(add, inChest - want.getOrDefault(item, 0));
			if (add <= 0) continue;
			int extraSlots = (have + add + BuildPlanner.STACK - 1) / BuildPlanner.STACK - (have + BuildPlanner.STACK - 1) / BuildPlanner.STACK;
			if (slots + extraSlots > BuildPlanner.BLOCK_SLOTS - 2) continue;
			slots += extraSlots;
			want.merge(item, add, Integer::sum);
		}
	}

	/** Items the current load places: its withdrawal and its colors. */
	private static Set<String> loadItems(Run r) {
		Set<String> out = new HashSet<>(r.load.withdraw().keySet());
		for (ColumnEdit e : r.load.edits())
			if (!e.dead() && !e.want().any()) {
				String item = r.record.task.palette.get(e.want().color());
				if (item != null) out.add(item);
			}
		out.addAll(r.extraWithdraw.keySet());
		return out;
	}

	// ------------------------------------------------------------------ TO_BAND, EDIT, COLLECT, AUDIT

	private static void toBand(Run r) {
		Cell cell = r.record.task.cell();
		Load load = r.load;
		Walker.Options options = r.walkFails == 0 ? WalkStep.HOLD : WalkStep.MINE;
		Status s = r.drive("to-band", () -> new WalkStep(MapArtistPlugin.WALKER, cell.blockX(load.approachPx()), null,
			cell.blockZ(load.approachPy()), options));
		if (s == Status.DONE) {
			r.walkFails = 0;
			r.go(State.EDIT);
		} else if (s == Status.FAILED && ++r.walkFails >= 3) {
			r.walkFails = 0;
			r.pause("cannot reach the band: " + r.finished.failure(), null);
		}
	}

	private static void edit(Run r) {
		if (r.strayPhase) {
			List<BlockPos> strays;
			synchronized (r.record) {
				strays = List.copyOf(r.record.strays);
			}
			Status s = r.drive("strays", () -> new plugin.kelvinlby.mapartist.build.edit.StrayMiner(r.ctx(), strays));
			if (s != Status.RUNNING) {
				r.save();
				r.go(State.COLLECT);
			}
			return;
		}
		if (r.pending == null) r.pending = r.load.edits();
		ServiceLayer services = r.services();
		if (r.atSafePoint() && dropsDue(r)) {
			// a drop has lain half the server's despawn time: collect now, then carry on with the load
			r.abortActivity(); // keeps the editor's remaining columns in r.pending
			r.collectThenEdit = true;
			r.go(State.COLLECT);
			return;
		}
		if (r.atSafePoint()) {
			var need = services.due(ServiceLayer.At.EDIT_GAP);
			if (need != null) {
				r.abortActivity(); // keeps the editor's remaining columns in r.pending
				r.serviceReentry = need.inPlace() ? State.EDIT : State.TO_BAND;
				r.service = services.handle(need);
				return;
			}
		}
		List<ColumnEdit> edits = r.pending;
		Status s = r.drive("edit", () -> new ColumnEditor(r.ctx(), edits).surplus(surplus(r)));
		if (s == Status.DONE) {
			r.pending = null;
			r.go(State.COLLECT);
		} else if (s == Status.FAILED) {
			Activity a = r.finished;
			if (a instanceof ColumnEditor ed) r.pending = ed.remaining();
			if (a.missingItem() != null && r.missingRuns.merge(a.missingItem(), 1, Integer::sum) >= 3) {
				// back to the depot for it twice this trip and still short: wait for supply instead of going round
				r.pause("supply: " + a.missingItem(), a.missingItem());
			} else if (a.missingItem() != null) {
				logShort(r, a.missingItem());
				r.extraWithdraw.merge(a.missingItem(), BuildPlanner.STACK, Integer::sum);
				// back to the depot, then the rest of the load; the drops lying here are taken first (the depot stop
				// takes minutes, which the oldest of them may not have)
				if (!dropsBeforeDepot(r, 0)) r.go(State.SERVICE_STOP);
			} else if (a.failure() != null && a.failure().contains("inventory full")) {
				r.go(State.SERVICE_STOP);
			} else if (++r.editFailures < 3) {
				r.go(State.TO_BAND);
			} else {
				r.pause("edit: " + a.failure(), null);
			}
		}
	}

	/**
	 * Logs a load that ran out of an item: what it planned to withdraw, how many of its columns still want the item's
	 * color, and what was left (to find where the plan and the game part ways).
	 */
	private static void logShort(Run r, String item) {
		int wanting = 0;
		Integer color = null;
		for (var e : r.record.task.palette.entrySet()) if (e.getValue().equals(item)) color = e.getKey();
		if (r.pending != null && color != null)
			for (ColumnEdit e : r.pending) if (!e.dead() && !e.want().any() && e.want().color() == color) wanting++;
		LOG.info("MapArtist: load {} of trip {} ran out of {}: planned withdraw {}, load columns wanting it {}, still to do {} of {} columns",
			r.load.index(), r.record.tripIndex + 1, item, r.load.withdraw().getOrDefault(item, 0), grossColors(r).getOrDefault(item, 0),
			wanting, r.pending == null ? 0 : r.pending.size());
	}

	/** §5.3: a color may be buried as a support only when chest plus carried stock is above its remaining demand plus a stack. */
	private static Predicate<String> surplus(Run r) {
		Map<String, Integer> demand = r.remainingDemand == null ? Map.of() : r.remainingDemand;
		return item -> {
			Integer inChest = r.chestStock.get(item);
			int have = (inChest == null ? 0 : inChest) + Inventory.count(item);
			return have > demand.getOrDefault(item, 0) + BuildPlanner.STACK;
		};
	}

	/**
	 * COLLECT after every load: every drop (nothing is left to despawn, whatever the plan still needs) in the whole
	 * trip's area plus a margin for drops that bounce, from the floor to above the top layer.
	 */
	/** Whether a drop in the trip's area has lain at least half the server's despawn time. */
	private static boolean dropsDue(Run r) {
		BlockPos[] box = tripBox(r);
		if (box == null) return false;
		long oldest = Drops.oldestMillis(box[0], box[1]);
		long life = Drops.lifetimeMillis();
		if (oldest < life / 2) return false;
		// collect as late as is safe: at 2/3 of the lifetime, less the time the collection itself takes (about 2 s a
		// drop), but never before half of it. Every break-off costs the collection walk plus the walk back to the load
		int drops = plugin.kelvinlby.mapartist.build.io.WorldView.drops(box[0], box[1]).size();
		long due = Math.max(life / 2, life * 2 / 3 - COLLECT_MILLIS_PER_DROP * drops);
		return oldest >= due;
	}

	/**
	 * Before a depot stop: when the trip's area holds a tracked drop at least {@code minAge} old (in view or not) and
	 * there is room for it, COLLECT first and come back to SERVICE_STOP; once per depot stop. True when it went.
	 */
	private static boolean dropsBeforeDepot(Run r, long minAge) {
		if (r.depotCollected || Inventory.freeBlockSlots() == 0) return false;
		BlockPos[] box = tripBox(r);
		if (box == null) return false;
		long oldest = Drops.oldestMillis(box[0], box[1]);
		if (oldest <= 0 || oldest < minAge) return false;
		r.depotCollected = true;
		r.collectThenDepot = true;
		r.collectThenEdit = false;
		r.go(State.COLLECT);
		return true;
	}

	/** Estimated collection time per drop waiting, for {@link #dropsDue}. */
	private static final long COLLECT_MILLIS_PER_DROP = 2_000;

	/** The whole trip's area plus 4 blocks for drops that bounce, from the floor to above the top layer; null when empty. */
	private static BlockPos[] tripBox(Run r) {
		if (r.strayPhase && r.strayBox != null) return r.strayBox;
		Cell cell = r.record.task.cell();
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		List<ColumnEdit> all = new ArrayList<>();
		if (r.loads != null) for (Load l : r.loads) all.addAll(l.edits());
		else if (r.load != null) all.addAll(r.load.edits());
		for (ColumnEdit e : all) {
			int x = cell.blockX(MapGeometry.px(e.key())), z = cell.blockZ(MapGeometry.py(e.key()));
			minX = Math.min(minX, x);
			maxX = Math.max(maxX, x);
			minZ = Math.min(minZ, z);
			maxZ = Math.max(maxZ, z);
		}
		if (minX > maxX) return null;
		final int M = 4;
		return new BlockPos[] {new BlockPos(minX - M, cell.surfaceY(-1) - 1, minZ - M), new BlockPos(maxX + M, cell.surfaceY(3) + 3, maxZ + M)};
	}

	private static void collect(Run r) {
		BlockPos[] box = tripBox(r);
		if (box == null) {
			r.go(r.collectThenDepot ? State.SERVICE_STOP : r.collectThenEdit ? State.EDIT : State.AUDIT);
			r.collectThenEdit = false;
			r.collectThenDepot = false;
			return;
		}
		BlockPos min = box[0], max = box[1];
		Status s = r.drive("collect", () -> new Collector(r.ctx(), min, max, null));
		if (s == Status.FAILED) r.warn("collect: " + r.finished.failure(), null);
		if (s != Status.RUNNING) {
			if (r.finished instanceof Collector c && c.left() > 0 && Inventory.freeBlockSlots() == 0) {
				// no room for them: deposit at the depot, then this load's EDIT (all done, so quick) and COLLECT again
				r.warn("collect: inventory full, depositing before the rest", Map.of("drops", c.left()));
				r.collectThenDepot = false;
				r.go(State.SERVICE_STOP);
				return;
			}
			if (r.finished instanceof Collector c && c.left() > 0 && r.uncoverRounds < MAX_UNCOVER_ROUNDS) {
				java.util.Set<Integer> blocked = c.blockedColumns();
				if (!blocked.isEmpty()) {
					// drops out of every cell's reach (on a tall column, under a floating block, walled in): clear those
					// columns to the floor so the drops come within reach, collect again, and let AUDIT build them back
					r.uncoverRounds++;
					List<ColumnEdit> clear = new ArrayList<>();
					int floor = r.record.task.cell().floorLevel();
					for (int k : blocked) clear.add(new ColumnEdit(k, new ColumnReq(floor, ColumnReq.ANY), false));
					r.warn("collect: drops out of reach, clearing their columns", Map.of("columns", blocked.size(), "drops", c.left()));
					if ((r.collectThenEdit || r.collectThenDepot) && r.pending != null) {
						// mid-load: the rest of the load after the clearing
						for (ColumnEdit e : r.pending) if (!blocked.contains(e.key())) clear.add(e);
					}
					r.pending = clear;
					r.collectThenEdit = false;
					r.go(State.EDIT);
					return;
				}
			}
			if (r.finished instanceof Collector c && c.left() > 0) {
				r.warn("collect: drops left behind", Map.of("drops", c.left()));
			}
			r.auditRounds = 0;
			if (r.collectThenDepot) {
				r.collectThenDepot = false;
				r.go(State.SERVICE_STOP);
			} else if (r.collectThenEdit) {
				r.collectThenEdit = false;
				r.go(State.EDIT);
			} else {
				r.go(State.AUDIT);
			}
		}
	}

	/**
	 * Notes which columns the world view shows standing above the floor or not ({@link TaskRecord#standing}), so a dead
	 * column out of view at a later NEXT_TRIP is still mined back: {@code keys}, or every column when null.
	 */
	static void observe(Run r, Iterable<Integer> keys) {
		BuildContext ctx = r.ctx();
		BuildPlanner planner = r.planner();
		if (keys == null) {
			for (int k = 0; k < MapGeometry.KEYS; k++) observe(r, ctx, planner, k);
		} else {
			for (int k : keys) observe(r, ctx, planner, k);
		}
	}

	private static void observe(Run r, BuildContext ctx, BuildPlanner planner, int k) {
		Surface s = ctx.world.at(MapGeometry.px(k), MapGeometry.py(k));
		if (s == null) return;
		r.record.seen(k, planner.recyclable(s));
		r.seen.put(k, s);
	}

	/** The world as the planner should see it: live where in view, else the column as last seen ({@link Run#seen}). */
	static SurfaceView view(Run r) {
		BuildContext ctx = r.ctx();
		return (px, py) -> {
			Surface s = ctx.world.at(px, py);
			return s != null ? s : r.seen.get(MapGeometry.key(px, py));
		};
	}

	private static void audit(Run r) {
		if (r.audit == null) r.audit = new Audit(r.ctx());
		observe(r, r.load.edits().stream().map(ColumnEdit::key).toList());
		List<ColumnEdit> bad = r.audit.mismatches(r.load.edits());
		if (bad.isEmpty()) {
			loadDone(r);
		} else if (++r.auditRounds > MAX_AUDIT_ROUNDS) {
			r.warn("audit left columns wrong; VERIFY will catch their pixels", Map.of("columns", bad.size()));
			loadDone(r);
		} else {
			r.pending = bad;
			r.go(State.EDIT);
		}
	}

	private static void loadDone(Run r) {
		TaskRecord rec = r.record;
		r.uncoverRounds = 0;
		rec.counters.loads++;
		if (recovering(r)) {
			if (r.strayPhase) {
				r.strayPhase = false;
				r.straysDone = true;
				finalDeposit(r);
				return;
			}
			rec.loadIndex++;
			if (r.loads != null && rec.loadIndex < r.loads.size()) startLoad(r, r.loads.get(rec.loadIndex));
			else if (++r.recoveryRounds < MAX_RECOVERY_ROUNDS) {
				rec.loadIndex = 0;
				startRecovery(r); // what still stands, seen from where the bot is now; none: on to the strays
			} else afterColumns(r);
			return;
		}
		Trip trip = r.trip();
		if (r.fixing || r.load.index() < 0) {
			r.fixing = false;
			rec.holdRow = trip.firstRow();
			r.go(State.TO_LANE);
			return;
		}
		rec.loadIndex++;
		if (r.loads != null && rec.loadIndex < r.loads.size()) {
			startLoad(r, r.loads.get(rec.loadIndex));
		} else {
			rec.holdRow = trip.firstRow();
			r.go(State.TO_LANE);
		}
	}

	// ------------------------------------------------------------------ TO_LANE

	private static void toLane(Run r) {
		TaskRecord rec = r.record;
		Trip trip = r.trip();
		if (trip == null) {
			r.go(State.NEXT_TRIP);
			return;
		}
		if (rec.holdRow < trip.firstRow() || rec.holdRow > trip.lastRow()) rec.holdRow = trip.firstRow();
		Game.deselectMap(r.machine);
		Cell cell = rec.task.cell();
		int row = rec.holdRow;
		Walker.Options options = r.walkFails == 0 ? WalkStep.HOLD : WalkStep.MINE;
		Status s = r.drive("to-lane-" + row, () -> new WalkStep(MapArtistPlugin.WALKER, cell.centerX(), null, cell.blockZ(row), options));
		if (s == Status.DONE) {
			r.walkFails = 0;
			r.go(State.HOLD);
		} else if (s == Status.FAILED && ++r.walkFails >= 3) {
			r.walkFails = 0;
			r.pause("cannot reach the lane: " + r.finished.failure(), null);
		}
	}
}
