package plugin.kelvinlby.mapartist.api;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zenith.Proxy;
import com.zenith.module.api.Module;
import plugin.kelvinlby.mapartist.BuildConstants;
import plugin.kelvinlby.mapartist.MapArtistPlugin;
import plugin.kelvinlby.mapartist.build.BuildTask;
import plugin.kelvinlby.mapartist.build.TaskRunner;
import plugin.kelvinlby.mapartist.build.Yard;
import plugin.kelvinlby.mapartist.build.io.MapView;
import plugin.kelvinlby.mapartist.config.ConfigStore;
import plugin.kelvinlby.mapartist.module.MapArtistModule;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.MODULE;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The agent API: the plugin's only control surface, called by the MapArtist website.
 * Built on the JDK's {@code com.sun.net.httpserver}, so nothing extra is shaded into the jar.
 * <p>
 * The wire format is specified in {@code protocol/agent-api.md} at the repo root; keep the two in step.
 * Every route needs {@code Authorization: Bearer <api.token>}.
 * <ul>
 *   <li>{@code GET /v2/info} - protocol version and agent identity</li>
 *   <li>{@code GET /v2/status} - runtime state snapshot</li>
 *   <li>{@code GET /v2/settings}, {@code PUT /v2/settings} - website-editable settings, saved immediately</li>
 *   <li>{@code PUT /v2/task}, {@code DELETE /v2/task}, {@code POST /v2/task/release-control}, {@code GET /v2/task/map} - the build task</li>
 *   <li>{@code GET /v2/events} - Server-Sent Events stream of status, settings and task events</li>
 *   <li>{@code POST /v2/account/swap}, {@code DELETE /v2/account/swap}, {@code POST /v2/account/logout} - account swap
 *   through ZenithProxy's own device-code login ({@link plugin.kelvinlby.mapartist.account.AccountSwap}); no token is
 *   ever sent or returned</li>
 * </ul>
 * No route carries a world coordinate: the platform lives only in the local config ({@link plugin.kelvinlby.mapartist.build.Yard}).
 */
public final class AgentApiServer {
    /** Major version of the wire protocol. Bump on any incompatible change, together with the spec and the website. */
    public static final int PROTOCOL_VERSION = 2;
    /** URL prefix of this protocol version. */
    private static final String P = "/v" + PROTOCOL_VERSION;
    private static final long EVENT_INTERVAL_MS = 1000;
    /** Task events kept per open stream before the oldest are dropped (a stuck client must not grow memory). */
    private static final int EVENT_QUEUE_LIMIT = 1000;
    /** Serializes task records; nulls are written so {@code paused: null}, {@code mapId: null} are explicit. */
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private final ConfigStore store;
    private HttpServer server;
    private ExecutorService executor;
    /** One queue of pending {@code event: task} lines per open {@code /v2/events} stream. */
    private final Set<BlockingQueue<String>> streams = ConcurrentHashMap.newKeySet();
    /** The TaskRunner our listener is registered on; {@link MapArtistPlugin#TASKS} may be set after we start. */
    private TaskRunner listening;

    public AgentApiServer(ConfigStore store) {
        this.store = store;
    }

    public synchronized void start() throws IOException {
        var api = store.get().api;
        server = HttpServer.create(new InetSocketAddress(api.host, api.port), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext(P + "/info", ex -> handle(ex, "GET", this::info));
        // an older website asks /v1/info first: answer it, so it shows this agent as incompatible instead of unreachable
        server.createContext("/v1/info", ex -> handle(ex, "GET", this::info));
        server.createContext(P + "/status", ex -> handle(ex, "GET", e -> sendJson(e, 200, status().toString())));
        server.createContext(P + "/settings", this::settings);
        server.createContext(P + "/task/release-control", ex -> handle(ex, "POST", this::releaseControl));
        server.createContext(P + "/task/map", ex -> handle(ex, "GET", this::taskMap));
        server.createContext(P + "/task", this::task);
        server.createContext(P + "/events", ex -> handle(ex, "GET", this::events));
        server.createContext(P + "/account/swap", this::accountSwap);
        server.createContext(P + "/account/logout", ex -> handle(ex, "POST", e -> accountStart(e, true)));
        server.createContext("/", ex -> handle(ex, null, e -> sendJson(e, 404, error("Not found"))));
        server.start();
        tasks(); // registers the task listener if the runner already exists
        LOG.info("Agent API listening on http://{}:{}{}/", api.host, api.port, P);
    }

    public synchronized void stop() {
        if (server == null) return;
        server.stop(0);
        executor.shutdownNow();
        server = null;
        LOG.info("Agent API stopped");
    }

    // ---- routes ----

    private void info(HttpExchange ex) throws IOException {
        var obj = new JsonObject();
        obj.addProperty("protocol", PROTOCOL_VERSION);
        obj.addProperty("agentId", store.get().agentId);
        obj.addProperty("pluginVersion", BuildConstants.VERSION);
        obj.addProperty("mcVersion", BuildConstants.MC_VERSION);
        sendJson(ex, 200, obj.toString());
    }

    private void settings(HttpExchange ex) throws IOException {
        if (!"PUT".equals(ex.getRequestMethod())) {
            handle(ex, "GET", e -> sendJson(e, 200, store.settingsJson()));
            return;
        }
        handle(ex, "PUT", e -> {
            String body = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                store.replaceSettings(body);
            } catch (JsonParseException bad) {
                sendJson(e, 400, error(bad.getMessage()));
                return;
            }
            syncModule();
            sendJson(e, 200, store.settingsJson());
        });
    }

