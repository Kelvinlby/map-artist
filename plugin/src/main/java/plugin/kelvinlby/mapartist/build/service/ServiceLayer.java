package plugin.kelvinlby.mapartist.build.service;

import com.zenith.Proxy;
import com.zenith.cache.data.entity.Entity;
import com.zenith.cache.data.entity.EntityPlayer;
import com.zenith.event.client.ClientDeathEvent;
import com.zenith.event.module.NoTotemsEvent;
import com.zenith.event.module.PlayerHealthChangedEvent;
import com.zenith.event.module.ServerPlayerAttackedUsEvent;
import com.zenith.event.module.TotemPopEvent;
import com.zenith.event.module.VisualRangeEnterEvent;
import com.zenith.event.server.ServerRestartingEvent;
import com.zenith.feature.inventory.InventoryActionRequest;
import com.zenith.feature.inventory.actions.MoveToHotbarSlot;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.MoveToHotbarAction;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import plugin.kelvinlby.mapartist.build.Activity;
import plugin.kelvinlby.mapartist.build.BuildContext;
import plugin.kelvinlby.mapartist.build.BuildSettings;
import plugin.kelvinlby.mapartist.build.TaskRecord;
import plugin.kelvinlby.mapartist.build.TaskRecord.State;
import plugin.kelvinlby.mapartist.build.edit.Collector;
import plugin.kelvinlby.mapartist.build.io.Containers;
import plugin.kelvinlby.mapartist.build.io.Inventory;
import plugin.kelvinlby.mapartist.build.io.Elytra;
import plugin.kelvinlby.mapartist.build.io.Inventory.Tool;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.build.io.WorldView;
import plugin.kelvinlby.mapartist.interact.Hotbar;
import plugin.kelvinlby.mapartist.navigate.Walker;
import plugin.kelvinlby.mapartist.navigate.geom.BlockPos;
import plugin.kelvinlby.mapartist.build.service.Need.Kind;
import plugin.kelvinlby.mapartist.build.service.Need.Priority;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.BOT;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.EVENT_BUS;
import static com.zenith.Globals.INVENTORY;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The service layer (build-state-machine.md §6): keeps the set of needs, detects them every tick and from ZenithProxy
 * events (it subscribes to TotemPop, NoTotems, ClientDeath, damage, ServerPlayerAttackedUs, VisualRangeEnter,
 * ServerRestarting itself while {@link #start}ed), and gives the activity that handles one. Kit handling for PREPARE
 * and RESTORE lives here too.
 * <p>
 * Needs read from the state (food, tool, totem, health, map slot, lever, free slots) are recomputed by every
 * {@link #observe()}; needs raised by events (death, attacks, strangers, restart, NoTotems) stay until their activity
 * finishes. A need whose activity is running is not offered again by {@link #due} or {@link #emergency()}.
 * Events arrive on network threads and are queued; everything else runs on the client tick thread.
 */
public final class ServiceLayer {
	/**
	 * Where the machine asks: between two holds (in-place needs only), between column edits, at the depot (everything),
	 * or anywhere else, e.g. in the middle of a step ({@code ANY}: emergencies only).
	 */
	public enum At { HOLD_GAP, EDIT_GAP, DEPOT, ANY }

	/** Order within a priority: the first one wins. */
	private static final List<Kind> RANK = List.of(Kind.DEATH, Kind.MAP_SELECTED, Kind.PLAYER_ATTACK, Kind.TOTEM_MISSING,
		Kind.LOW_HEALTH, Kind.MOB_ATTACK, Kind.SERVER_RESTARTING, Kind.STRANGER, Kind.MAP_MOVED, Kind.TOOL_MISSING,
		Kind.TOOL_CRITICAL, Kind.VERY_HUNGRY, Kind.INVENTORY_FULL, Kind.LEVER_ON, Kind.FOOD_LOW, Kind.HUNGRY, Kind.TOOL_LOW, Kind.ELYTRA);
	/** Event needs that are not retried after a failed handling. */
	private static final Set<Kind> ONE_SHOT = EnumSet.of(Kind.MOB_ATTACK, Kind.PLAYER_ATTACK, Kind.STRANGER, Kind.SERVER_RESTARTING, Kind.DEATH);

	private static final int HEALTH_RESUME = 16, SPARE_SLOT_NONE = -1;
	private static final long FOOD_CHEST_RECHECK_MS = 30_000;

	private final BuildContext ctx;
	private final ConcurrentLinkedQueue<Runnable> signals = new ConcurrentLinkedQueue<>();
	private final EnumMap<Kind, Need> raised = new EnumMap<>(Kind.class);
	private final EnumMap<Kind, Need> detected = new EnumMap<>(Kind.class);
	private final EnumSet<Kind> active = EnumSet.noneOf(Kind.class);
	private final ArrayDeque<Long> mobAttacks = new ArrayDeque<>();
	/** True while the bot stands in the bath with the lever on (the lever is then not "left on"). */
	volatile boolean mending;
	private boolean started;
	private long offhandEmptySince, lastDamageMs, lastPlayerAttackMs, foodChestEmptyUntil;
	/** Look-ahead for the next load (§6.2): food exhaustion and tool durability it will cost. */
	private double lookExhaustion;
	private int lookToolNeed;

	public ServiceLayer(BuildContext ctx) {
		this.ctx = ctx;
	}

	public void start() {
		if (started) return;
		started = true;
		EVENT_BUS.subscribe(this,
			of(TotemPopEvent.class, this::onTotemPop),
			of(NoTotemsEvent.class, e -> signals.add(() -> raise(Kind.TOTEM_MISSING, Priority.EMERGENCY, "no totems left"))),
			of(ClientDeathEvent.class, this::onDeath),
			of(PlayerHealthChangedEvent.class, this::onHealth),
			of(ServerPlayerAttackedUsEvent.class, this::onPlayerAttack),
			of(VisualRangeEnterEvent.class, this::onVisualRange),
			of(ServerRestartingEvent.class, e -> signals.add(() -> raise(Kind.SERVER_RESTARTING, Priority.EMERGENCY, e.message()))));
	}

	/** Unsubscribe from events. */
	public void stop() {
		if (!started) return;
		started = false;
		EVENT_BUS.unsubscribe(this);
	}

	// Events (network threads): queued for the tick thread

	private void onTotemPop(TotemPopEvent e) {
		if (e.entityId() != CACHE.getPlayerCache().getEntityId()) return;
		signals.add(() -> {
			ctx.record.counters.totemPops++;
			ctx.reporter.warn("totem popped", null);
		});
	}

	private void onDeath(ClientDeathEvent e) {
		BlockPos at = BlockPos.containing(BOT.getX(), BOT.getY() + 1.0E-5, BOT.getZ());
		long when = System.currentTimeMillis();
		signals.add(() -> {
			ctx.record.deathPos = at;
			ctx.record.deathTimeMs = when;
			ctx.record.counters.deaths++;
			save();
			ctx.reporter.warn("died", null);
			raise(Kind.DEATH, Priority.EMERGENCY, at.toShortString());
		});
	}

	private void onHealth(PlayerHealthChangedEvent e) {
		if (e.newHealth() < e.previousHealth() && e.newHealth() > 0) {
			long now = System.currentTimeMillis();
			signals.add(() -> lastDamageMs = now);
		}
	}

	private void onPlayerAttack(ServerPlayerAttackedUsEvent e) {
		String who = e.attacker() == null || e.attacker().getUuid() == null ? "unknown" : e.attacker().getUuid().toString();
		long now = System.currentTimeMillis();
		signals.add(() -> {
			lastPlayerAttackMs = now;
			ctx.reporter.warn("attacked by a player", who);
			raise(Kind.PLAYER_ATTACK, Priority.EMERGENCY, who);
		});
	}

	private void onVisualRange(VisualRangeEnterEvent e) {
		if (e.isFriend()) return;
		String who = e.playerEntry() == null ? "unknown" : e.playerEntry().getName();
		signals.add(() -> {
			ctx.reporter.warn("stranger in visual range", who);
			switch (ctx.settings.onStranger) {
				case PAUSE -> raise(Kind.STRANGER, Priority.DUE_NOW, who);
				case DISCONNECT -> raise(Kind.STRANGER, Priority.EMERGENCY, who);
				default -> { }
			}
		});
	}

	private void raise(Kind kind, Priority priority, String detail) {
		Need old = raised.get(kind);
		if (old == null || priority.ordinal() < old.priority().ordinal()) raised.put(kind, new Need(kind, priority, detail));
	}

	private void detect(Kind kind, Priority priority, String detail) {
		detected.put(kind, new Need(kind, priority, detail));
	}

	/** Saves the record now (lever and death changes must survive a crash). */
	void save() {
		try {
			ctx.store.save(ctx.record);
		} catch (RuntimeException e) {
			LOG.warn("MapArtist: saving task.json failed", e);
		}
	}

	// Detection

	/** Detect needs from the current state (food, tool, totem, map slot, health). Called every tick before the machine acts. */
	public void observe() {
		for (Runnable r; (r = signals.poll()) != null; ) r.run();
		detected.clear();
		EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
		if (p == null || !Proxy.getInstance().isConnected()) return;
		Float hp = p.getHealth();
		if (hp == null || hp <= 0) return; // dead: DEATH comes from the event
		State st = ctx.record.state;
		if (st.terminal()) return;
		long now = System.currentTimeMillis();
		BuildSettings s = ctx.settings;

		// I1: the map in hand outside HOLD is undone the same tick
		if (Hands.mapSelected() && st != State.HOLD && st != State.CREATE_MAP) {
			Hands.deselectMap(this);
			LOG.warn("MapArtist: the map was selected in state {}; selected hotbar 0", st);
			detect(Kind.MAP_SELECTED, Priority.EMERGENCY, "selected in " + st);
		}

		boolean kit = st.ordinal() > State.EQUIP.ordinal() && st != State.RESTORE;

		// Food (§6.2, §6.3)
		int food = p.getFood();
		int carried = Inventory.food();
		int nutrition = carried > 0 ? Math.max(1, Inventory.foodNutrition()) : 6;
		boolean chestEmpty = now < foodChestEmptyUntil;
		boolean hungry = food <= 20 - nutrition || predictedFood(p) <= 7;
		if (food <= 7 && (carried > 0 || !chestEmpty || food <= 3)) detect(Kind.VERY_HUNGRY, Priority.DUE_NOW, "food " + food);
		else if (hungry && carried > 0) detect(Kind.HUNGRY, Priority.DUE_AT_DEPOT, "food " + food);
		if (kit && carried < s.foodReserve && !chestEmpty)
			detect(Kind.FOOD_LOW, carried == 0 && hungry ? Priority.DUE_NOW : Priority.DUE_AT_DEPOT, carried + " food carried");

		if (kit) {
			// Tool (§6.4)
			int dur = Inventory.toolDurability();
			int worn = Inventory.wornAt(s.toolReserve);
			boolean mining = st == State.EDIT || st == State.COLLECT || st == State.CLEANUP;
			if (dur < 0) detect(Kind.TOOL_MISSING, Priority.DUE_NOW, "no pickaxe in hotbar 0");
			else if (dur <= worn && mining)
				detect(Kind.TOOL_CRITICAL, Priority.DUE_NOW, "durability " + dur);
			else if (dur - lookToolNeed < s.toolReserve) detect(Kind.TOOL_LOW, Priority.DUE_AT_DEPOT, "durability " + dur + ", next load needs " + lookToolNeed);
			else if (s.spareTool && spareSlot() == SPARE_SLOT_NONE) detect(Kind.TOOL_LOW, Priority.DUE_AT_DEPOT, "spare");
			// Shovel and axe: missing or low -> serviced at the next depot (the editor never mines with a tool at its
			// reserve, so they never get critical); after a failed fetch, not again for 10 minutes
			for (Tool t : OPTIONAL_TOOLS) {
				int d = t.durability();
				// worn while mining: the xp bath at once (nothing mines with a worn tool, and a block it is the only
				// right tool for, grass with the shovel, waits for it)
				if (d >= 0 && d <= worn && mining) {
					detect(Kind.TOOL_CRITICAL, Priority.DUE_NOW, t.label + " worn, durability " + d);
					continue;
				}
				if (now < toolUnavailableUntil[t.ordinal()]) continue;
				if (toolLow(t)) detect(Kind.TOOL_LOW, Priority.DUE_AT_DEPOT, t.label + (d < 0 ? " missing" : " durability " + d));
			}

			// Elytra (worn the whole task): put on when only carried, fetched when missing, mended at the bath below
			// ELYTRA_MEND (mending), swapped at the dump chest once worn out; after a failed fetch, not again for 10 minutes
			// (the walks walk meanwhile)
			if (bounceOn() && now >= elytraUnavailableUntil) {
				int d = Elytra.wornDurability();
				if (d < 0) detect(Kind.ELYTRA, Priority.DUE_AT_DEPOT, Elytra.carriedSlot() >= 0 ? "not worn" : "missing");
				else if (d < ELYTRA_WORN_OUT || (mendable() && d < ELYTRA_MEND)) detect(Kind.ELYTRA, Priority.DUE_AT_DEPOT, "durability " + d);
			}

			// Totem: AutoTotem refills from a spare within a few ticks; only an empty offhand that stays empty counts
			if (!Inventory.totemInOffhand()) {
				if (offhandEmptySince == 0) offhandEmptySince = now;
				else if (now - offhandEmptySince > 2_000) detect(Kind.TOTEM_MISSING, Priority.EMERGENCY, "offhand empty");
			} else {
				offhandEmptySince = 0;
			}
		}

		if (hp <= s.healthLow) detect(Kind.LOW_HEALTH, Priority.EMERGENCY, "health " + hp);

		// The map out of hotbar 8
		Integer mapId = ctx.record.mapId;
		if (mapId != null && st.ordinal() > State.CREATE_MAP.ordinal() && st.ordinal() <= State.FINAL_VERIFY.ordinal()) {
			if (!mapId.equals(MapView.mapIdIn(Inventory.MAP)) && MapView.slotsWith(mapId).length > 0)
				detect(Kind.MAP_MOVED, Priority.DUE_NOW, "map " + mapId + " not in hotbar 8");
		}

		// The xp bath lever left on
		BlockPos bath = ctx.task.xpBath;
		if (bath != null && !mending) {
			BlockPos lever = Mend.findLever(bath);
			// the bath runs: the lever powered, or unpowered on an inverted machine (platform.xpLeverInverted)
			Boolean runs = Mend.running(ctx, lever);
			if (runs != null && runs != ctx.record.leverOn) {
				ctx.record.leverOn = runs;
				save();
			}
			if (ctx.record.leverOn) {
				// a bath left running burns the xp stock every second: stop it now, wherever the bot is (it was left for
				// the next depot stop, minutes away)
				detect(Kind.LEVER_ON, Priority.DUE_NOW, bath.toShortString());
			}
		}

		if ((st == State.EDIT || st == State.COLLECT) && Inventory.freeBlockSlots() <= 0)
			detect(Kind.INVENTORY_FULL, Priority.DUE_NOW, "no free slot");

		// Damage without a player attacker, with a hostile mob near: a mob attack
		if (lastDamageMs != 0 && now - lastDamageMs < 1_500 && now - lastPlayerAttackMs > 2_000 && !active.contains(Kind.MOB_ATTACK)) {
			Entity mob = Threats.hostileNear(6);
			if (mob != null) {
				lastDamageMs = 0;
				mobAttacks.addLast(now);
				while (!mobAttacks.isEmpty() && now - mobAttacks.peekFirst() > 600_000) mobAttacks.removeFirst();
				if (mobAttacks.size() >= 3) ctx.reporter.warn("repeated mob attacks: light or fence the platform", mobAttacks.size());
				raise(Kind.MOB_ATTACK, Priority.EMERGENCY, mob.getEntityType().toString());
			}
		}
	}

	/** Food after the next load, from the look-ahead exhaustion (saturation goes first; 4 exhaustion = 1 point). */
	private double predictedFood(EntityPlayer p) {
		double points = lookExhaustion / 4.0 - p.getSaturation();
		return p.getFood() - Math.max(0, points);
	}

	private Need need(Kind kind) {
		Need a = raised.get(kind), b = detected.get(kind);
		if (a == null) return b;
		if (b == null) return a;
		return a.priority().ordinal() <= b.priority().ordinal() ? a : b;
	}

	/**
	 * The highest-priority need that may run at this point (EMERGENCY anywhere; in-place needs at HOLD_GAP; DUE_NOW at
	 * EDIT_GAP and DEPOT; DUE_AT_DEPOT only at DEPOT), or null.
	 */
	public Need due(At at) {
		for (Priority prio : Priority.values()) {
			for (Kind kind : RANK) {
				Need n = need(kind);
				if (n == null || n.priority() != prio || active.contains(kind)) continue;
				if (allowed(n, at)) return n;
			}
		}
		return null;
	}

	private static boolean allowed(Need n, At at) {
		if (n.priority() == Priority.EMERGENCY) return true;
		return switch (at) {
			case HOLD_GAP -> n.inPlace() && n.priority() == Priority.DUE_NOW;
			case EDIT_GAP -> n.priority() == Priority.DUE_NOW;
			case DEPOT -> true;
			case ANY -> false;
		};
	}

	/** True when an EMERGENCY need is pending (the machine aborts HOLD / the current step). */
	public boolean emergency() {
		for (Kind kind : RANK) {
			Need n = need(kind);
			if (n != null && n.priority() == Priority.EMERGENCY && !active.contains(kind)) return true;
		}
		return false;
	}

	// Handling

	/** The activity handling a need; the need is cleared when it finishes DONE (re-detected if still true). */
	public Activity handle(Need need) {
		Kind kind = need.kind();
		Activity inner = build(need);
		active.add(kind);
		return new Activity() {
			private boolean over;

			@Override
			public Status tick() {
				Status s = inner.tick();
				if (s != Status.RUNNING) finish(s == Status.DONE);
				return s;
			}

			private void finish(boolean done) {
				if (over) return;
				over = true;
				active.remove(kind);
				detected.remove(kind);
				if (done || ONE_SHOT.contains(kind)) raised.remove(kind);
			}

			@Override public String failure() { return inner.failure(); }
			@Override public String missingItem() { return inner.missingItem(); }
			@Override public boolean atSafePoint() { return inner.atSafePoint(); }

			@Override
			public void abort() {
				inner.abort();
				if (!over) {
					over = true;
					active.remove(kind);
				}
			}
		};
	}

	private Activity build(Need need) {
		BuildSettings s = ctx.settings;
		return switch (need.kind()) {
			case HUNGRY -> new Eat(this::fedForNextLoad);
			case VERY_HUNGRY -> Steps.seq(Steps.when(() -> Inventory.food() <= 0, this::refillFood), () -> new Eat(this::fedForNextLoad));
			case FOOD_LOW -> refillFood();
			case TOOL_LOW -> "spare".equals(need.detail()) ? refetchSpare() : toolService();
			case TOOL_CRITICAL -> toolService();
			case TOOL_MISSING -> fetchPickaxe();
			case LEVER_ON -> new Mend(ctx, this, false);
			case TOTEM_MISSING -> Steps.seq(Steps.when(() -> !Inventory.totemInOffhand(), this::fetchTotem));
			case LOW_HEALTH -> Steps.seq(
				() -> Steps.select(this, Hands.PICKAXE),
				() -> Steps.walk(ctx.walker, ctx.cell.safeSpot()),
				Steps.when(() -> Inventory.food() <= 0, this::refillFood),
				() -> regenerate());
			case MOB_ATTACK -> s.weapon != null && carries(s.weapon) ? Threats.killAura() : Steps.seq(
				() -> Steps.select(this, Hands.PICKAXE),
				this::retreat,
				() -> Steps.waitUntil(this, () -> false, 10_000, null));
			case PLAYER_ATTACK -> s.onPlayerAttack == BuildSettings.OnPlayerAttack.DISCONNECT
				? Threats.disconnect(this, "MapArtist: attacked by a player (" + need.detail() + ")")
				: Steps.seq(
					() -> Steps.select(this, Hands.PICKAXE),
					() -> Steps.walk(ctx.walker, ctx.cell.safeSpot()),
					() -> quiet(30_000, 300_000));
			case STRANGER -> s.onStranger == BuildSettings.OnStranger.DISCONNECT
				? Threats.disconnect(this, "MapArtist: stranger in visual range (" + need.detail() + ")")
				: s.onStranger == BuildSettings.OnStranger.PAUSE
				? Steps.seq(() -> Steps.select(this, Hands.PICKAXE), () -> quiet(30_000, Long.MAX_VALUE))
				: Steps.done();
			case DEATH -> recoverDeath();
			case MAP_MOVED -> Containers.arrange();
			case MAP_SELECTED -> Steps.select(this, Hands.PICKAXE);
			case SERVER_RESTARTING -> Steps.seq(
				() -> Steps.select(this, Hands.PICKAXE),
				() -> Steps.waitUntil(this, () -> !Proxy.getInstance().isConnected(), 600_000, null));
			case INVENTORY_FULL -> unload();
			case ELYTRA -> elytraService();
		};
	}

	/** Eaten enough: full, or no more fits without waste and the next load leaves food above 7. */
	private boolean fedForNextLoad() {
		EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
		if (p == null) return true;
		int nutrition = Math.max(1, Inventory.foodNutrition());
		return p.getFood() >= 20 || (p.getFood() > 20 - nutrition && predictedFood(p) > 7);
	}

	/** Look-ahead for the next load (§6.2): eat / mend / swap before it if it would cross a threshold. */
	public void planAhead(int blocksToMine, double metersToWalk) {
		// Sprinting 0.1 per meter, mining 0.005 per block, a sprint-jump (0.2) every ~4.5 m on long walks
		double exhaustion = metersToWalk * 0.1 + blocksToMine * 0.005;
		if (ctx.settings.sprintJump && metersToWalk > 20) exhaustion += metersToWalk / 4.5 * 0.2;
		lookExhaustion = exhaustion;
		ItemStack tool = Hotbar.stack(Inventory.PICKAXE);
		int need = (int) Math.ceil(blocksToMine / (double) (Items.unbreaking(tool) + 1));
		int max = Items.maxDurability(tool);
		// A load that needs more than half a fresh tool cannot be served by swapping either: it gets mended or swapped as it goes
		lookToolNeed = max > 0 ? Math.min(need, max / 2) : need;
	}

	// Handlers

	private boolean carries(String itemId) {
		return Hotbar.find(st -> itemId.equals(Items.id(st)), true) >= 0;
	}

	/** One stack of food from foodChest into hotbar 7. An empty chest is reported and only fails at food 3 or below. */
	private Activity refillFood() {
		BlockPos chest = ctx.task.foodChest;
		if (chest == null) {
			ctx.reporter.warn("no food chest", null);
			foodChestEmptyUntil = System.currentTimeMillis() + FOOD_CHEST_RECHECK_MS;
			return Steps.done();
		}
		int want = Math.max(1, 64 - Inventory.food());
		Activity take = Containers.take(chest, Items.FOOD_TEST, Items.BEST_FOOD, want, Inventory.FOOD);
		return new Activity() {
			@Override
			public Status tick() {
				Status s = take.tick();
				if (s != Status.FAILED) return s;
				foodChestEmptyUntil = System.currentTimeMillis() + FOOD_CHEST_RECHECK_MS;
				ctx.reporter.warn("food chest empty", null);
				ctx.reporter.supply(Map.of(Items.FOOD, 64));
				return Eat.food() <= 3 ? Status.FAILED : Status.DONE;
			}

			@Override public String failure() { return "food chest empty"; }
			@Override public String missingItem() { return Items.FOOD; }
			@Override public boolean atSafePoint() { return take.atSafePoint(); }
			@Override public void abort() { take.abort(); }
		};
	}

	/** Eats to full and waits until health is back to 16 (§6.2 low health). Fails after 5 min without getting there. */
	private Activity regenerate() {
		return new Activity() {
			private long start;
			private Eat eat;

			@Override
			public Status tick() {
				if (start == 0) start = System.currentTimeMillis();
				EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
				Float hp = p == null ? null : p.getHealth();
				if (eat != null) {
					Status s = eat.tick();
					if (s == Status.RUNNING) return s;
					eat = null;
				}
				if (hp != null && hp >= HEALTH_RESUME) return Status.DONE;
				if (System.currentTimeMillis() - start > 300_000) return Status.FAILED;
				if (p != null && p.getFood() < 20 && Inventory.food() > 0) {
					eat = Eat.toFull();
					return Status.RUNNING;
				}
				Hands.still(ServiceLayer.this);
				return Status.RUNNING;
			}

			@Override public String failure() { return "health does not regenerate"; }
			@Override public boolean atSafePoint() { return eat == null || eat.atSafePoint(); }
			@Override public void abort() { if (eat != null) eat.abort(); }
		};
	}

	/** Away from a mob: 10 blocks south along the lane when on it, else 10 blocks straight away from the mob. */
	private Activity retreat() {
		int cx = ctx.cell.centerX();
		if (Math.abs(BOT.getX() - (cx + 0.5)) <= 3) return Steps.walk(ctx.walker, cx, null, (int) Math.floor(BOT.getZ()) + 10, Walker.Options.DEFAULT);
		Entity mob = Threats.hostileNear(16);
		double dx = 0, dz = 1;
		if (mob != null) {
			dx = BOT.getX() - mob.getX();
			dz = BOT.getZ() - mob.getZ();
			double len = Math.hypot(dx, dz);
			if (len < 1.0E-3) {
				dx = 0;
				dz = 1;
			} else {
				dx /= len;
				dz /= len;
			}
		}
		return Steps.walk(ctx.walker, (int) Math.floor(BOT.getX() + dx * 10), null, (int) Math.floor(BOT.getZ() + dz * 10), Walker.Options.DEFAULT);
	}

	/** Stands still until no stranger has been in visual range for {@code quietMs} (DONE), at most {@code maxMs}. */
	private Activity quiet(long quietMs, long maxMs) {
		return new Activity() {
			private long start, clearSince;

			@Override
			public Status tick() {
				long now = System.currentTimeMillis();
				if (start == 0) start = now;
				if (Threats.strangerNear() != null) clearSince = 0;
				else if (clearSince == 0) clearSince = now;
				if ((clearSince != 0 && now - clearSince >= quietMs) || now - start >= maxMs) return Status.DONE;
				Hands.still(ServiceLayer.this);
				return Status.RUNNING;
			}

			@Override public void abort() {}
		};
	}

	// Elytra (§6.4)

	/** Below this a non-mending elytra (or one the bath did not mend) is swapped: about two of the longest bounces. */
	static final int ELYTRA_WORN_OUT = ElytraTravel.need(400);
	/** Below this a mending elytra is mended at the bath. */
	static final int ELYTRA_MEND = 150;
	/** No elytra fetch attempt before this time (the dump chest had none usable). */
	private long elytraUnavailableUntil;

	private static boolean bounceOn() {
		return plugin.kelvinlby.mapartist.MapArtistPlugin.CONFIG.get().engine.elytraBounce;
	}

	private boolean mendable() {
		return Elytra.kitMending() && ctx.task.xpBath != null;
	}

	/**
	 * The elytra need: a mending one is mended at the bath (with any damaged mending tool); one still worn out after
	 * that, or a non-mending one, goes back into dumpChest and the best one there is taken; then the kit's elytra is
	 * worn ({@link #wearElytra}). None usable there: a warning, no retry for 10 minutes, and the walks walk.
	 */
	private Activity elytraService() {
		return Steps.seq(
			() -> Elytra.worn() && mendable() && Elytra.wornDurability() < ELYTRA_MEND ? new Mend(ctx, this, true) : null,
			Steps.when(() -> Elytra.worn() && Elytra.wornDurability() < ELYTRA_WORN_OUT, this::swapElytra),
			Steps.when(() -> Elytra.kitDurability() < 0, this::takeElytra),
			this::wearElytra);
	}

	/** The worn-out elytra off and into dumpChest (it stays there), the best one there taken. */
	private Activity swapElytra() {
		BlockPos dump = ctx.task.dumpChest;
		return Steps.seq(
			Elytra::clearChest,
			Steps.when(() -> Elytra.carriedSlot() >= 0 && Elytra.kitDurability() < ELYTRA_WORN_OUT,
				() -> Containers.put(dump, Elytra.carriedSlot())),
			Steps.when(() -> Elytra.kitDurability() < 0, this::takeElytra));
	}

	/**
	 * The best elytra from dumpChest into a free slot (recorded as the dump's, to go back at RESTORE); none, or only
	 * worn-out ones: put back, a warning, no retry for 10 minutes.
	 */
	private Activity takeElytra() {
		int free = Elytra.freeMainSlot();
		if (free < 0) return Steps.done();
		Activity take = Containers.take(ctx.task.dumpChest, Elytra::is, Items.BEST_TOOL, 1, free);
		return Steps.seq(() -> new Activity() {
			@Override
			public Status tick() {
				Status s = take.tick();
				if (s == Status.RUNNING) return s;
				if (s == Status.DONE && Elytra.carriedSlot() >= 0) {
					ctx.record.elytraFromDump = true;
					save();
				}
				if (s == Status.FAILED || Elytra.kitDurability() < ELYTRA_WORN_OUT) {
					elytraUnavailableUntil = now() + 600_000;
					ctx.reporter.warn(s == Status.FAILED ? "no elytra in the dump chest" : "only worn-out elytras in the dump chest",
						s == Status.FAILED ? take.failure() : String.valueOf(Elytra.kitDurability()));
				}
				return Status.DONE;
			}

			@Override public boolean atSafePoint() { return take.atSafePoint(); }
			@Override public void abort() { take.abort(); }
		}, Steps.when(() -> Elytra.carriedSlot() >= 0 && Elytra.kitDurability() < ELYTRA_WORN_OUT,
			() -> Containers.put(ctx.task.dumpChest, Elytra.carriedSlot())));
	}

	/**
	 * A carried elytra put on for the rest of the task. A chestplate (or anything else) worn on the chest goes into
	 * dumpChest first and is recorded ({@code record.chestplate}), to be worn again at RESTORE.
	 */
	private Activity wearElytra() {
		if (Elytra.worn() || Elytra.carriedSlot() < 0) return null;
		BlockPos dump = ctx.task.dumpChest;
		String armor = Items.id(Elytra.chest());
		if (armor == null) return Elytra.putOn();
		if (ctx.record.chestplate != null) return Steps.fail("a chestplate is parked already, another is worn", null);
		return Steps.seq(
			Elytra::clearChest,
			() -> Containers.put(dump, slotOf(armor)),
			() -> {
				ctx.record.chestplate = armor;
				save();
				return null;
			},
			Elytra::putOn);
	}

	/** RESTORE: the parked chestplate back from dumpChest and worn. Not there: a warning, and the record is cleared. */
	private Activity restoreChestplate() {
		String armor = ctx.record.chestplate;
		Activity take = Containers.take(ctx.task.dumpChest, armor::equals, Items.BEST_TOOL, 1, Elytra.freeMainSlot());
		return Steps.seq(() -> new Activity() {
			@Override
			public Status tick() {
				Status s = take.tick();
				if (s == Status.FAILED) {
					ctx.reporter.warn("chestplate not in the dump chest", armor);
					ctx.record.chestplate = null;
					save();
					return Status.DONE;
				}
				return s;
			}

			@Override public boolean atSafePoint() { return take.atSafePoint(); }
			@Override public void abort() { take.abort(); }
		}, Steps.when(() -> ctx.record.chestplate != null && Elytra.chest() == null && slotOf(armor) >= 0,
			() -> Elytra.wear(() -> slotOf(armor))), () -> {
			ctx.record.chestplate = null;
			save();
			return null;
		});
	}

	/** The first player slot (9..44) holding this item, or -1. */
	private static int slotOf(String item) {
		for (int i = Inventory.MAIN_START; i < Inventory.OFFHAND; i++) if (item.equals(Inventory.item(i))) return i;
		return -1;
	}

	private static final Tool[] OPTIONAL_TOOLS = {Tool.SHOVEL, Tool.AXE};
	/** Per tool kind: no fetch attempt before this time (the dump chest had none, or only worn ones). */
	private final long[] toolUnavailableUntil = new long[Tool.values().length];

	/** Missing, or not enough durability left for the next load above the reserve. */
	private boolean toolLow(Tool t) {
		int d = t.durability();
		return d < 0 || d <= Inventory.wornAt(ctx.settings.toolReserve) || d - lookToolNeed < ctx.settings.toolReserve + 1;
	}

	/**
	 * §6.4: pickaxe, shovel and axe at once. If a low one has mending, the xp bath first, which mends every damaged
	 * mending tool in turn; then each tool still low (or missing) is swapped at dumpChest - the pickaxe from a carried
	 * spare when there is one.
	 */
	private Activity toolService() {
		Mend[] mend = new Mend[1];
		Steps.Seq seq = Steps.seq(
			() -> {
				if (ctx.task.xpBath == null) return null;
				for (Tool t : Tool.values()) if (t.durability() >= 0 && t.mending() && toolLow(t)) return mend[0] = new Mend(ctx, this, true);
				return null;
			},
			Steps.when(() -> mend[0] != null && !mend[0].gained(), () -> {
				ctx.reporter.warn(mend[0].leverMissing() ? "xp bath lever missing" : "xp bath gives nothing", null);
				return null;
			}),
			Steps.when(() -> toolLow(Tool.PICKAXE), () -> {
				int spare = spareSlot();
				return spare != SPARE_SLOT_NONE ? swapInPlace(spare) : swapAtDump(Tool.PICKAXE);
			}));
		for (Tool t : OPTIONAL_TOOLS) {
			seq.then(Steps.when(() -> now() >= toolUnavailableUntil[t.ordinal()] && toolLow(t), () -> swapAtDump(t)));
		}
		return seq;
	}

	private static long now() {
		return System.currentTimeMillis();
	}

	/** Container slot (9-35, 37-44) of a carried spare pickaxe with durability above the reserve, or -1. */
	private int spareSlot() {
		for (int slot = Hotbar.MAIN_START; slot <= Inventory.MAP; slot++) {
			if (slot == Inventory.PICKAXE || slot == Inventory.MAP) continue;
			ItemStack st = Hotbar.stack(slot);
			if (Items.isPickaxe(Items.id(st)) && Items.durability(st) > ctx.settings.toolReserve + lookToolNeed) return slot;
		}
		return SPARE_SLOT_NONE;
	}

	/** Swaps a carried spare into hotbar 0 (the worn one goes to the spare's slot; it is returned at the next depot). */
	private Activity swapInPlace(int spareSlot) {
		return new Activity() {
			private int ticks;
			private boolean sent;

			@Override
			public Status tick() {
				Hands.still(ServiceLayer.this);
				if (!sent) {
					if (INVENTORY.hasActiveRequest()) return ++ticks > 100 ? Status.FAILED : Status.RUNNING;
					INVENTORY.submit(InventoryActionRequest.builder().owner(ServiceLayer.this).priority(Walker.INVENTORY_PRIORITY)
						.actions(new MoveToHotbarSlot(spareSlot, MoveToHotbarAction.from(Hands.PICKAXE))).build());
					sent = true;
					ticks = 0;
					return Status.RUNNING;
				}
				if (Inventory.toolDurability() > ctx.settings.toolReserve + lookToolNeed) return Status.DONE;
				return ++ticks > 40 ? Status.FAILED : Status.RUNNING;
			}

			@Override public String failure() { return "could not swap in the spare pickaxe"; }
			@Override public void abort() {}
		};
	}

	/** The worn tool into dumpChest, the one of its kind with the most durability back into its slot. */
	private Activity swapAtDump(Tool t) {
		return Steps.seq(
			Steps.when(() -> t.durability() >= 0, () -> Containers.put(ctx.task.dumpChest, t.slot)),
			() -> t == Tool.PICKAXE ? takePickaxe() : takeTool(t));
	}

	/**
	 * A shovel or axe from dumpChest into its slot. None there, or the best one is low as well: a warning and no
	 * further try for 10 minutes; the editor mines with what it has (the pickaxe, or the bare hand) meanwhile.
	 */
	private Activity takeTool(Tool t) {
		Activity take = Containers.take(ctx.task.dumpChest, t::is, Items.BEST_TOOL, 1, t.slot);
		return new Activity() {
			@Override
			public Status tick() {
				Status s = take.tick();
				if (s == Status.RUNNING) return s;
				if (s == Status.FAILED || toolLow(t)) {
					toolUnavailableUntil[t.ordinal()] = now() + 600_000;
					ctx.reporter.warn(s == Status.FAILED ? "no " + t.label + " in the dump chest" : "only worn " + t.label + "s in the dump chest",
						s == Status.FAILED ? take.failure() : String.valueOf(t.durability()));
				}
				return Status.DONE;
			}

			@Override public boolean atSafePoint() { return take.atSafePoint(); }
			@Override public void abort() { take.abort(); }
		};
	}

	private Activity takePickaxe() {
		return supplied(Containers.take(ctx.task.dumpChest, Items.PICKAXE_TEST, Items.BEST_TOOL, 1, Inventory.PICKAXE), Items.PICKAXE, "no pickaxe in the dump chest");
	}

	/** A pickaxe into hotbar 0: one carried elsewhere is arranged in, else one is fetched from dumpChest. */
	private Activity fetchPickaxe() {
		return Steps.seq(
			Steps.when(() -> Hotbar.find(st -> Items.isPickaxe(Items.id(st)), true) >= 0, Containers::arrange),
			Steps.when(() -> Inventory.toolDurability() < 0, this::takePickaxe));
	}

	private Activity fetchTotem() {
		return supplied(Containers.take(ctx.task.dumpChest, Items.TOTEM_TEST, Items.ANY, 1, Inventory.OFFHAND), Items.TOTEM, "no totem in the dump chest");
	}

	/** With settings.spareTool: worn spares back to dumpChest, a good one taken into a free slot. */
	private Activity refetchSpare() {
		Steps.Seq seq = Steps.seq();
		for (int slot = Hotbar.MAIN_START; slot <= Hotbar.MAIN_END; slot++) {
			int s = slot;
			seq.then(Steps.when(() -> {
				ItemStack st = Hotbar.stack(s);
				return Items.isPickaxe(Items.id(st)) && Items.durability(st) <= ctx.settings.toolReserve + lookToolNeed;
			}, () -> Containers.put(ctx.task.dumpChest, s)));
		}
		return seq.then(Steps.when(() -> spareSlot() == SPARE_SLOT_NONE, () -> {
			int free = freeMainSlot();
			if (free < 0) return Steps.done();
			return optional(Containers.take(ctx.task.dumpChest, Items.PICKAXE_TEST, Items.BEST_TOOL, 1, free), "no spare pickaxe in the dump chest");
		}));
	}

	private static int freeMainSlot() {
		for (int slot = Hotbar.MAIN_START; slot <= Hotbar.MAIN_END; slot++) if (Hotbar.empty(Hotbar.stack(slot))) return slot;
		return -1;
	}

	/**
	 * Inventory full while mining (§6.2): blocks go back to their restock chests by type, most carried first, until 4
	 * slots are free; types without a restock chest go to dumpChest.
	 */
	private Activity unload() {
		Steps.Seq seq = Steps.seq();
		List<Map.Entry<String, Integer>> carried = new ArrayList<>(Inventory.blocks().entrySet());
		carried.sort(Comparator.comparingInt((Map.Entry<String, Integer> e) -> e.getValue()).reversed());
		for (Map.Entry<String, Integer> e : carried) {
			String item = e.getKey();
			seq.then(Steps.when(() -> Inventory.freeBlockSlots() < 4 && Inventory.count(item) > 0, () -> {
				BlockPos chest = ctx.task.restockChests.get(item);
				BlockPos to = chest != null ? chest : ctx.task.dumpChest;
				Activity deposit = Containers.deposit(to, Map.of(item, Integer.MAX_VALUE));
				if (chest == null || to.equals(ctx.task.dumpChest)) return deposit;
				// Restock chest full: into dumpChest instead, with a warning
				return new Activity() {
					private Activity current = deposit;
					private boolean fallback;

					@Override
					public Status tick() {
						Status s = current.tick();
						if (s != Status.FAILED || fallback) return s;
						fallback = true;
						ctx.reporter.warn("restock chest full", item);
						current = Containers.deposit(ctx.task.dumpChest, Map.of(item, Integer.MAX_VALUE));
						return Status.RUNNING;
					}

					@Override public String failure() { return current.failure(); }
					@Override public boolean atSafePoint() { return current.atSafePoint(); }
					@Override public void abort() { current.abort(); }
				};
			}));
		}
		return seq;
	}

	/** On FAILED: ask the website for the item and fail with it as missingItem. */
	private Activity supplied(Activity inner, String item, String reason) {
		return new Activity() {
			@Override
			public Status tick() {
				Status s = inner.tick();
				if (s == Status.FAILED) ctx.reporter.supply(Map.of(item, 1));
				return s;
			}

			@Override public String failure() { return reason; }
			@Override public String missingItem() { return item; }
			@Override public boolean atSafePoint() { return inner.atSafePoint(); }
			@Override public void abort() { inner.abort(); }
		};
	}

	/** On FAILED: warn and finish DONE (optional kit). */
	private Activity optional(Activity inner, String warning) {
		return new Activity() {
			@Override
			public Status tick() {
				Status s = inner.tick();
				if (s != Status.FAILED) return s;
				ctx.reporter.warn(warning, inner.failure());
				return Status.DONE;
			}

			@Override public boolean atSafePoint() { return inner.atSafePoint(); }
			@Override public void abort() { inner.abort(); }
		};
	}

	/**
	 * RECOVER_DROPS (§6.2 death): wait for the respawn, re-equip, walk back, collect the map first and then everything
	 * else around the death position. FAILED "map lost" when the map is not back in the inventory.
	 */
	private Activity recoverDeath() {
		BlockPos at = ctx.record.deathPos;
		BooleanSupplier alive = () -> {
			EntityPlayer p = CACHE.getPlayerCache().getThePlayer();
			return p != null && p.getHealth() != null && p.getHealth() > 0;
		};
		Steps.Seq seq = Steps.seq(
			() -> Steps.waitUntil(this, alive, 120_000, "not respawned"),
			this::equip);
		if (at == null) return seq;
		BlockPos min = at.offset(-4, -3, -4), max = at.offset(4, 3, 4);
		long left = 300_000 - (System.currentTimeMillis() - ctx.record.deathTimeMs);
		if (left < 60_000) ctx.reporter.warn("death drops may despawn soon", left / 1000 + " s left");
		return seq
			// the trip is to pick up the drops: a bounce only while far, the last stretch on foot
			.then(() -> Steps.walkNear(ctx.walker, at.getX(), null, at.getZ(), Walker.Options.DEFAULT, Collector.ON_FOOT))
			.then(Steps.when(() -> ctx.record.mapId != null, () -> new Collector(ctx, min, max, Set.of(Items.FILLED_MAP))))
			.then(() -> new Collector(ctx, min, max, null))
			.then(Containers::arrange)
			.then(() -> {
				Integer mapId = ctx.record.mapId;
				boolean haveMap = mapId == null || MapView.slotsWith(mapId).length > 0;
				ctx.record.deathPos = null;
				save();
				if (haveMap) return Steps.done();
				ctx.reporter.warn("map lost", mapId);
				return Steps.fail("map lost", null);
			});
	}

	// PREPARE / RESTORE kit (§4.1)

	/** PREPARE.DUMP_INVENTORY: deposit everything not in the layout into dumpChest, recording it in record.originalItems. */
	/** The xp bath until the player has this many levels (after mending what it mends): RENAME's level for the anvil. */
	public Activity gainLevels(int levels) {
		return new Mend(ctx, this, true, levels);
	}

	public Activity dumpInventory() {
		return Steps.seq(Steps.when(() -> !Inventory.blocks().isEmpty(), () -> {
			Containers.Transfer t = Containers.depositAll(ctx.task.dumpChest, id -> !Inventory.protectedItem(id));
			return new Activity() {
				@Override
				public Status tick() {
					Status s = t.tick();
					if (s == Status.DONE) record(t.moved());
					return s;
				}

				@Override public String failure() { return t.failure() != null ? t.failure() : "dump chest full"; }
				@Override public String missingItem() { return t.missingItem(); }
				@Override public boolean atSafePoint() { return t.atSafePoint(); }
				@Override public void abort() { t.abort(); }
			};
		}));
	}

	private void record(Map<String, Integer> moved) {
		Map<String, Integer> all = new LinkedHashMap<>();
		for (TaskRecord.ItemCount c : ctx.record.originalItems) all.merge(c.item(), c.count(), Integer::sum);
		if (moved != null) moved.forEach((item, n) -> { if (n != null && n > 0) all.merge(item, n, Integer::sum); });
		ctx.record.originalItems = new ArrayList<>();
		all.forEach((item, n) -> ctx.record.originalItems.add(new TaskRecord.ItemCount(item, n)));
		save();
	}

	/**
	 * PREPARE.EQUIP: the best pickaxe, shovel and axe (only the pickaxe is required), the extra tool and the spare if
	 * set, a totem into the offhand, a stack of food.
	 */
	public Activity equip() {
		BuildSettings s = ctx.settings;
		Steps.Seq seq = Steps.seq(
			Containers::arrange,
			Steps.when(() -> Inventory.toolDurability() < 0, this::takePickaxe));
		for (Tool t : OPTIONAL_TOOLS) seq.then(Steps.when(() -> t.durability() < 0, () -> takeTool(t)));
		if (!s.tools.isEmpty()) {
			String tool = s.tools.get(0);
			seq.then(Steps.when(() -> !tool.equals(Items.id(Hotbar.stack(Inventory.EXTRA_TOOL))),
				() -> optional(Containers.take(ctx.task.dumpChest, tool::equals, Items.BEST_TOOL, 1, Inventory.EXTRA_TOOL), "tool not in the dump chest: " + tool)));
		}
		return seq
			.then(Steps.when(() -> s.spareTool && spareSlot() == SPARE_SLOT_NONE && freeMainSlot() >= 0,
				() -> optional(Containers.take(ctx.task.dumpChest, Items.PICKAXE_TEST, Items.BEST_TOOL, 1, freeMainSlot()), "no spare pickaxe in the dump chest")))
			.then(Steps.when(() -> !Inventory.totemInOffhand(), this::fetchTotem))
			.then(Steps.when(() -> bounceOn() && Elytra.kitDurability() < 0 && Elytra.freeMainSlot() >= 0, this::takeElytra))
			.then(Steps.when(() -> Inventory.food() < 64 && ctx.task.foodChest != null,
				() -> supplied(Containers.take(ctx.task.foodChest, Items.FOOD_TEST, Items.BEST_FOOD, 64 - Inventory.food(), Inventory.FOOD),
					Items.FOOD, "no food in the food chest")))
			.then(Containers::arrange)
			.then(Steps.when(ServiceLayer::bounceOn, this::wearElytra));
	}

	/** RESTORE's inventory part: tools and spare food back, original items back if settings.restoreInventory, lever off. */
	public Activity returnKit() {
		BuildSettings s = ctx.settings;
		BlockPos dump = ctx.task.dumpChest;
		Steps.Seq seq = Steps.seq(
			() -> Steps.select(this, Hands.PICKAXE),
			Steps.when(() -> ctx.record.leverOn && ctx.task.xpBath != null, () -> new Mend(ctx, this, false)),
			Steps.when(() -> !Hotbar.empty(Hotbar.stack(Inventory.PICKAXE)), () -> Containers.put(dump, Inventory.PICKAXE)));
		for (Tool t : OPTIONAL_TOOLS) seq.then(Steps.when(() -> t.durability() >= 0, () -> Containers.put(dump, t.slot)));
		// the dump's elytra back into it; the bot's own stays worn unless its chestplate goes back on (then it is carried)
		seq.then(Steps.when(() -> Elytra.worn() && (ctx.record.elytraFromDump || ctx.record.chestplate != null), Elytra::clearChest));
		seq.then(Steps.when(() -> ctx.record.elytraFromDump && Elytra.carriedSlot() >= 0, () -> Containers.put(dump, Elytra.carriedSlot())));
		seq.then(() -> {
			ctx.record.elytraFromDump = false;
			save();
			return null;
		});
		seq.then(Steps.when(() -> ctx.record.chestplate != null, this::restoreChestplate));
		seq.then(Steps.when(() -> s.tools.contains(Items.id(Hotbar.stack(Inventory.EXTRA_TOOL))), () -> Containers.put(dump, Inventory.EXTRA_TOOL)));
		for (int slot = Hotbar.MAIN_START; slot <= Hotbar.MAIN_END; slot++) {
			int sl = slot;
			seq.then(Steps.when(() -> Tool.of(Items.id(Hotbar.stack(sl))) != null, () -> Containers.put(dump, sl)));
		}
		return seq
			.then(Steps.when(() -> Inventory.food() > 0 && ctx.task.foodChest != null, () -> Containers.put(ctx.task.foodChest, Inventory.FOOD)))
			.then(Steps.when(() -> s.restoreInventory && !ctx.record.originalItems.isEmpty(), () -> {
				Map<String, Integer> want = new LinkedHashMap<>();
				for (TaskRecord.ItemCount c : ctx.record.originalItems) want.merge(c.item(), c.count(), Integer::sum);
				Containers.Transfer t = Containers.withdraw(dump, want);
				return new Activity() {
					@Override
					public Status tick() {
						Status st = t.tick();
						if (st == Status.FAILED) ctx.reporter.warn("original items not all taken back", t.failure());
						if (st != Status.RUNNING) {
							ctx.record.originalItems = new ArrayList<>();
							save();
							return Status.DONE;
						}
						return st;
					}

					@Override public boolean atSafePoint() { return t.atSafePoint(); }
					@Override public void abort() { t.abort(); }
				};
			}));
	}
}
