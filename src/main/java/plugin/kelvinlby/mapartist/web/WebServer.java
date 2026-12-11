package plugin.kelvinlby.mapartist.web;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zenith.module.api.Module;
import plugin.kelvinlby.mapartist.config.ConfigStore;
import plugin.kelvinlby.mapartist.module.MapArtistModule;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.zenith.Globals.MODULE;
import static plugin.kelvinlby.mapartist.MapArtistPlugin.LOG;

/**
 * The plugin's only control surface: a small HTTP server built on the JDK's
 * {@code com.sun.net.httpserver}, so nothing extra needs shading into the jar.
 * <p>
 * Routes:
 * <ul>
 *   <li>{@code GET /} - web UI (static files from {@code resources/web/})</li>
 *   <li>{@code GET /api/config} - current config as JSON</li>
 *   <li>{@code PUT /api/config} - replace config with the JSON body, saved to disk immediately</li>
 *   <li>{@code GET /api/status} - runtime state</li>
 * </ul>
 */
public final class WebServer {
    private final ConfigStore store;
    private HttpServer server;
    private ExecutorService executor;

    public WebServer(ConfigStore store) {
        this.store = store;
    }

    public synchronized void start() throws IOException {
        var web = store.get().web;
        server = HttpServer.create(new InetSocketAddress(web.host, web.port), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/api/config", this::handleConfig);
        server.createContext("/api/status", this::handleStatus);
        server.createContext("/", this::handleStatic);
        server.start();
        LOG.info("Web UI listening on http://{}:{}/", web.host, web.port);
    }

    public synchronized void stop() {
        if (server == null) return;
        server.stop(0);
        executor.shutdownNow();
        server = null;
        LOG.info("Web UI stopped");
    }

    private void handleConfig(HttpExchange ex) throws IOException {
        try (ex) {
            switch (ex.getRequestMethod()) {
                case "GET" -> send(ex, 200, "application/json", store.toJson());
                case "PUT" -> {
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    try {
                        store.replace(body);
                    } catch (JsonParseException e) {
                        send(ex, 400, "application/json", error(e.getMessage()));
                        return;
                    }
                    syncModule();
                    send(ex, 200, "application/json", store.toJson());
                }
                default -> send(ex, 405, "application/json", error("Method not allowed"));
            }
        } catch (Exception e) {
            LOG.error("Error handling {} {}", ex.getRequestMethod(), ex.getRequestURI(), e);
        }
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        try (ex) {
            if (!"GET".equals(ex.getRequestMethod())) {
                send(ex, 405, "application/json", error("Method not allowed"));
                return;
            }
            Module module = MODULE.get(MapArtistModule.class);
            boolean running = module != null && module.isEnabled();
            send(ex, 200, "application/json", "{\"moduleRunning\":" + running + "}");
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/")) path = "/index.html";
            if (path.contains("..")) {
                send(ex, 400, "text/plain", "Bad path");
                return;
            }
            try (InputStream in = WebServer.class.getResourceAsStream("/web" + path)) {
                if (in == null) {
                    send(ex, 404, "text/plain", "Not found");
                    return;
                }
                send(ex, 200, contentType(path), in.readAllBytes());
            }
        }
    }

    /** Pushes the config's enabled flag to the module. */
    private static void syncModule() {
        Module module = MODULE.get(MapArtistModule.class);
        if (module != null) module.syncEnabledFromConfig();
    }

    private static String contentType(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".json")) return "application/json";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    private static String error(String message) {
        var obj = new JsonObject();
        obj.addProperty("error", String.valueOf(message));
        return obj.toString();
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        send(ex, status, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) ex.getResponseBody().write(body);
    }
}
