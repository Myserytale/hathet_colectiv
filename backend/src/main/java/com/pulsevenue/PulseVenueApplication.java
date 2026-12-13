package com.pulsevenue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.pulsevenue.model.Models.*;
import com.pulsevenue.service.PulseVenueService;
import com.pulsevenue.simulator.CrowdSimulator;
import com.pulsevenue.store.InMemoryStore;
import com.pulsevenue.store.JdbcStore;
import com.pulsevenue.store.Store;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * REST API v1 on the JDK HttpServer (one virtual thread per request), JSON via Jackson.
 * Errors: 400 bad input/JSON, 404 unknown route or wallet, 405 wrong method, 409 conflict,
 * 413 body too large, 500 unexpected. Every response carries CORS headers; OPTIONS answers preflight.
 */
public class PulseVenueApplication {

    private static final int MAX_BODY_BYTES = 1 << 20;
    private static final int RECENT_LEDGER_LIMIT = 20;
    private static final int MAX_WAVE_AGENTS = 500_000;

    static final ObjectMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    @FunctionalInterface
    interface Handler { Object handle(JsonNode body) throws Exception; }

    private final PulseVenueService service;
    private final CrowdSimulator simulator;
    private final String storage;

    public PulseVenueApplication(PulseVenueService service, String storage) {
        this.service = service;
        this.simulator = new CrowdSimulator(service);
        this.storage = storage;
    }

    public HttpServer startServer(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        route(server, "GET", "/api/v1/health", body -> Map.of(
                "status", "UP", "service", "pulsevenue-backend", "storage", storage,
                "wallets", service.getWallets().size()));

        route(server, "GET", "/api/v1/state", body -> service.getState(RECENT_LEDGER_LIMIT));

        route(server, "POST", "/api/v1/qr/generate", body -> service.generateQrToken(
                requiredText(body, "walletId"), body.path("ttlSeconds").asInt(300), now()));

        // Body: the QrToken fields plus orderAmount and localAlreadySpent.
        route(server, "POST", "/api/v1/qr/verify-offline", body -> service.verifyQrTokenOffline(
                JSON.treeToValue(body, QrToken.class),
                body.path("orderAmount").asDouble(0.0),
                body.path("localAlreadySpent").asDouble(0.0),
                now()));

        route(server, "POST", "/api/v1/transactions/sync", body -> {
            OfflineTransaction[] txs = body.hasNonNull("transactions") ? JSON.treeToValue(body.get("transactions"), OfflineTransaction[].class) : null;
            return service.syncOfflineBatch(requiredText(body, "posTerminalId"),
                    txs == null ? List.of() : Arrays.asList(txs), now());
        });

        route(server, "POST", "/api/v1/wallets/topup", body -> service.topUp(
                requiredText(body, "walletId"), body.path("amount").asDouble(0.0),
                body.path("idempotencyKey").asText(null), now()));

        // Body: {"zoneCounts": {"<zoneId or h3Index>": n}} or the bare map.
        route(server, "POST", "/api/v1/telemetry/simulate-tick", body -> {
            JsonNode counts = body.has("zoneCounts") ? body.get("zoneCounts") : body;
            Map<String, Integer> zoneCounts = new LinkedHashMap<>();
            counts.fields().forEachRemaining(e -> {
                if (!e.getValue().canConvertToInt()) throw new IllegalArgumentException("Headcount for " + e.getKey() + " must be an integer");
                zoneCounts.put(e.getKey(), e.getValue().asInt());
            });
            List<FlashDiscount> discounts = service.updateZoneTelemetry(zoneCounts, now());
            return Map.of("status", "processed", "activeDiscountsCount", discounts.size(), "discounts", discounts);
        });

        // Body: {"points": [{"lat": 40.68, "lng": -74.04}, ...]}
        route(server, "POST", "/api/v1/telemetry/gps", body -> {
            GpsPoint[] points = body.hasNonNull("points") ? JSON.treeToValue(body.get("points"), GpsPoint[].class) : null;
            return service.ingestGps(points == null ? List.of() : Arrays.asList(points), now());
        });

        route(server, "POST", "/api/v1/simulator/run-wave", body -> {
            int agents = body.path("totalAgents").asInt(80_000);
            if (agents < 1 || agents > MAX_WAVE_AGENTS) {
                throw new IllegalArgumentException("totalAgents must be between 1 and " + MAX_WAVE_AGENTS);
            }
            CrowdSimulator.SimulationTickReport report = simulator.runTick(agents, body.path("surgeZoneId").asText(null));
            return Map.of("report", report, "zones", service.getZones(), "activeDiscounts", service.getActiveDiscounts());
        });

        // Anything else under / is an unknown route.
        server.createContext("/", exchange -> respond(exchange, preflightOr(exchange, 404), error("Not Found")));

        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("PulseVenue Backend active on http://localhost:" + server.getAddress().getPort() + " (storage: " + storage + ")");
        return server;
    }

