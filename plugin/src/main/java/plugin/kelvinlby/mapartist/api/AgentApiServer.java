package plugin.kelvinlby.mapartist.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zenith.Proxy;
import com.zenith.module.api.Module;
import plugin.kelvinlby.mapartist.BuildConstants;
import plugin.kelvinlby.mapartist.config.ConfigStore;
import plugin.kelvinlby.mapartist.module.MapArtistModule;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
 *   <li>{@code GET /v1/info} - protocol version and agent identity</li>
 *   <li>{@code GET /v1/status} - runtime state snapshot</li>
 *   <li>{@code GET /v1/settings}, {@code PUT /v1/settings} - website-editable settings, saved immediately</li>
 *   <li>{@code GET /v1/events} - Server-Sent Events stream of status and settings</li>
 * </ul>
 */
public final class AgentApiServer {
    /** Major version of the wire protocol. Bump on any incompatible change, together with the spec and the website. */
    public static final int PROTOCOL_VERSION = 1;
    private static final long EVENT_INTERVAL_MS = 1000;

    private final ConfigStore store;
    private HttpServer server;
    private ExecutorService executor;

    public AgentApiServer(ConfigStore store) {
        this.store = store;
    }

    public synchronized void start() throws IOException {
        var api = store.get().api;
        server = HttpServer.create(new InetSocketAddress(api.host, api.port), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/v1/info", ex -> handle(ex, "GET", this::info));
        server.createContext("/v1/status", ex -> handle(ex, "GET", e -> sendJson(e, 200, status().toString())));
        server.createContext("/v1/settings", this::settings);
        server.createContext("/v1/events", ex -> handle(ex, "GET", this::events));
        server.createContext("/", ex -> handle(ex, null, e -> sendJson(e, 404, error("Not found"))));
        server.start();
        LOG.info("Agent API listening on http://{}:{}/v1/", api.host, api.port);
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

    /** Streams {@code status} every second and {@code settings} whenever they change, until the client goes away or the server stops. */
    private void events(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, 0);
        OutputStream out = ex.getResponseBody();
        String lastSettings = null;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                String settings = store.settingsJson();
                if (!settings.equals(lastSettings)) {
                    writeEvent(out, "settings", settings);
                    lastSettings = settings;
                }
                writeEvent(out, "status", status().toString());
                Thread.sleep(EVENT_INTERVAL_MS);
            }
        } catch (IOException | InterruptedException ignored) {
            // client disconnected or server stopping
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

        obj.add("player", online ? player() : null);
        obj.add("task", null); // no task execution yet
        return obj;
    }

    private static JsonObject player() {
        var p = new JsonObject();
        var profile = CACHE.getProfileCache().getProfile();
        p.addProperty("username", profile != null ? profile.getName() : null);
        var worldName = CACHE.getChunkCache().getWorldName();
        p.addProperty("dimension", worldName != null ? worldName.asString() : null);
        var pc = CACHE.getPlayerCache();
        p.addProperty("x", pc.getX());
        p.addProperty("y", pc.getY());
        p.addProperty("z", pc.getZ());
        var self = pc.getThePlayer();
        p.addProperty("health", self != null ? self.getHealth() : null);
        p.addProperty("food", self != null ? self.getFood() : null);
        return p;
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

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
    }
}
