package plugin.kelvinlby.mapartist.build.io;

import com.zenith.Proxy;
import com.zenith.cache.data.inventory.Container;
import com.zenith.cache.data.inventory.InventoryCache;
import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.ClickItem;
import com.zenith.feature.inventory.actions.CloseContainer;
import com.zenith.feature.inventory.actions.InventoryAction;
import com.zenith.feature.inventory.actions.ShiftClick;
import com.zenith.feature.player.Input;
import com.zenith.feature.player.InputRequest;
import com.zenith.feature.player.InputRequestFuture;
import com.zenith.mc.block.Block;
import com.zenith.util.RequestFuture;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ShiftClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClosePacket;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.interact.BlockPlacer;
import plugin.kelvinlby.mapartist.interact.Rotations;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.navigate.geom.Direction;
import plugin.kelvinlby.mapartist.navigate.geom.Vec3;
import plugin.kelvinlby.mapartist.navigate.walk.Mode;
import plugin.kelvinlby.mapartist.navigate.walk.States;
import plugin.kelvinlby.mapartist.navigate.walk.WalkPlanner;
import plugin.kelvinlby.mapartist.navigate.walk.WalkWorld;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.INPUTS;
import static com.zenith.Globals.INVENTORY;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * One container visit, run tick by tick: walk into reach, open (look at it and right-click), act (inventory requests, one
 * unit of clicks at a time, each confirmed against the cache before the next is planned), close, then optional
 * player-inventory actions. Every phase has a timeout. Subclasses plan the clicks.
 * <p>
 * {@link #moved()} is from the container's side: positive = put into the container, negative = taken out of it.
 */
abstract class ContainerOp implements Containers.Transfer {
	enum Phase { PRE, WALK, OPEN, ACT, CLOSE, POST, DONE, FAILED }

	/** Ticks a phase may take. */
	static final int WALK_TICKS = 20 * 120, OPEN_TICKS = 20 * 8, ACT_TICKS = 20 * 90, CLOSE_TICKS = 20 * 3, POST_TICKS = 20 * 10;
	/** Ticks a submitted inventory request may stay unfinished, and ticks to wait after one for server corrections. */
	static final int REQUEST_TICKS = 20 * 6, SETTLE_TICKS = 3;
	static final int CLICK_EVERY = 10, OPEN_RETRIES = 2;
	/** Right-click priority: one above the walker's, since ZenithProxy drops a request of equal priority. */
	static final int CLICK_PRIORITY = Walker.INPUT_PRIORITY + 1;

	final BlockPos pos;
	Phase phase = Phase.PRE;
	int phaseTicks, totalTicks;
	String failure, missingItem;
	private final Map<String, Integer> moved = new LinkedHashMap<>();
	private Map<String, Integer> contents = new LinkedHashMap<>();

	// walk
	private List<BlockPos> spots;
	private int spotIndex;
	/** Walking toward the container's column because it is out of view (its chunk not loaded): no stand spots yet. */
	private boolean approaching;
	private CompletableFuture<Walker.Result> walk;
	private WalkPlanner.Goal walkGoal;
	private boolean walkDefault;
	/** Putting back blocks the fallback walk dug out of the build's columns (Containers.Mender), and how often this op did. */
	private plugin.kelvinlby.mapartist.build.Activity mending;
	private int mends;
	/** Mends per op: a walk that keeps digging back through what was put back is left to the build's audit after this. */
	private static final int MAX_MENDS = 3;
	// open
	private int openedId, reopenCount, preOpenId, clickWait;
	private long contentsSerialAtClick;
	// requests
	private RequestFuture request;
	private int requestTicks, settle, unitsWithoutChange;
	private String lastSignature;
	// snapshot of the player's items when the container was first opened
	private Map<String, Integer> before;

	ContainerOp(BlockPos pos) {
		this.pos = pos;
	}

	// ---- subclass hooks ----

	/** Player-inventory (container 0) actions to run before walking, or null when none are left. Re-asked after each. */
	List<InventoryAction> pre() { return null; }

	/** Checks before walking (block id, items carried). Return a failure or null. */
	String check() { return null; }

	/** Whether the open container is one this op works with. */
	boolean accepts(Container c) { return Inventory.topSlots(c) >= 0; }

	/**
	 * The next clicks in the open container ({@link #id()}, {@link #top()}), or an empty list to wait a tick, or null when
	 * finished. Call {@link #fail} to stop.
	 */
	abstract List<InventoryAction> act();

	/** Container-0 actions after closing, or null when none are left. */
	List<InventoryAction> post() { return null; }

	/** Called once DONE is about to be returned; may turn it into a failure. */
	void finish() {}

	// ---- Activity ----

	@Override
	public final Status tick() {
		if (phase == Phase.DONE) return Status.DONE;
		if (phase == Phase.FAILED) return Status.FAILED;
		totalTicks++;
		phaseTicks++;
		try {
			Proxy proxy = Proxy.getInstance();
			if (proxy == null || !proxy.isConnected()) {
				fail("offline");
			} else {
				switch (phase) {
					case PRE -> tickPre();
					case WALK -> tickWalk();
					case OPEN -> tickOpen();
					case ACT -> tickAct();
					case CLOSE -> tickClose();
					case POST -> tickPost();
					default -> {}
				}
			}
		} catch (RuntimeException e) {
			LOG.error("Container op at {} failed", pos, e);
			fail("error: " + e);
		}
		if (phase == Phase.FAILED) {
			cleanup();
			return Status.FAILED;
		}
		return phase == Phase.DONE ? Status.DONE : Status.RUNNING;
	}

	@Override
	public String failure() {
		return phase == Phase.FAILED ? failure : null;
	}

	@Override
	public String missingItem() {
		return phase == Phase.FAILED ? missingItem : null;
	}

	@Override
	public Map<String, Integer> moved() {
		return Collections.unmodifiableMap(moved);
	}

	@Override
	public Map<String, Integer> contents() {
		return Collections.unmodifiableMap(contents);
	}

	@Override
	public boolean atSafePoint() {
		return phase == Phase.PRE || (phase == Phase.WALK && mending == null) || phase == Phase.DONE || phase == Phase.FAILED;
	}

	@Override
	public void abort() {
		if (phase == Phase.DONE || phase == Phase.FAILED) {
			cleanup();
			return;
		}
		failure = failure != null ? failure : "aborted";
		phase = Phase.FAILED;
		cleanup();
	}

	void fail(String why) {
		if (phase == Phase.FAILED) return;
		failure = why;
		phase = Phase.FAILED;
		LOG.info("Container op at {} failed: {}", pos, why);
	}

	void fail(String why, String item) {
		missingItem = item;
		fail(why);
	}

	private void cleanup() {
		if (mending != null) {
			mending.abort();
			mending = null;
		}
		if (walk != null && !walk.isDone()) {
			Walker w = MapArtistPlugin.WALKER;
			if (w != null && walkGoal != null && walkGoal.equals(w.goal())) w.cancel();
		}
		walk = null;
		int open = openId();
		if (open != 0 && open == openedId) {
			try {
				Proxy.getInstance().getClient().send(new ServerboundContainerClosePacket(open));
			} catch (RuntimeException e) {
				LOG.warn("Could not close container {}", open, e);
			}
		}
		openedId = 0;
	}

	private void next(Phase p) {
		phase = p;
		clickWait = 2;
		phaseTicks = 0;
		request = null;
		settle = 0;
	}

	// ---- PRE ----

	private void tickPre() {
		if (phaseTicks == 1) {
			String bad = check();
			if (bad != null) {
				if (phase != Phase.FAILED) fail(bad);
				return;
			}
		}
		if (openId() != 0 && !requestBusy()) {
			// a container left open (ours from an aborted op, or anything else) blocks player-inventory clicks
			if (phaseTicks % CLICK_EVERY == 1) submit(List.of(new CloseContainer(openId())));
			if (phaseTicks > POST_TICKS) fail("could not close a container left open");
			return;
		}
		if (!runActions(this::pre, POST_TICKS)) return;
		if (pos == null) {
			// inventory-only op: no container
			finish();
			if (phase != Phase.FAILED) phase = Phase.DONE;
			return;
		}
		next(Phase.WALK);
	}

	// ---- WALK ----

	private void tickWalk() {
		if (mending != null) {
			if (mending.tick() == Status.RUNNING) return;
			mending = null;
			return;
		}
		if (walkDefault && mends < MAX_MENDS) {
			Containers.Mender m = Containers.mender();
			if (m != null && m.due()) {
				// out of the pocket the walk dug through: stop and put the build's blocks back, then walk on
				stopWalk();
				approaching = false;
				mends++;
				mending = m.start();
				return;
			}
		}
		if (inReach()) {
			stopWalk();
			next(Phase.OPEN);
			return;
		}
		if (phaseTicks > WALK_TICKS) {
			stopWalk();
			fail("could not reach the container at " + pos.toShortString());
			return;
		}
		Walker w = MapArtistPlugin.WALKER;
		if (w == null) {
			fail("no walker");
			return;
		}
		if (approaching) {
			if (phaseTicks % 10 == 0) {
				List<BlockPos> s = Containers.standSpots(pos);
				if (!s.isEmpty()) {
					stopWalk();
					approaching = false;
					spots = s;
					spotIndex = 0;
					return;
				}
			}
			if (walk != null && walk.isDone()) {
				// a walk-only approach that found no way (boxed in under the band's blocks): the next one may mine and place
				Walker.Result r = walk.getNow(null);
				if (r != null && r.outcome() == Walker.Outcome.FAILED) walkDefault = true;
				walk = null;
				approaching = false;
				spots = Containers.standSpots(pos);
				spotIndex = 0;
			}
			return;
		}
		if (walk == null) {
			if (spots == null) spots = Containers.standSpots(pos);
			if (spots.isEmpty() && WalkWorld.current().state(pos.x(), pos.y(), pos.z()) < 0) {
				// Out of view (e.g. a restock chest seen from the band): walk toward its column until the blocks around
				// it are loaded and stand spots can be picked
				approaching = true;
				walk = w.walkTo(new WalkPlanner.Goal(pos.x(), null, pos.z()), walkDefault
					? new Walker.Options(Mode.BALANCED, true, true, true, true, Walker.Options.DEFAULT_SCAFFOLD, java.util.Set.of(), false, 15_000, false)
					: new Walker.Options(Mode.BALANCED, false, false, true, true, java.util.Set.of(), java.util.Set.of(), false, 15_000, false));
				return;
			}
			Walker.Options opts = walkDefault
				? new Walker.Options(Mode.BALANCED, true, true, true, true, Walker.Options.DEFAULT_SCAFFOLD, java.util.Set.of(), false, 15_000, false)
				: new Walker.Options(Mode.BALANCED, false, false, true, true, java.util.Set.of(), java.util.Set.of(), false, 15_000, false);
			if (spotIndex < spots.size()) {
				BlockPos s = spots.get(spotIndex);
				walkGoal = new WalkPlanner.Goal(s.x(), s.y(), s.z());
			} else if (!walkDefault) {
				// every spot failed walking only: try again allowed to mine and place on the way
				walkDefault = true;
				spotIndex = 0;
				return;
			} else {
				fail("could not reach the container at " + pos.toShortString());
				return;
			}
			walk = w.walkTo(walkGoal, opts);
			return;
		}
		if (walk.isDone()) {
			Walker.Result r = walk.getNow(null);
			walk = null;
			if (r != null && r.outcome() == Walker.Outcome.ARRIVED) {
				if (inReach(0.0)) {
					next(Phase.OPEN);
					return;
				}
			}
			spotIndex++;
		}
	}

	private void stopWalk() {
		if (walk != null && !walk.isDone()) {
			Walker w = MapArtistPlugin.WALKER;
			if (w != null) w.cancel();
		}
		walk = null;
	}

	private boolean inReach() {
		return inReach(0.3);
	}

	private boolean inReach(double margin) {
		return Rotations.eyes().distanceTo(Vec3.atCenterOf(pos)) <= Rotations.reach() - margin;
	}

	// ---- OPEN ----

	private void tickOpen() {
		int open = openId();
		if (openedId == 0 && open != 0 && open != preOpenId && phaseTicks > 1) {
			Container c = CACHE.getPlayerCache().getInventoryCache().getContainers().get(open);
			if (c != null && accepts(c) && (IoPackets.contentsSerial != contentsSerialAtClick && IoPackets.lastContentsContainer == open)) {
				openedId = open;
				settle = SETTLE_TICKS;
				return;
			}
			if (c != null && !accepts(c) && phaseTicks > 5) {
				openedId = open;
				fail("not the expected container (" + c.getType() + ")");
				return;
			}
		}
		if (openedId != 0) {
			if (--settle > 0) return;
			if (before == null) before = playerItems();
			next(Phase.ACT);
			return;
		}
		if (phaseTicks > OPEN_TICKS) {
			fail("container did not open at " + pos.toShortString());
			return;
		}
		if (!inReach(0.0)) {
			next(Phase.WALK);
			return;
		}
		if (phaseTicks == 1) {
			int s = WorldView.state(pos);
			if (s == States.UNKNOWN) {
				fail("container chunk not loaded");
				return;
			}
			Block b = States.block(s);
			if (b.blockEntityType() == null && !States.clickable(s)) {
				fail("no container at " + pos.toShortString() + " (" + b.name() + ")");
				return;
			}
			preOpenId = open;
			if (open != 0) {
				submit(List.of(new CloseContainer(open)));
				return;
			}
		}
		if (open != 0 && open == preOpenId) return; // waiting for the old one to close
		if (--clickWait <= 0) {
			clickWait = CLICK_EVERY;
			contentsSerialAtClick = IoPackets.contentsSerial;
			Vec3 hit = aimPoint();
			Rotations.Rotation rot = Rotations.to(hit);
			Input.Builder keys = BlockPlacer.use(Input.builder(), pos);
			InputRequestFuture f = INPUTS.submit(InputRequest.builder().owner(this).input(keys.build())
				.yaw(rot.yaw()).pitch(rot.pitch()).priority(CLICK_PRIORITY).build());
			if (f == InputRequestFuture.rejected) clickWait = 1; // try again next tick, not 10 later
		}
	}

	/** The point of the block nearest the eyes, pulled a little inside so the ray lands on this block. */
	private Vec3 aimPoint() {
		Vec3 e = Rotations.eyes();
		double x = clamp(e.x(), pos.x() + 0.1, pos.x() + 0.9);
		double y = clamp(e.y(), pos.y() + 0.1, pos.y() + 0.8);
		double z = clamp(e.z(), pos.z() + 0.1, pos.z() + 0.9);
		return new Vec3(x, y, z);
	}

	private static double clamp(double v, double lo, double hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	// ---- ACT ----

	private void tickAct() {
		if (openId() != openedId) {
			// closed under us (server, another module, ncpStrict): open again a limited number of times
			openedId = 0;
			if (++reopenCount > OPEN_RETRIES) {
				fail("container closed while in use");
				return;
			}
			next(Phase.OPEN);
			return;
		}
		if (phaseTicks > ACT_TICKS) {
			fail("container transfer timed out");
			return;
		}
		if (!runActions(this::act, ACT_TICKS)) return;
		contents = containerItems();
		next(Phase.CLOSE);
	}

	/**
	 * Runs the planner's units one by one. Returns true once the planner says it is finished (null), false while busy.
	 */
	private boolean runActions(java.util.function.Supplier<List<InventoryAction>> planner, int limit) {
		if (request != null) {
			if (!request.isDone()) {
				if (++requestTicks > REQUEST_TICKS) fail("inventory request timed out");
				return false;
			}
			request = null;
			settle = SETTLE_TICKS;
		}
		if (settle > 0) {
			settle--;
			return false;
		}
		if (phaseTicks > limit) {
			fail("timed out");
			return false;
		}
		if (requestBusy()) return false;
		List<InventoryAction> actions = planner.get();
		if (phase == Phase.FAILED) return false;
		if (actions == null) return true;
		if (actions.isEmpty()) return false;
		String sig = signature();
		if (sig.equals(lastSignature)) {
			if (++unitsWithoutChange >= 3) {
				fail("inventory clicks had no effect");
				return false;
			}
		} else {
			unitsWithoutChange = 0;
		}
		lastSignature = sig;
		submit(actions);
		return false;
	}

	private boolean requestBusy() {
		return INVENTORY.hasActiveRequest();
	}

	private void submit(List<InventoryAction> actions) {
		RequestFuture f = INVENTORY.submit(InventoryActionRequest.builder().owner(this).priority(Walker.INVENTORY_PRIORITY)
			.actions(actions).build());
		if (f == RequestFuture.rejected) return; // retried on a later tick
		request = f;
		requestTicks = 0;
	}

	/** The cache state the next unit depends on: open container contents, player slots, cursor. */
	private String signature() {
		StringBuilder b = new StringBuilder();
		InventoryCache ic = CACHE.getPlayerCache().getInventoryCache();
		Container c = ic.getOpenContainer();
		if (c != null) for (ItemStack s : c.getContents()) b.append(Items.id(s)).append(s == null ? 0 : s.getAmount()).append(',');
		b.append('|').append(Items.id(Inventory.stack(Inventory.OFFHAND)));
		ItemStack m = ic.getMouseStack();
		b.append('|').append(Items.id(m)).append(m == null ? 0 : m.getAmount());
		return b.toString();
	}

	// ---- CLOSE / POST ----

	private void tickClose() {
		int open = openId();
		if (open == 0) {
			openedId = 0;
			next(Phase.POST);
			return;
		}
		if (phaseTicks > CLOSE_TICKS) {
			// the cache never saw it close: close it hard
			try {
				Proxy.getInstance().getClient().send(new ServerboundContainerClosePacket(open));
				CACHE.getPlayerCache().getInventoryCache().closeContainer(open);
			} catch (RuntimeException e) {
				LOG.warn("Could not close container {}", open, e);
			}
			openedId = 0;
			next(Phase.POST);
			return;
		}
		if (request == null && !requestBusy() && phaseTicks % CLICK_EVERY == 1) submit(List.of(new CloseContainer(open)));
		if (request != null && request.isDone()) request = null;
	}

	private void tickPost() {
		if (!runActions(this::post, POST_TICKS)) return;
		if (before != null) {
			Map<String, Integer> after = playerItems();
			Map<String, Integer> diff = new LinkedHashMap<>();
			for (var e : before.entrySet()) diff.merge(e.getKey(), e.getValue(), Integer::sum);
			for (var e : after.entrySet()) diff.merge(e.getKey(), -e.getValue(), Integer::sum);
			diff.values().removeIf(v -> v == 0);
			moved.clear();
			moved.putAll(diff);
		}
		finish();
		if (phase != Phase.FAILED) phase = Phase.DONE;
	}

	// ---- helpers for subclasses ----

	static int openId() {
		return CACHE.getPlayerCache().getInventoryCache().getOpenContainerId();
	}

	/** Id of the open container this op opened. */
	int id() {
		return openedId;
	}

	Container open() {
		return CACHE.getPlayerCache().getInventoryCache().getContainers().get(openedId);
	}

	/** The open container's own slot count. */
	int top() {
		return Inventory.topSlots(open());
	}

	/** Slot of the open container holding player slot 9..44. */
	int slotOf(int playerSlot) {
		return top() + playerSlot - Inventory.MAIN_START;
	}

	ItemStack topStack(int slot) {
		Container c = open();
		if (c == null) return null;
		ItemStack s = c.getItemStack(slot);
		return Items.empty(s) ? null : s;
	}

	ItemStack mouse() {
		ItemStack m = CACHE.getPlayerCache().getInventoryCache().getMouseStack();
		return Items.empty(m) ? null : m;
	}

	static InventoryAction left(int container, int slot) {
		return new ClickItem(container, slot, ClickItemAction.LEFT_CLICK);
	}

	static InventoryAction right(int container, int slot) {
		return new ClickItem(container, slot, ClickItemAction.RIGHT_CLICK);
	}

	static InventoryAction shift(int container, int slot) {
		return new ShiftClick(container, slot, ShiftClickItemAction.LEFT_CLICK);
	}

	/**
	 * Clicks moving {@code count} items (all of them when {@code count >= } the stack, or when splitting would take more
	 * than {@link Containers#MAX_SPLIT} clicks) from {@code from} to {@code to} in container {@code c}. {@code to} must
	 * be empty or hold the same item; any rest goes back to {@code from}.
	 */
	static List<InventoryAction> move(int c, int from, ItemStack stack, int to, ItemStack toStack, int count) {
		List<InventoryAction> a = new ArrayList<>();
		int amount = stack.getAmount();
		a.add(left(c, from));
		if (count >= amount || count > Containers.MAX_SPLIT) {
			a.add(left(c, to));
			int room = Items.maxStack(stack) - (toStack == null ? 0 : toStack.getAmount());
			if (room < amount) a.add(left(c, from));
		} else {
			for (int i = 0; i < count; i++) a.add(right(c, to));
			a.add(left(c, from));
		}
		return a;
	}

	/** Player items (slots 9..45 and the cursor) by key ({@link Items#key}). */
	static Map<String, Integer> playerItems() {
		Map<String, Integer> out = new HashMap<>();
		for (int s = Inventory.MAIN_START; s <= Inventory.OFFHAND; s++) {
			ItemStack st = Inventory.stack(s);
			String id = Items.key(st);
			if (id != null) out.merge(id, st.getAmount(), Integer::sum);
		}
		ItemStack m = CACHE.getPlayerCache().getInventoryCache().getMouseStack();
		String id = Items.key(m);
		if (id != null) out.merge(id, m.getAmount(), Integer::sum);
		return out;
	}

	/** The open container's own items by key ({@link Items#key}). */
	Map<String, Integer> containerItems() {
		Map<String, Integer> out = new LinkedHashMap<>();
		int top = top();
		for (int i = 0; i < top; i++) {
			ItemStack s = topStack(i);
			String id = Items.key(s);
			if (id != null) out.merge(id, s.getAmount(), Integer::sum);
		}
		return out;
	}

	/** Player slots 9..44 to put items into, in order: block slots (main inventory first, then hotbar 1..6). */
	static int[] storeSlots() {
		return Inventory.blockSlots();
	}

	static boolean standable(WalkWorld w, int x, int y, int z) {
		int feet = w.state(x, y, z), head = w.state(x, y + 1, z), floor = w.state(x, y - 1, z);
		if (feet < 0 || head < 0 || floor < 0) return false;
		if (!States.boxes(feet, x, y, z).isEmpty() || !States.boxes(head, x, y + 1, z).isEmpty()) return false;
		if (States.lava(feet) || States.lava(head) || States.hasFluid(head)) return false;
		return States.faceFull(floor, x, y - 1, z, Direction.UP);
	}

	static double botDistance(BlockPos p) {
		double dx = BOT.getX() - (p.x() + 0.5), dy = BOT.getY() - p.y(), dz = BOT.getZ() - (p.z() + 0.5);
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
