package plugin.kelvinlby.mapartist.account;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.zenith.Proxy;
import com.zenith.event.client.ClientLoginFailedEvent;
import com.zenith.event.client.MsaDeviceCodeLoginEvent;
import com.zenith.feature.whitelist.PlayerEntry;
import com.zenith.network.client.Authenticator;
import com.zenith.util.config.Config.Authentication.AccountType;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.TaskRunner;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.EVENT_BUS;
import static com.zenith.Globals.PLAYER_LISTS;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * Account swap (protocol/agent-api.md "Account"): the Minecraft account is ZenithProxy's own, logged in by ZenithProxy's
 * own Microsoft device-code flow. Tokens stay in ZenithProxy's auth cache on this machine: nothing secret crosses the
 * agent API, only the sign-in link and code the person signing in needs.
 * <p>
 * A swap:
 * <ol>
 *   <li>HANDOVER: the build machine gives a running task back ({@link TaskRunner#handover()}): map to the product
 *       chest, blocks to their chests, kit and the account's own items back. The task waits PAUSED(account swap).</li>
 *   <li>RECONNECT: disconnect (a manual disconnect, so AutoReconnect stays out), clear the auth cache (always: no
 *       account is ever kept for later), device-code login type.</li>
 *   <li>LOGIN: connect; ZenithProxy asks for a device code and posts it ({@code MsaDeviceCodeLoginEvent}); status shows
 *       it until someone signs in with it. On success the account is online and the task resumes with it (VALIDATE,
 *       PREPARE, then from the map bytes); on failure or expiry the agent stays offline without an account.</li>
 * </ol>
 * A logout is a swap without the LOGIN: the account gives the task back and is signed out; the agent stays offline.
 * <p>
 * Accounts ZenithProxy adds to its whitelist on login ({@code whitelist.autoAddClient}) are removed again when the
 * account is swapped out, so a former account cannot connect to the proxy and control the next one.
 */
public final class AccountSwap {
    public enum Phase { IDLE, HANDOVER, RECONNECT, LOGIN }

    /** Longest wait for the handover (it needs ticks: a stuck bot must not block the swap forever). */
    private static final long HANDOVER_TIMEOUT_MIN = 10;
    private static final long DISCONNECT_WAIT_MS = 15_000;

    private volatile Phase phase = Phase.IDLE;
    private volatile boolean logout;
    private volatile MsaDeviceCode code;
    private volatile String error;
    /** The saved sign-in for the swap under way, or null (device code). Cleared once used. */
    private volatile String refreshToken;
    /** Changed by every request: a stale worker gives up. */
    private long generation;

    public AccountSwap() {
        // ZenithProxy writes its auth cache (the account's Microsoft refresh token) with default permissions, again on
        // every background refresh: keep it readable by this user only
        Thread.ofVirtual().name("map-artist-auth-cache-perms").start(() -> {
            while (true) {
                privateAuthCache();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        EVENT_BUS.subscribe(this,
            of(MsaDeviceCodeLoginEvent.class, this::onDeviceCode),
            of(ClientLoginFailedEvent.class, e -> { if (phase == Phase.LOGIN) error = "Login failed"; }));
    }

    public boolean swapping() {
        return phase != Phase.IDLE;
    }

    /**
     * Starts a swap. With a Microsoft refresh token (saved by the website) the new account is signed in from it, through
     * ZenithProxy's own MinecraftAuth and auth cache; without one ZenithProxy asks for a device-code sign-in.
     * IllegalStateException while a swap is under way. The token is kept in memory until used, never logged or returned.
     */
    public synchronized void swap(String refreshToken) {
        start(false);
        this.refreshToken = refreshToken == null || refreshToken.isBlank() ? null : refreshToken;
    }

    /** Signs the account out (after the handover); the agent stays offline. IllegalStateException while a swap is under way. */
    public synchronized void logout() {
        start(true);
    }

    /**
     * Stops a swap: during HANDOVER the handover finishes and the same account carries on; during LOGIN the login is
     * cancelled and the agent stays offline without an account. False when nothing could be cancelled (RECONNECT).
     */
    public synchronized boolean cancel() {
        switch (phase) {
            case IDLE -> { return true; }
            case HANDOVER -> {
                generation++;
                phase = Phase.IDLE;
                error = "Swap cancelled";
                return true;
            }
            case LOGIN -> {
                generation++;
                Proxy proxy = Proxy.getInstance();
                if (proxy != null) proxy.cancelLogin();
                code = null;
                phase = Phase.IDLE;
                error = "Login cancelled";
                return true;
            }
            default -> { return false; }
        }
    }

    private void start(boolean logoutOnly) {
        if (phase != Phase.IDLE) throw new IllegalStateException("An account swap is under way (" + phase + ")");
        long gen = ++generation;
        logout = logoutOnly;
        refreshToken = null;
        error = null;
        code = null;
        phase = Phase.HANDOVER;
        LOG.info("MapArtist: account {} requested", logoutOnly ? "logout" : "swap");
        TaskRunner tasks = MapArtistPlugin.TASKS;
        CompletableFuture<Void> handover = tasks == null ? CompletableFuture.completedFuture(null) : tasks.handover();
        Thread.ofVirtual().name("map-artist-account-swap").start(() -> {
            try {
                handover.get(HANDOVER_TIMEOUT_MIN, TimeUnit.MINUTES);
            } catch (TimeoutException e) {
                LOG.warn("MapArtist: handover took over {} minutes; swapping anyway", HANDOVER_TIMEOUT_MIN);
            } catch (Exception e) {
                LOG.warn("MapArtist: handover failed; swapping anyway", e);
            }
            reconnect(gen);
        });
    }

    private void reconnect(long gen) {
        synchronized (this) {
            if (gen != generation) return; // cancelled
            phase = Phase.RECONNECT;
        }
        try {
            Proxy proxy = Proxy.getInstance();
            forgetWhitelisted();
            proxy.disconnect(); // "Manual Disconnect": AutoReconnect does not reconnect after it
            long until = System.currentTimeMillis() + DISCONNECT_WAIT_MS;
            while ((proxy.isConnected() || (proxy.getClient() != null && !proxy.getClient().isTerminalState()))
                && System.currentTimeMillis() < until) Thread.sleep(100);
            Authenticator.INSTANCE.clearAuthCache();
            var auth = CONFIG.authentication;
            if (auth.accountType != AccountType.DEVICE_CODE && auth.accountType != AccountType.DEVICE_CODE_WITHOUT_DEVICE_TOKEN
                && auth.accountType != AccountType.PRISM) {
                auth.accountType = AccountType.DEVICE_CODE;
            }
            auth.openBrowserOnLogin = false; // the link goes to the website, not to a browser on this machine
            com.zenith.Globals.saveConfig();
            if (logout) {
                LOG.info("MapArtist: account signed out");
                finish(gen, null);
                return;
            }
            synchronized (this) {
                if (gen != generation) return;
                phase = Phase.LOGIN;
            }
            String saved = refreshToken;
            refreshToken = null;
            if (saved != null && !signIn(saved)) {
                finish(gen, "The saved Microsoft sign-in was refused: add the account again");
                return;
            }
            Set<UUID> before = whitelistUuids();
            proxy.connect(); // blocks through the device-code login; posts ClientLoginFailedEvent on failure
            if (gen != generation) return;
            if (proxy.isConnected()) {
                Set<UUID> added = whitelistUuids();
                added.removeAll(before);
                if (!added.isEmpty()) MapArtistPlugin.CONFIG.update(c -> added.forEach(id -> c.autoWhitelisted.add(id.toString())));
                LOG.info("MapArtist: account swapped");
                finish(gen, null);
            } else {
                finish(gen, error != null ? error : "Login failed or the code expired");
            }
        } catch (Exception e) {
            LOG.error("MapArtist: account swap failed", e);
            finish(gen, "Swap failed: " + e.getMessage());
        }
    }

    /**
     * Builds ZenithProxy's auth cache from a Microsoft refresh token, the way ZenithProxy would after a device-code
     * sign-in: MinecraftAuth's default Java application (the same as ZenithProxy's device-code type), the cache file
     * written, the configured username set to the profile so ZenithProxy's login uses the cache.
     */
    private static boolean signIn(String refreshToken) {
        try {
            var session = net.raphimc.minecraftauth.java.JavaAuthManager.create(Authenticator.INSTANCE.createHttpClient()).login(refreshToken);
            session.getMinecraftToken().getUpToDateUnchecked();
            var profile = session.getMinecraftProfile().getUpToDateUnchecked();
            session.getMinecraftPlayerCertificates().getUpToDateUnchecked();
            Authenticator.INSTANCE.saveAuthCache(session);
            privateAuthCache();
            Authenticator.INSTANCE.updateConfig(session);
            com.zenith.Globals.saveConfig();
            LOG.info("MapArtist: signed in as {} from the saved sign-in", profile.getName());
            return true;
        } catch (Exception e) {
            // the message only: never the request (it carries the token)
            LOG.warn("MapArtist: saved sign-in refused: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /** Owner read/write only on ZenithProxy's auth cache file (POSIX file systems; elsewhere left to the OS). */
    static void privateAuthCache() {
        java.nio.file.Path file = Authenticator.AUTH_CACHE_FILE.toPath();
        try {
            if (!java.nio.file.Files.exists(file)) return;
            var want = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
            if (!java.nio.file.Files.getPosixFilePermissions(file).equals(want)) java.nio.file.Files.setPosixFilePermissions(file, want);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            // not POSIX, or the file is being replaced: next round
        }
    }

    private synchronized void finish(long gen, String problem) {
        if (gen != generation) return;
        code = null;
        error = problem;
        phase = Phase.IDLE;
    }

    private void onDeviceCode(MsaDeviceCodeLoginEvent event) {
        if (phase == Phase.LOGIN) code = event.deviceCode();
    }

    private static void forgetWhitelisted() {
        var ids = java.util.List.copyOf(MapArtistPlugin.CONFIG.get().autoWhitelisted);
        if (ids.isEmpty()) return;
        for (String id : ids) {
            try {
                PLAYER_LISTS.getWhitelist().remove(UUID.fromString(id));
            } catch (RuntimeException e) {
                LOG.warn("MapArtist: could not remove a swapped-out account from the whitelist", e);
            }
        }
        try {
            MapArtistPlugin.CONFIG.update(c -> c.autoWhitelisted.clear());
        } catch (java.io.IOException e) {
            LOG.warn("MapArtist: could not save the config", e);
        }
    }

    private static Set<UUID> whitelistUuids() {
        Set<UUID> out = new HashSet<>();
        try {
            for (PlayerEntry e : PLAYER_LISTS.getWhitelist().entries()) if (e.getUuid() != null) out.add(e.getUuid());
        } catch (RuntimeException e) {
            LOG.warn("MapArtist: could not read the whitelist", e);
        }
        return out;
    }

    /** {@code status.account}. Never holds a token: the sign-in link and code are what the person signing in types. */
    public JsonObject status() {
        var obj = new JsonObject();
        Proxy proxy = Proxy.getInstance();
        boolean online = proxy != null && proxy.isConnected();
        var profile = online ? CACHE.getProfileCache().getProfile() : null;
        if (profile != null) {
            obj.addProperty("uuid", profile.getId() != null ? profile.getId().toString() : null);
            obj.addProperty("name", profile.getName());
        } else {
            obj.add("uuid", JsonNull.INSTANCE);
            boolean signedIn = Authenticator.AUTH_CACHE_FILE.exists() || CONFIG.authentication.accountType == AccountType.OFFLINE;
            String name = CONFIG.authentication.username;
            if (signedIn && name != null && !name.isBlank()) obj.addProperty("name", name);
            else obj.add("name", JsonNull.INSTANCE);
        }
        obj.addProperty("signedIn", online || Authenticator.AUTH_CACHE_FILE.exists() || CONFIG.authentication.accountType == AccountType.OFFLINE);
        Phase p = phase;
        if (p == Phase.IDLE) {
            obj.add("swap", JsonNull.INSTANCE);
        } else {
            var swap = new JsonObject();
            swap.addProperty("state", p.name());
            swap.addProperty("logout", logout);
            MsaDeviceCode c = code;
            if (p == Phase.LOGIN && c != null && c.getExpireTimeMs() > System.currentTimeMillis()) {
                var login = new JsonObject();
                login.addProperty("url", c.getDirectVerificationUri());
                login.addProperty("verificationUri", c.getVerificationUri());
                login.addProperty("code", c.getUserCode());
                login.addProperty("expiresAt", c.getExpireTimeMs());
                swap.add("login", login);
            } else {
                swap.add("login", JsonNull.INSTANCE);
            }
            obj.add("swap", swap);
        }
        String e = error;
        if (e != null) obj.addProperty("error", e);
        else obj.add("error", JsonNull.INSTANCE);
        return obj;
    }
}