    private void task(HttpExchange ex) {
        if ("DELETE".equals(ex.getRequestMethod())) {
            handle(ex, "DELETE", e -> {
                TaskRunner runner = tasks();
                if (runner == null) { noRunner(e); return; }
                runner.cancel();
                sendEmpty(e, 204);
            });
            return;
        }
        handle(ex, "PUT", e -> {
            TaskRunner runner = tasks();
            if (runner == null) { noRunner(e); return; }
            var platform = store.get().platform;
            if (!platform.configured) {
                sendJson(e, 503, error("No platform configured: fill in platform in plugins/map-artist/config.json"));
                return;
            }
            String body = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            BuildTask task;
            try {
                task = parseTask(body);
            } catch (JsonParseException | IllegalArgumentException bad) {
                sendJson(e, 400, error(bad.getMessage()));
                return;
            }
            Yard.apply(task, platform);
            try {
                runner.start(task);
            } catch (IllegalStateException busy) {
                sendJson(e, 409, error(busy.getMessage() != null ? busy.getMessage() : "A task is already running"));
                return;
            } catch (IllegalArgumentException bad) {
                sendJson(e, 400, error(bad.getMessage()));
                return;
            }
            sendJson(e, 200, GSON.toJson(runner.status()));
        });
    }

    /** POST starts a swap (202 with status.account, 409 while one runs); DELETE cancels it (204, 409 when it cannot be). */
    private void accountSwap(HttpExchange ex) {
        if ("DELETE".equals(ex.getRequestMethod())) {
            handle(ex, "DELETE", e -> {
                var swap = MapArtistPlugin.ACCOUNTS;
                if (swap == null) { sendJson(e, 503, error("Account swapping is not available")); return; }
                if (swap.cancel()) sendEmpty(e, 204);
                else sendJson(e, 409, error("The account is reconnecting; try again in a moment"));
            });
            return;
        }
        handle(ex, "POST", e -> accountStart(e, false));
    }

