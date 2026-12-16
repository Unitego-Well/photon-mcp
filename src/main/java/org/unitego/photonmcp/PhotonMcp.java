package org.unitego.photonmcp;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.client.Minecraft;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Mod(value = "photon_mcp", dist = Dist.CLIENT)
public final class PhotonMcp {
    static final Gson JSON = new Gson();
    private static final int MAX_REQUEST = 8 * 1024 * 1024;
    private final String instanceId = UUID.randomUUID().toString();
    private final Projects projects = new Projects();
    private final PreviewCapture capture = new PreviewCapture(projects);
    private static boolean inCommand;
    private int port;

    public PhotonMcp(IEventBus events) {
        events.addListener(this::setup);
    }

    public static boolean inCommand() { return inCommand; }

    private void setup(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            try {
                port = Integer.parseInt(System.getProperty("photon.mcp.port", System.getenv().getOrDefault("PHOTON_MCP_PORT", "19878")));
                if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid Photon MCP port");
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 8);
                var workers = Executors.newFixedThreadPool(4, Thread.ofPlatform().daemon(true).name("photon-mcp-", 0).factory());
                server.setExecutor(workers);
                server.createContext("/api/", this::handle);
                NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Post frame) -> capture.render());
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    server.stop(0);
                    workers.shutdownNow();
                }, "photon-mcp-shutdown"));
                // HttpServer inherits the dispatcher's daemon flag from its starting thread.
                Thread.ofPlatform().daemon(true).name("photon-mcp-start").start(server::start);
                System.err.println("[Photon MCP] Listening on 127.0.0.1:" + port);
            } catch (IOException | IllegalArgumentException exception) {
                System.err.println("[Photon MCP] Server unavailable: " + exception.getMessage());
            }
        });
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var path = exchange.getRequestURI().getPath();
            var headers = exchange.getRequestHeaders();
            if (headers.containsKey("Origin") || !("127.0.0.1:" + port).equals(headers.getFirst("Host"))) {
                send(exchange, 403, Map.of("error", "local_client_required"));
            } else if (path.equals("/api/status")) {
                send(exchange, 200, Map.of("ok", true, "type", "photon-mcp", "instanceId", instanceId,
                        "instanceGuard", true, "pid", ProcessHandle.current().pid(), "port", port));
            } else if (!instanceId.equals(headers.getFirst("X-MCP-Instance-Id"))) {
                send(exchange, 409, Map.of("error", "instance_mismatch"));
            } else {
                Object result;
                try {
                    result = route(exchange, path);
                } catch (Exception error) {
                    result = failure("INVALID_REQUEST", String.valueOf(error.getMessage()));
                }
                send(exchange, 200, result);
            }
        }
    }

    private Object route(HttpExchange exchange, String path) throws Exception {
        if (path.equals("/api/bound/screenshot") && exchange.getRequestMethod().equals("GET")) {
            var request = new JsonObject();
            var query = exchange.getRequestURI().getRawQuery();
            if (query != null) {
                for (String parameter : query.split("&")) {
                    String[] pair = parameter.split("=", 2);
                    if (pair.length == 2) request.addProperty(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
            }
            return capture.request(request, false);
        }
        if (!path.equals("/api/bound/cmd") || !exchange.getRequestMethod().equals("POST")) {
            return failure("UNKNOWN_ROUTE", "Expected a bound command or screenshot.");
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) return failure("LIMIT", "Request exceeds 8 MiB.");
        var request = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
        String command = request.remove("cmd").getAsString();
        if (command.equals("ping")) return Map.of("result", "pong");
        if (command.equals("screenshot_to_file")) return capture.request(request, true);
        var result = new CompletableFuture<Object>();
        Minecraft.getInstance().execute(() -> {
            if (result.isDone()) return;
            inCommand = true;
            try {
                result.complete(projects.dispatch(command, request));
            } catch (Problem error) {
                result.complete(failure(error.code, error.getMessage()));
            } catch (Exception | LinkageError error) {
                result.complete(failure("PHOTON_ERROR", error.toString()));
            } finally {
                inCommand = false;
            }
        });
        try {
            return result.get(15, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            result.cancel(false);
            return failure("TIMEOUT", "Read effect_state before retrying. Execution may have started.");
        }
    }

    private static void send(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    static Map<String, Object> failure(String code, String message) {
        return Map.of("ok", false, "error", Map.of("code", code, "message", message));
    }

    static void require(boolean valid, String code, String message) {
        if (!valid) throw new Problem(code, message);
    }

    static String text(JsonObject object, String key) {
        var element = object.get(key);
        require(element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                && !element.getAsString().isBlank(), "INVALID_REQUEST", "Expected text for " + key);
        return element.getAsString();
    }

    static final class Problem extends IllegalArgumentException {
        final String code;
        Problem(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
