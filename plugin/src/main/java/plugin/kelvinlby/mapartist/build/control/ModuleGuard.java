package plugin.kelvinlby.mapartist.build.control;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.zenith.module.api.Module;
import com.zenith.module.impl.AntiAFK;
import com.zenith.module.impl.AutoArmor;
import com.zenith.module.impl.AutoDrop;
import com.zenith.module.impl.AutoEat;
import com.zenith.module.impl.AutoFish;
import com.zenith.module.impl.AutoMend;
import com.zenith.module.impl.AutoOmen;
import com.zenith.module.impl.AutoRespawn;
import com.zenith.module.impl.AutoTotem;
import com.zenith.module.impl.Click;
import com.zenith.module.impl.KillAura;
import com.zenith.module.impl.SpawnPatrol;
import com.zenith.module.impl.Spook;
import com.zenith.module.impl.Tasks;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.zenith.Globals.BARITONE;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.MODULE;
import static com.zenith.Globals.saveConfigAsync;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Remembers, changes and restores ZenithProxy module settings for a task (build-state-machine.md §4.1 GUARD_MODULES).
 * For the task: AutoMend off, AutoEat on (hungerThreshold 6, emergency net only), AutoTotem on, AutoRespawn on,
 * <b>AntiAFK off</b> and every other module that moves, looks, swings or switches items on its own while the bot works
 * (SpawnPatrol, AutoFish, Spinbot...) off. Saved values go to {@code TaskRecord.savedModules}, so a restart can restore them.
 * <p>
 * Decisions for every ZenithProxy 26.3 module (there is no Spinbot in 26.3):
 * <ul>
 *   <li><b>off:</b> AntiAFK (walks, sneaks, jumps, rotates, swings), SpawnPatrol (walks, attacks), AutoFish (rotates,
 *       uses a rod), Spook (rotates to players), KillAura (rotates, swings, switches to a weapon; the machine may turn it
 *       on itself for mobs, §6.2), AutoOmen (switches to and drinks bottles), AutoDrop (throws items), Tasks (runs
 *       scheduled commands, which can start Click, the pathfinder or anything else), AutoMend (moves the pickaxe into
 *       the offhand, where the totem belongs);</li>
 *   <li><b>Click</b> is always enabled; its {@code holdLeftClick}, {@code holdRightClick} and {@code holdSneak} are set false;</li>
 *   <li><b>on:</b> AutoEat (with {@code hungerThreshold = 6}), AutoTotem, AutoRespawn;</li>
 *   <li><b>saved, paused only while gliding:</b> AutoArmor (only equips better armor; welcome after a death), but it
 *       takes a worn elytra off for any chestplate carried, so {@link #autoArmor} pauses it while the elytra is worn for a
 *       bounce with a chestplate in the inventory;</li>
 *   <li><b>untouched:</b> AutoDisconnect, AutoReconnect,
 *       ActiveHours, Requeue, SessionTimeLimit, QueueWarning (connection management), ActionLimiter, AntiKick, AntiLeak,
 *       CoordObfuscation (act on connected players only), AutoReply, Spammer, ExtraChat, ChatHistory, VisualRange,
 *       ReplayMod (chat, alerts, recording; no movement or items).</li>
 * </ul>
 * The ZenithProxy pathfinder is not a module: {@link #apply} stops a running goal once (nothing to restore).
 * <p>
 * {@code server.spectator.allowSpectator} is saved here too, though {@link ControlLock} forces and restores it: the
 * lock keeps its saved value in memory only, so this copy is what survives a restart.
 * <p>
 * After a change the affected modules are re-synced with {@code Module.syncEnabledFromConfig()} and the config is
 * saved, as ZenithProxy's own commands do. Call on the client tick thread.
 */
public final class ModuleGuard {
	private ModuleGuard() {}

	private static final String ALLOW_SPECTATOR = "server.spectator.allowSpectator";
	private static final String AUTO_ARMOR = "client.extra.autoArmor.enabled";

	/** One config value: key in the saved JSON, its module (re-synced after a change), accessors, the task's value or null. */
	private record Setting(String key, Class<? extends Module> module, Supplier<Boolean> getBool, Consumer<Boolean> setBool,
						   Supplier<Integer> getInt, Consumer<Integer> setInt, JsonPrimitive task) {
		static Setting bool(String key, Class<? extends Module> module, Supplier<Boolean> get, Consumer<Boolean> set, Boolean task) {
			return new Setting(key, module, get, set, null, null, task == null ? null : new JsonPrimitive(task));
		}

		static Setting integer(String key, Class<? extends Module> module, Supplier<Integer> get, Consumer<Integer> set, Integer task) {
			return new Setting(key, module, null, null, get, set, task == null ? null : new JsonPrimitive(task));
		}

		JsonPrimitive current() {
			return getBool != null ? new JsonPrimitive(getBool.get()) : new JsonPrimitive(getInt.get());
		}

		void set(JsonElement value) {
			if (setBool != null) setBool.accept(value.getAsBoolean());
			else setInt.accept(value.getAsInt());
		}
	}

	private static final List<Setting> SETTINGS = List.of(
		Setting.bool("client.extra.antiafk.enabled", AntiAFK.class,
			() -> CONFIG.client.extra.antiafk.enabled, v -> CONFIG.client.extra.antiafk.enabled = v, false),
		Setting.bool("client.extra.spawnPatrol.enabled", SpawnPatrol.class,
			() -> CONFIG.client.extra.spawnPatrol.enabled, v -> CONFIG.client.extra.spawnPatrol.enabled = v, false),
		Setting.bool("client.extra.autoFish.enabled", AutoFish.class,
			() -> CONFIG.client.extra.autoFish.enabled, v -> CONFIG.client.extra.autoFish.enabled = v, false),
		Setting.bool("client.extra.spook.enabled", Spook.class,
			() -> CONFIG.client.extra.spook.enabled, v -> CONFIG.client.extra.spook.enabled = v, false),
		Setting.bool("client.extra.killAura.enabled", KillAura.class,
			() -> CONFIG.client.extra.killAura.enabled, v -> CONFIG.client.extra.killAura.enabled = v, false),
		Setting.bool("client.extra.autoOmen.enabled", AutoOmen.class,
			() -> CONFIG.client.extra.autoOmen.enabled, v -> CONFIG.client.extra.autoOmen.enabled = v, false),
		Setting.bool("client.extra.autoDrop.enabled", AutoDrop.class,
			() -> CONFIG.client.extra.autoDrop.enabled, v -> CONFIG.client.extra.autoDrop.enabled = v, false),
		Setting.bool("client.extra.tasks.enabled", Tasks.class,
			() -> CONFIG.client.extra.tasks.enabled, v -> CONFIG.client.extra.tasks.enabled = v, false),
		Setting.bool("client.extra.click.holdLeftClick", Click.class,
			() -> CONFIG.client.extra.click.holdLeftClick, v -> CONFIG.client.extra.click.holdLeftClick = v, false),
		Setting.bool("client.extra.click.holdRightClick", Click.class,
			() -> CONFIG.client.extra.click.holdRightClick, v -> CONFIG.client.extra.click.holdRightClick = v, false),
		Setting.bool("client.extra.click.holdSneak", Click.class,
			() -> CONFIG.client.extra.click.holdSneak, v -> CONFIG.client.extra.click.holdSneak = v, false),
		Setting.bool("client.extra.autoMend.enabled", AutoMend.class,
			() -> CONFIG.client.extra.autoMend.enabled, v -> CONFIG.client.extra.autoMend.enabled = v, false),
		Setting.bool("client.extra.autoEat.enabled", AutoEat.class,
			() -> CONFIG.client.extra.autoEat.enabled, v -> CONFIG.client.extra.autoEat.enabled = v, true),
		Setting.integer("client.extra.autoEat.hungerThreshold", AutoEat.class,
			() -> CONFIG.client.extra.autoEat.hungerThreshold, v -> CONFIG.client.extra.autoEat.hungerThreshold = v, 6),
		Setting.bool("client.extra.autoTotem.enabled", AutoTotem.class,
			() -> CONFIG.client.extra.autoTotem.enabled, v -> CONFIG.client.extra.autoTotem.enabled = v, true),
		Setting.bool("client.extra.autoRespawn.enabled", AutoRespawn.class,
			() -> CONFIG.client.extra.autoRespawn.enabled, v -> CONFIG.client.extra.autoRespawn.enabled = v, true),
		// paused by autoArmor(false) while an elytra is worn; saved so that restore puts the user's value back
		Setting.bool(AUTO_ARMOR, AutoArmor.class,
			() -> CONFIG.client.extra.autoArmor.enabled, v -> CONFIG.client.extra.autoArmor.enabled = v, null),
		// forced and restored by ControlLock; saved here only so that a restart still knows the user's value
		Setting.bool(ALLOW_SPECTATOR, null,
			() -> CONFIG.server.spectator.allowSpectator, v -> CONFIG.server.spectator.allowSpectator = v, null)
	);

	/** What the current (not yet restored) apply saved, so a second apply with null keeps the first save. */
	private static JsonObject applied;

	/** Save the current settings and apply the task's. Returns the saved values. Applying twice keeps the first save. */
	public static synchronized JsonObject apply(JsonObject alreadySaved) {
		JsonObject base = alreadySaved != null ? alreadySaved : applied;
		JsonObject saved = base != null ? base.deepCopy() : new JsonObject();
		for (Setting s : SETTINGS) {
			if (saved.has(s.key)) continue;
			JsonPrimitive now = s.current();
			if (s.key.equals(ALLOW_SPECTATOR)) {
				Boolean beforeLock = ControlLock.savedAllowSpectator();
				if (beforeLock != null) now = new JsonPrimitive(beforeLock);
			}
			saved.add(s.key, now);
		}
		Set<Class<? extends Module>> touched = new LinkedHashSet<>();
		for (Setting s : SETTINGS) {
			if (s.task == null) continue;
			s.set(s.task);
			if (s.module != null) touched.add(s.module);
		}
		// after a restart the lock only knows the forced value; give it the user's
		JsonElement allow = saved.get(ALLOW_SPECTATOR);
		if (allow != null && allow.isJsonPrimitive()) ControlLock.restoreAllowSpectatorTo(allow.getAsBoolean());
		sync(touched);
		try {
			if (BARITONE.isActive()) {
				LOG.info("Stopping the ZenithProxy pathfinder for the task");
				BARITONE.stop();
			}
		} catch (Exception e) {
			LOG.warn("Could not stop the ZenithProxy pathfinder", e);
		}
		saveConfigAsync();
		applied = saved;
		LOG.info("Modules guarded for the task (saved {})", saved);
		return saved.deepCopy();
	}

	/** Put back what {@link #apply} saved. */
	public static synchronized void restore(JsonObject saved) {
		if (saved == null) saved = applied;
		if (saved == null) return;
		Set<Class<? extends Module>> touched = new LinkedHashSet<>();
		for (Setting s : SETTINGS) {
			JsonElement value = saved.get(s.key);
			if (value == null || !value.isJsonPrimitive()) continue;
			try {
				if (s.key.equals(ALLOW_SPECTATOR) && ControlLock.locked()) {
					// the lock still forces it; it puts this value back when it is released
					ControlLock.restoreAllowSpectatorTo(value.getAsBoolean());
					continue;
				}
				s.set(value);
				if (s.module != null) touched.add(s.module);
			} catch (RuntimeException e) {
				LOG.warn("Could not restore {} to {}", s.key, value, e);
			}
		}
		sync(touched);
		saveConfigAsync();
		applied = null;
		LOG.info("Module settings restored ({})", saved);
	}

	/**
	 * AntiAFK on while the task is PAUSED and idle (keeps 2b2t's AFK kick away), off while working. Does not touch the
	 * saved value.
	 */
	public static synchronized void antiAfk(boolean on) {
		if (CONFIG.client.extra.antiafk.enabled == on) return;
		CONFIG.client.extra.antiafk.enabled = on;
		sync(Set.of(AntiAFK.class));
		saveConfigAsync();
	}

	/**
	 * AutoArmor paused (false) while the elytra is worn with a chestplate carried, else back to the user's value as
	 * {@link #apply} saved it. Outside a guarded task it does nothing.
	 */
	public static synchronized void autoArmor(boolean on) {
		if (applied == null) return;
		JsonElement saved = applied.get(AUTO_ARMOR);
		boolean want = on && saved != null && saved.isJsonPrimitive() && saved.getAsBoolean();
		if (CONFIG.client.extra.autoArmor.enabled == want) return;
		CONFIG.client.extra.autoArmor.enabled = want;
		sync(Set.of(AutoArmor.class));
		saveConfigAsync();
	}

	private static void sync(Set<Class<? extends Module>> modules) {
		for (Class<? extends Module> c : modules) {
			try {
				Module m = MODULE.get(c);
				if (m != null) m.syncEnabledFromConfig();
			} catch (RuntimeException e) {
				LOG.warn("Could not sync module {}", c.getSimpleName(), e);
			}
		}
	}
}