    /** Body of a swap: optional {@code {"refreshToken": "..."}} (a saved Microsoft sign-in). */
    private void accountStart(HttpExchange ex, boolean logout) throws IOException {
        var swap = MapArtistPlugin.ACCOUNTS;
        if (swap == null) { sendJson(ex, 503, error("Account swapping is not available")); return; }
        String token = null;
        if (!logout) {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!body.isEmpty()) {
                try {
                    var obj = GSON.fromJson(body, JsonObject.class);
                    var t = obj == null ? null : obj.get("refreshToken");
                    if (t != null && !t.isJsonNull()) token = t.getAsString();
                } catch (RuntimeException bad) {
                    sendJson(ex, 400, error("Expected {\"refreshToken\": string} or no body"));
                    return;
                }
            }
        }
        try {
            if (logout) swap.logout();
            else swap.swap(token);
        } catch (IllegalStateException busy) {
            sendJson(ex, 409, error(busy.getMessage()));
            return;
        }
        sendJson(ex, 202, swap.status().toString());
    }

    /** The colors of the current task's map, as ZenithProxy's map cache holds them; 404 while there is none. */
    private void taskMap(HttpExchange ex) throws IOException {
        TaskRunner runner = tasks();
        if (runner == null) { noRunner(ex); return; }
        var status = runner.status();
        Integer mapId = status == null ? null : status.mapId();
        byte[] colors = mapId == null ? null : MapView.colors(mapId);
        if (colors == null) {
            sendJson(ex, 404, error("No map"));
            return;
        }
        var obj = new JsonObject();
        obj.addProperty("mapId", mapId);
        obj.addProperty("colors", Base64.getEncoder().encodeToString(colors));
        sendJson(ex, 200, obj.toString());
    }

    private void releaseControl(HttpExchange ex) throws IOException {
        TaskRunner runner = tasks();
        if (runner == null) { noRunner(ex); return; }
        runner.releaseControl();
        sendEmpty(ex, 204);
    }

    /**
     * Parses a {@code PUT /v2/task} body and runs the cheap structural checks; the machine's VALIDATE state does the rest
     * (§1). The site (cell, chests, stations, airplace) is not part of the request: {@link Yard#apply} fills it in from the
     * config. Gson maps an unknown enum constant to null, so enum settings are checked here.
     */
    static BuildTask parseTask(String body) {
        BuildTask task = GSON.fromJson(body, BuildTask.class);
        if (task == null) throw new IllegalArgumentException("Empty body");
        if (task.taskId == null || task.taskId.isBlank()) throw new IllegalArgumentException("taskId is required");
        if (task.blueprint == null) throw new IllegalArgumentException("blueprint is required");
        byte[] bp = task.blueprintBytes(); // throws IllegalArgumentException on bad base64 or length
        if (task.palette == null) task.palette = new java.util.LinkedHashMap<>();
        if (task.palette.isEmpty()) {
            // no palette: every color the blueprint uses is a token, any block of that color (VALIDATE rejects color 0)
            java.util.TreeSet<Integer> colors = new java.util.TreeSet<>();
            for (byte b : bp) if ((b & 0xff) >> 2 != 0) colors.add((b & 0xff) >> 2);
            for (int c : colors) task.palette.put(c, plugin.kelvinlby.mapartist.build.io.Items.COLOR + c);
        }
        if (task.name != null) {
            // the anvil's name: printable text, at most 50 characters (vanilla's limit)
            String n = task.name.replaceAll("\\p{Cntrl}", "").strip();
            task.name = n.length() > 50 ? n.substring(0, 50) : n;
        }
        var s = task.settings;
        if (s == null) throw new IllegalArgumentException("settings must be an object (omit it for defaults)");
        if (s.recycle == null || s.onDefect == null || s.onMapLost == null || s.onPlayerAttack == null
            || s.onStranger == null || s.cleanup == null)
            throw new IllegalArgumentException("settings has an unknown or null enum value");
        if (s.tools == null) s.tools = new java.util.ArrayList<>();
        return task;
    }

    private static void noRunner(HttpExchange ex) throws IOException {
        sendJson(ex, 503, error("Task execution is not available on this agent yet"));
    }

    /**
     * The task runner, or null. Registers this server's event listener the first time a given runner is seen, since
     * {@link MapArtistPlugin#TASKS} may be set after the API server started.
     */
    private TaskRunner tasks() {
        TaskRunner runner = MapArtistPlugin.TASKS;
        if (runner == null) return null;
        synchronized (this) {
            if (listening != runner) {
                listening = runner;
                runner.addListener(event -> {
                    if (MapArtistPlugin.TASKS != runner) return; // a replaced runner (should not happen)
                    String json = GSON.toJson(event);
                    for (BlockingQueue<String> queue : streams) {
                        while (!queue.offer(json)) queue.poll(); // full: drop the oldest
                    }
                });
            }
        }
        return runner;
    }

    /** Streams {@code status} every second and {@code settings} whenever they change, until the client goes away or the server stops. */
    private void events(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        BlockingQueue<String> taskEvents = new LinkedBlockingQueue<>(EVENT_QUEUE_LIMIT);
        streams.add(taskEvents);
        String lastSettings = null;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                tasks();
                String settings = store.settingsJson();
                if (!settings.equals(lastSettings)) {
                    writeEvent(out, "settings", settings);
                    lastSettings = settings;
                }
                writeEvent(out, "status", status().toString());
                // until the next status is due, send task events as they come
                long next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EVENT_INTERVAL_MS);
                for (long left; (left = next - System.nanoTime()) > 0; ) {
                    String event = taskEvents.poll(left, TimeUnit.NANOSECONDS);
                    if (event != null) writeEvent(out, "task", event);
                }
            }
        } catch (IOException | InterruptedException ignored) {
            // client disconnected or server stopping
        } finally {
            streams.remove(taskEvents);
        }
    }

    // ---- state ----

    private JsonObject status() {
        var obj = new JsonObject();
        obj.addProperty("agentId", store.get().agentId);
        Module module = MODULE.get(MapArtistModule.class);
        obj.addProperty("moduleEnabled", module != null && module.isEnabled());

        var conn = new JsonObject();
        Proxy proxy = Proxy.getInstance();
        boolean online = proxy != null && proxy.isConnected();
        conn.addProperty("online", online);
        var server = com.zenith.Globals.CONFIG.client.server;
        conn.addProperty("server", server.address + ":" + server.port);
        conn.addProperty("inQueue", proxy != null && proxy.isInQueue());
        conn.addProperty("queuePosition", proxy != null ? proxy.getQueuePosition() : 0);
        obj.add("connection", conn);
        obj.addProperty("platform", store.get().platform.configured);

        obj.add("player", online ? player(store.get().platform) : null);
        TaskRunner runner = tasks();
        obj.add("task", runner != null ? tree(runner.status()) : JsonNull.INSTANCE);
        obj.add("inventory", runner != null ? tree(runner.inventory()) : JsonNull.INSTANCE);
        var swap = MapArtistPlugin.ACCOUNTS;
        if (swap != null) obj.add("account", swap.status());
        return obj;
    }

    /**
     * The platform view the website draws, relative to the cell's center (doc/platform.md): the cell and its north
     * strip, the lane down to row 255 and the yard. Outside it the position is not reported.
     */
    private static final double VIEW_MIN_X = -66, VIEW_MAX_X = 66, VIEW_MIN_Z = -66, VIEW_MAX_Z = 194;

    /**
     * {@code player.platformPos}: where the bot stands relative to its own cell's center ({@code x - 128a},
     * {@code z - 128b}), to 0.1 block, for the website's platform view. Only in the overworld, with a platform
     * configured, and inside the view; else null. Never a world coordinate: the cell itself is not reported.
     */
    private static JsonElement platformPos(plugin.kelvinlby.mapartist.config.MapArtistConfig.Platform platform, String dimension) {
        if (platform == null || !platform.configured || !"minecraft:overworld".equals(dimension)) return JsonNull.INSTANCE;
        var pc = CACHE.getPlayerCache();
        double x = pc.getX() - 128.0 * platform.a, z = pc.getZ() - 128.0 * platform.b;
        if (!(x >= VIEW_MIN_X && x < VIEW_MAX_X && z >= VIEW_MIN_Z && z < VIEW_MAX_Z)) return JsonNull.INSTANCE;
        var pos = new JsonObject();
        pos.addProperty("x", Math.round(x * 10) / 10.0);
        pos.addProperty("z", Math.round(z * 10) / 10.0);
        return pos;
    }

    private static JsonObject player(plugin.kelvinlby.mapartist.config.MapArtistConfig.Platform platform) {
        var p = new JsonObject();
        var profile = CACHE.getProfileCache().getProfile();
        p.addProperty("username", profile != null ? profile.getName() : null);
        p.addProperty("uuid", profile != null && profile.getId() != null ? profile.getId().toString() : null);
        var worldName = CACHE.getChunkCache().getWorldName();
        p.addProperty("dimension", worldName != null ? worldName.asString() : null);
        var self = CACHE.getPlayerCache().getThePlayer();
        p.addProperty("health", self != null ? self.getHealth() : null);
        p.addProperty("food", self != null ? self.getFood() : null);
        p.add("platformPos", platformPos(platform, worldName != null ? worldName.asString() : null));
        return p;
    }

    private static JsonElement tree(Object value) {
        return value == null ? JsonNull.INSTANCE : GSON.toJsonTree(value);
    }

    /** Pushes the config's enabled flag to the module. */
    private static void syncModule() {
        Module module = MODULE.get(MapArtistModule.class);
        if (module != null) module.syncEnabledFromConfig();
    }

    // ---- plumbing ----

    private interface Handler {
        void handle(HttpExchange ex) throws IOException;
    }

    /** Checks the token and method, runs the handler, always closes the exchange. A null method accepts any. */
    private void handle(HttpExchange ex, String method, Handler handler) {
        try (ex) {
            if (!authorized(ex)) {
                ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                sendJson(ex, 401, error("Missing or wrong bearer token"));
                return;
            }
            if (method != null && !method.equals(ex.getRequestMethod())) {
                sendJson(ex, 405, error("Method not allowed"));
                return;
            }
            handler.handle(ex);
        } catch (Exception e) {
            LOG.error("Error handling {} {}", ex.getRequestMethod(), ex.getRequestURI(), e);
        }
    }

    private boolean authorized(HttpExchange ex) {
        String header = ex.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) return false;
        byte[] given = header.substring(7).trim().getBytes(StandardCharsets.UTF_8);
        byte[] expected = store.get().api.token.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(given, expected);
    }

    private static void writeEvent(OutputStream out, String event, String data) throws IOException {
        out.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String error(String message) {
        var obj = new JsonObject();
        obj.addProperty("error", String.valueOf(message));
        return obj.toString();
    }

    private static void sendEmpty(HttpExchange ex, int status) throws IOException {
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, -1);
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
    }
}