    // --- HTTP plumbing ---------------------------------------------------------

    private void route(HttpServer server, String method, String path, Handler handler) {
        server.createContext(path, exchange -> {
            int status = 200;
            Object response;
            try {
                if (!exchange.getRequestURI().getPath().equals(path)) {
                    status = 404;
                    response = error("Not Found");
                } else if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                    status = 204;
                    response = null;
                } else if (!method.equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Allow", method + ", OPTIONS");
                    status = 405;
                    response = error("Method Not Allowed");
                } else {
                    response = handler.handle(readBody(exchange));
                }
            } catch (HttpErrorException e) {
                status = e.status;
                response = error(e.getMessage());
            } catch (JsonProcessingException e) {
                status = 400;
                response = error("Malformed JSON: " + e.getOriginalMessage());
            } catch (IllegalArgumentException e) {
                status = 400;
                response = error(e.getMessage());
            } catch (NoSuchElementException e) {
                status = 404;
                response = error(e.getMessage());
            } catch (IllegalStateException e) {
                status = 409;
                response = error(e.getMessage());
            } catch (Exception e) {
                e.printStackTrace();
                status = 500;
                response = error("Internal Server Error");
            }
            respond(exchange, status, response);
        });
    }

    private static int preflightOr(HttpExchange exchange, int status) {
        return "OPTIONS".equalsIgnoreCase(exchange.getRequestMethod()) ? 204 : status;
    }

    private static Map<String, String> error(String message) {
        return Map.of("error", message == null ? "Error" : message);
    }

    private static final class HttpErrorException extends IOException {
        final int status;
        HttpErrorException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static JsonNode readBody(HttpExchange exchange) throws IOException {
        byte[] bytes;
        try (InputStream is = exchange.getRequestBody()) {
            bytes = is.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (bytes.length > MAX_BODY_BYTES) throw new HttpErrorException(413, "Request body too large");
        if (bytes.length == 0) return JsonNodeFactory.instance.objectNode();
        JsonNode node = JSON.readTree(bytes);
        if (node == null || !node.isObject()) throw new IllegalArgumentException("Request body must be a JSON object");
        return node;
    }

    private static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
        headers.set("Access-Control-Max-Age", "600");
        if (status == 204 || body == null) {
            exchange.sendResponseHeaders(status == 200 ? 204 : status, -1);
            exchange.close();
            return;
        }
        byte[] bytes = JSON.writeValueAsBytes(body);
        headers.set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String requiredText(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.asText();
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        String url = System.getenv("SPRING_DATASOURCE_URL");
        Store store;
        String storage;
        if (url == null || url.isBlank()) {
            store = new InMemoryStore();
            storage = "in-memory";
        } else {
            store = new JdbcStore(url, System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"));
            storage = "postgresql";
        }
        new PulseVenueApplication(new PulseVenueService(store), storage).startServer(port);
    }
}
