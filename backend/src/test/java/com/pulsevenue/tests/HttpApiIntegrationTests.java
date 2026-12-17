package com.pulsevenue.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsevenue.PulseVenueApplication;
import com.pulsevenue.service.PulseVenueService;
import com.sun.net.httpserver.HttpServer;
import com.uber.h3core.H3Core;
import com.uber.h3core.util.LatLng;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import static com.pulsevenue.tests.TestAssert.assertClose;
import static com.pulsevenue.tests.TestAssert.assertContains;
import static com.pulsevenue.tests.TestAssert.assertEquals;
import static com.pulsevenue.tests.TestAssert.assertFalse;
import static com.pulsevenue.tests.TestAssert.assertTrue;
import static com.pulsevenue.tests.TestAssert.runTest;

/**
 * Issue #50 (QA / Tester) — Section 1: Full HTTP REST API v1 Integration Tests (TC-11..TC-15).
 * Boots the real JDK virtual-thread HttpServer on an ephemeral port and verifies every endpoint,
 * DTO contract, CORS preflight header, and HTTP status error boundary end-to-end.
 */
public final class HttpApiIntegrationTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private HttpApiIntegrationTests() {}

    public static void runAll() {
        System.out.println("\n--- [#50] HTTP REST API Integration Tests (TC-11..TC-15) ---");
        runTest("TC-11", "GET /api/v1/health & /api/v1/state full contract verification",
                safe(HttpApiIntegrationTests::testHealthAndStateContracts));
        runTest("TC-12", "POST /api/v1/qr/generate & /api/v1/qr/verify-offline HTTP flow",
                safe(HttpApiIntegrationTests::testQrGenerateAndOfflineVerifyEndpoints));
        runTest("TC-13", "POST /api/v1/transactions/sync & /api/v1/wallets/topup lifecycle",
                safe(HttpApiIntegrationTests::testTransactionsSyncAndWalletTopUpEndpoints));
        runTest("TC-14", "POST /api/v1/telemetry/{simulate-tick,gps} & /simulator/run-wave",
                safe(HttpApiIntegrationTests::testTelemetryGpsAndSimulatorWaveEndpoints));
        runTest("TC-15", "HTTP protocol hardening: CORS, OPTIONS, 400, 404, 405 & 413",
                safe(HttpApiIntegrationTests::testHttpProtocolCorsAndErrorBoundaries));
    }

    /**
     * TC-11: Verifies GET /api/v1/health and GET /api/v1/state return valid JSON, CORS headers,
     * 9 seeded wallets (5 ATTENDEE, 3 BARTENDER_POS, 1 ORGANIZER), 6 H3 zones, and exact attendee sum.
     */
    private static void testHealthAndStateContracts() throws Exception {
        withServer((base, service) -> {
            HttpResponse<String> healthRes = sendGet(base + "/api/v1/health");
            assertEquals(200, healthRes.statusCode(), "Health endpoint must return 200 OK");
            assertCorsHeaders(healthRes);
            assertContains(healthRes.headers().firstValue("Content-Type").orElse(""),
                    "application/json", "Health response must carry JSON Content-Type");

            JsonNode health = JSON.readTree(healthRes.body());
            assertEquals("UP", health.path("status").asText(), "Health status must be UP");
            assertEquals("pulsevenue-backend", health.path("service").asText(), "Service name mismatch");
            assertEquals("in-memory", health.path("storage").asText(), "Storage mode must match configured backend");
            assertEquals(9, health.path("wallets").asInt(), "Seeded wallet count must be 9");

            HttpResponse<String> stateRes = sendGet(base + "/api/v1/state");
            assertEquals(200, stateRes.statusCode(), "State endpoint must return 200 OK");
            assertCorsHeaders(stateRes);

            JsonNode state = JSON.readTree(stateRes.body());
            assertTrue(state.has("wallets") && state.get("wallets").isArray(), "State must contain wallets array");
            assertTrue(state.has("recentLedger") && state.get("recentLedger").isArray(), "State must contain recentLedger");
            assertTrue(state.has("zones") && state.get("zones").isArray(), "State must contain zones array");
            assertTrue(state.has("activeDiscounts") && state.get("activeDiscounts").isArray(), "State must contain activeDiscounts");
            assertTrue(state.has("totalAttendeesTracked"), "State must contain totalAttendeesTracked");

            assertEquals(9, state.get("wallets").size(), "State must return 9 seeded wallets");
            assertEquals(0, state.get("recentLedger").size(), "Initial ledger must be empty");
            assertEquals(6, state.get("zones").size(), "State must return 6 resolution-10 H3 zones");
            assertEquals(0, state.get("activeDiscounts").size(), "Initial activeDiscounts must be empty");

            long sumZoneCounts = 0;
            Set<String> zoneIds = new HashSet<>();
            for (JsonNode z : state.get("zones")) {
                zoneIds.add(z.path("zoneId").asText());
                sumZoneCounts += z.path("currentCount").asLong();
            }
            assertEquals(52300L, sumZoneCounts, "Seeded zone headcount sum must equal 52,300");
            assertEquals(sumZoneCounts, state.path("totalAttendeesTracked").asLong(),
                    "totalAttendeesTracked must equal sum of zone currentCount values");
            assertTrue(zoneIds.contains("Z_STAGE_MAIN") && zoneIds.contains("Z_BAR_NORTH")
                            && zoneIds.contains("Z_BAR_SOUTH") && zoneIds.contains("Z_BAR_VIP")
                            && zoneIds.contains("Z_FOOD_COURT") && zoneIds.contains("Z_GATE_MAIN"),
                    "All 6 venue H3 zones must be present in GET /api/v1/state");
        });
    }

    /**
     * TC-12: Verifies POST /api/v1/qr/generate (default/custom TTL, validation errors) and
     * POST /api/v1/qr/verify-offline (valid payment, tampered HMAC, insufficient balance).
     */
    private static void testQrGenerateAndOfflineVerifyEndpoints() throws Exception {
        withServer((base, service) -> {
            // Default TTL (300s) when omitted
            HttpResponse<String> genDefault = sendPost(base + "/api/v1/qr/generate", "{\"walletId\":\"w_attendee_01\"}");
            assertEquals(200, genDefault.statusCode(), "QR generate with default TTL must return 200");
            JsonNode tokenDefault = JSON.readTree(genDefault.body());
            assertEquals(300L, tokenDefault.path("expiresAt").asLong() - tokenDefault.path("issuedAt").asLong(),
                    "Default ttlSeconds must be 300");

            // Custom TTL (120s)
            HttpResponse<String> genRes = sendPost(base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":120}");
            assertEquals(200, genRes.statusCode(), "QR generate must return 200");
            JsonNode token = JSON.readTree(genRes.body());
            assertEquals("w_attendee_01", token.path("walletId").asText(), "walletId must match");
            assertClose(180.00, token.path("balanceSnapshot").asDouble(), 1e-6, "Snapshot balance must be 180.00");
            assertTrue(token.path("signature").asText().matches("^[0-9a-f]{64}$"), "Signature must be 64 lowercase hex");

            // Valid offline verification over HTTP
            String validVerifyBody = String.format(java.util.Locale.US,
                    "{\"walletId\":\"%s\",\"ownerName\":\"%s\",\"balanceSnapshot\":%.2f,\"currency\":\"%s\","
                            + "\"nonce\":\"%s\",\"issuedAt\":%d,\"expiresAt\":%d,\"signature\":\"%s\","
                            + "\"orderAmount\":25.50,\"localAlreadySpent\":14.50}",
                    token.path("walletId").asText(), token.path("ownerName").asText(),
                    token.path("balanceSnapshot").asDouble(), token.path("currency").asText(),
                    token.path("nonce").asText(), token.path("issuedAt").asLong(),
                    token.path("expiresAt").asLong(), token.path("signature").asText());
            HttpResponse<String> verifyOk = sendPost(base + "/api/v1/qr/verify-offline", validVerifyBody);
            assertEquals(200, verifyOk.statusCode(), "verify-offline must return 200");
            JsonNode verifyJson = JSON.readTree(verifyOk.body());
            assertTrue(verifyJson.path("valid").asBoolean(), "Valid token and balance must verify offline");
            assertClose(140.00, verifyJson.path("remainingOfflineBalance").asDouble(), 1e-6,
                    "Remaining balance = 180.00 - 14.50 - 25.50 = 140.00");

            // Tampered balance snapshot over HTTP
            String tamperedBody = validVerifyBody.replace("\"balanceSnapshot\":180.00", "\"balanceSnapshot\":999.00");
            JsonNode tamperedJson = JSON.readTree(sendPost(base + "/api/v1/qr/verify-offline", tamperedBody).body());
            assertFalse(tamperedJson.path("valid").asBoolean(), "Tampered balanceSnapshot must fail verification");
            assertContains(tamperedJson.path("reason").asText(), "Invalid HMAC signature", "Must cite HMAC signature");

            // Insufficient balance over HTTP
            String overdraftVerifyBody = validVerifyBody.replace("\"orderAmount\":25.50", "\"orderAmount\":170.00");
            JsonNode overdraftJson = JSON.readTree(sendPost(base + "/api/v1/qr/verify-offline", overdraftVerifyBody).body());
            assertFalse(overdraftJson.path("valid").asBoolean(), "Order exceeding remaining snapshot must fail");
            assertContains(overdraftJson.path("reason").asText(), "Insufficient balance", "Must cite insufficient balance");
            assertClose(165.50, overdraftJson.path("remainingOfflineBalance").asDouble(), 1e-6,
                    "Available balance = 180.00 - 14.50 = 165.50");

            // Error boundaries on /qr/generate
            assertEquals(400, sendPost(base + "/api/v1/qr/generate", "{}").statusCode(), "Missing walletId -> 400");
            assertEquals(400, sendPost(base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":0}").statusCode(), "TTL 0 -> 400");
            assertEquals(400, sendPost(base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":3601}").statusCode(), "TTL > 3600 -> 400");
            assertEquals(404, sendPost(base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_nonexistent\"}").statusCode(), "Unknown wallet -> 404");
        });
    }

    /**
     * TC-13: Verifies POST /api/v1/transactions/sync (mixed valid + rejected batch, idempotent retry,
     * ledger conservation) and POST /api/v1/wallets/topup (treasury transfer, idempotency, error statuses).
     */
    private static void testTransactionsSyncAndWalletTopUpEndpoints() throws Exception {
        withServer((base, service) -> {
            double totalBefore = walletSumFromState(base);
            String token1 = sendPost(base + "/api/v1/qr/generate", "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":300}").body();
            String token2 = sendPost(base + "/api/v1/qr/generate", "{\"walletId\":\"w_attendee_02\",\"ttlSeconds\":300}").body();
            String token5 = sendPost(base + "/api/v1/qr/generate", "{\"walletId\":\"w_attendee_05\",\"ttlSeconds\":300}").body();
            String forgedToken1 = token1.replace("180.0", "5000.0");
            long now = Instant.now().getEpochSecond();

            String mixedBatch = "{"
                    + "\"posTerminalId\":\"POS_HTTP_INT_01\","
                    + "\"transactions\":["
                    + "{\"idempotencyKey\":\"tc13_ok_1\",\"debitWalletId\":\"w_attendee_01\",\"creditWalletId\":\"w_bar_north\","
                    + "\"amount\":30.00,\"createdOfflineAt\":" + now + ",\"qrToken\":" + token1 + "},"
                    + "{\"idempotencyKey\":\"tc13_ok_2\",\"debitWalletId\":\"w_attendee_02\",\"creditWalletId\":\"w_bar_south\","
                    + "\"amount\":45.25,\"createdOfflineAt\":" + now + ",\"qrToken\":" + token2 + "},"
                    + "{\"idempotencyKey\":\"tc13_bad_sig\",\"debitWalletId\":\"w_attendee_01\",\"creditWalletId\":\"w_bar_north\","
                    + "\"amount\":10.00,\"createdOfflineAt\":" + now + ",\"qrToken\":" + forgedToken1 + "},"
                    + "{\"idempotencyKey\":\"tc13_bad_overdraft\",\"debitWalletId\":\"w_attendee_05\",\"creditWalletId\":\"w_bar_vip\","
                    + "\"amount\":200.00,\"createdOfflineAt\":" + now + ",\"qrToken\":" + token5 + "},"
                    + "{\"idempotencyKey\":\"tc13_bad_self\",\"debitWalletId\":\"w_attendee_01\",\"creditWalletId\":\"w_attendee_01\","
                    + "\"amount\":5.00,\"createdOfflineAt\":" + now + ",\"qrToken\":" + token1 + "}"
                    + "]}";

            HttpResponse<String> syncFirstRes = sendPost(base + "/api/v1/transactions/sync", mixedBatch);
            assertEquals(200, syncFirstRes.statusCode(), "Batch sync must return 200 OK");
            JsonNode syncFirst = JSON.readTree(syncFirstRes.body());
            assertEquals("POS_HTTP_INT_01", syncFirst.path("posTerminalId").asText(), "posTerminalId must echo back");
            assertEquals(2, syncFirst.path("syncedCount").asInt(), "2 valid items must settle despite 3 bad items");
            assertEquals(0, syncFirst.path("skippedDuplicates").asInt(), "0 duplicates on initial submission");
            assertEquals(3, syncFirst.path("rejectedReasons").size(), "3 invalid items must report rejection reasons");

            assertClose(150.00, walletBalanceFromState(base, "w_attendee_01"), 1e-6, "w_attendee_01: 180 - 30 = 150");
            assertClose(204.75, walletBalanceFromState(base, "w_attendee_02"), 1e-6, "w_attendee_02: 250 - 45.25 = 204.75");
            assertClose(95.00, walletBalanceFromState(base, "w_attendee_05"), 1e-6, "Overdrafted w_attendee_05 untouched");
            assertClose(5030.00, walletBalanceFromState(base, "w_bar_north"), 1e-6, "w_bar_north credited +30.00");
            assertClose(3245.25, walletBalanceFromState(base, "w_bar_south"), 1e-6, "w_bar_south credited +45.25");

            // Retry identical batch -> duplicates skipped, balances invariant
            JsonNode syncRetry = JSON.readTree(sendPost(base + "/api/v1/transactions/sync", mixedBatch).body());
            assertEquals(0, syncRetry.path("syncedCount").asInt(), "Retry must settle 0 items");
            assertEquals(2, syncRetry.path("skippedDuplicates").asInt(), "Retry must skip 2 previously settled items");
            assertEquals(3, syncRetry.path("rejectedReasons").size(), "Rejected items remain rejected on retry");
            assertClose(150.00, walletBalanceFromState(base, "w_attendee_01"), 1e-6, "Retry must not double-debit");

            // Wallet top-up + idempotency + treasury conservation
            String topupBody = "{\"walletId\":\"w_attendee_05\",\"amount\":55.00,\"idempotencyKey\":\"tc13_topup_1\"}";
            HttpResponse<String> topupRes = sendPost(base + "/api/v1/wallets/topup", topupBody);
            assertEquals(200, topupRes.statusCode(), "Top-up must return 200 OK");
            assertClose(150.00, JSON.readTree(topupRes.body()).path("balance").asDouble(), 1e-6, "95.00 + 55.00 = 150.00");

            // Retry top-up with same idempotencyKey
            HttpResponse<String> topupRetry = sendPost(base + "/api/v1/wallets/topup", topupBody);
            assertEquals(200, topupRetry.statusCode(), "Idempotent top-up retry must return 200 OK");
            assertClose(150.00, JSON.readTree(topupRetry.body()).path("balance").asDouble(), 1e-6, "Top-up retry invariant");
            assertClose(1_000_000.0 - 55.0, walletBalanceFromState(base, "w_organizer"), 1e-6, "Treasury debited 55.00");
            assertClose(totalBefore, walletSumFromState(base), 1e-6, "System-wide money strictly conserved");

            // Top-up validation errors
            assertEquals(400, sendPost(base + "/api/v1/wallets/topup",
                    "{\"walletId\":\"w_organizer\",\"amount\":10.0}").statusCode(), "Treasury self-topup -> 400");
            assertEquals(400, sendPost(base + "/api/v1/wallets/topup",
                    "{\"walletId\":\"w_attendee_01\",\"amount\":10000.01}").statusCode(), "Amount > 10000 -> 400");
            assertEquals(400, sendPost(base + "/api/v1/wallets/topup",
                    "{\"walletId\":\"w_attendee_01\",\"amount\":0}").statusCode(), "Amount <= 0 -> 400");
            assertEquals(404, sendPost(base + "/api/v1/wallets/topup",
                    "{\"walletId\":\"w_unknown\",\"amount\":10.0}").statusCode(), "Unknown wallet -> 404");
        });
    }

    /**
     * TC-14: Verifies POST /api/v1/telemetry/simulate-tick (wrapped & bare maps, flash discount generation
     * and auto-clearing), POST /api/v1/telemetry/gps (Uber H3 resolution-10 lookup), and POST /api/v1/simulator/run-wave.
     */
    private static void testTelemetryGpsAndSimulatorWaveEndpoints() throws Exception {
        withServer((base, service) -> {
            // 1. simulate-tick with wrapped zoneCounts triggering BOTTLENECK at North Bar (14000 / 15000 = 93.3%)
            HttpResponse<String> tickRes = sendPost(base + "/api/v1/telemetry/simulate-tick",
                    "{\"zoneCounts\":{\"8a2a1072b51ffff\":14000}}");
            assertEquals(200, tickRes.statusCode(), "simulate-tick must return 200 OK");
            JsonNode tickJson = JSON.readTree(tickRes.body());
            assertEquals("processed", tickJson.path("status").asText(), "Status must be processed");
            assertEquals(1, tickJson.path("activeDiscountsCount").asInt(), "Bottleneck must emit 1 active discount");
            assertEquals("Z_BAR_SOUTH", tickJson.path("discounts").get(0).path("targetZoneId").asText(),
                    "Relief discount must target least-occupied NORMAL bar (Z_BAR_SOUTH)");
            assertEquals(20, tickJson.path("discounts").get(0).path("discountPercent").asInt(), "Discount must be 20%");

            // Bare map format clearing congestion
            JsonNode clearJson = JSON.readTree(sendPost(base + "/api/v1/telemetry/simulate-tick",
                    "{\"Z_BAR_NORTH\":9000}").body());
            assertEquals(0, clearJson.path("activeDiscountsCount").asInt(), "Clearing congestion clears flash discounts");

            // Invalid telemetry inputs
            assertEquals(400, sendPost(base + "/api/v1/telemetry/simulate-tick",
                    "{\"zoneCounts\":{\"Z_BAR_NORTH\":-1}}").statusCode(), "Negative headcount -> 400");
            assertEquals(400, sendPost(base + "/api/v1/telemetry/simulate-tick",
                    "{\"zoneCounts\":{\"Z_BAR_NORTH\":\"invalid\"}}").statusCode(), "Non-integer headcount -> 400");

            // 2. Native H3 GPS endpoint
            H3Core h3 = H3Core.newInstance();
            LatLng stageCenter = h3.cellToLatLng("8a2a1072b59ffff");
            LatLng foodCenter = h3.cellToLatLng("8a2a1072b5affff");
            String gpsBody = String.format(java.util.Locale.US,
                    "{\"points\":[{\"lat\":%.8f,\"lng\":%.8f},{\"lat\":%.8f,\"lng\":%.8f},"
                            + "{\"lat\":%.8f,\"lng\":%.8f},{\"lat\":46.7712,\"lng\":23.6236}]}",
                    stageCenter.lat, stageCenter.lng,
                    stageCenter.lat, stageCenter.lng,
                    foodCenter.lat, foodCenter.lng);
            HttpResponse<String> gpsRes = sendPost(base + "/api/v1/telemetry/gps", gpsBody);
            assertEquals(200, gpsRes.statusCode(), "GPS endpoint must return 200 OK");
            JsonNode gpsJson = JSON.readTree(gpsRes.body());
            assertEquals(3, gpsJson.path("mappedPoints").asInt(), "3 in-venue coordinates must map to H3 zones");
            assertEquals(1, gpsJson.path("unmappedPoints").asInt(), "1 Cluj-Napoca coordinate must be unmapped");
            assertEquals(2, gpsJson.path("zoneCounts").path("Z_STAGE_MAIN").asInt(), "Main stage count = 2");
            assertEquals(1, gpsJson.path("zoneCounts").path("Z_FOOD_COURT").asInt(), "Food court count = 1");

            assertEquals(400, sendPost(base + "/api/v1/telemetry/gps", "{\"points\":[]}").statusCode(),
                    "Empty GPS points -> 400");
            assertEquals(400, sendPost(base + "/api/v1/telemetry/gps",
                    "{\"points\":[{\"lat\":95.0,\"lng\":0.0}]}").statusCode(), "Out-of-range latitude -> 400");

            // 3. Simulator run-wave endpoint
            double totalBeforeWave = walletSumFromState(base);
            HttpResponse<String> waveRes = sendPost(base + "/api/v1/simulator/run-wave",
                    "{\"totalAgents\":15000,\"surgeZoneId\":\"Z_BAR_VIP\"}");
            assertEquals(200, waveRes.statusCode(), "run-wave must return 200 OK");
            JsonNode waveJson = JSON.readTree(waveRes.body());
            assertEquals(15000, waveJson.path("report").path("totalAgentsSimulated").asInt(), "Must simulate 15,000 agents");
            assertFalse(waveJson.path("report").path("bottlenecksTriggered").isEmpty(),
                    "Surging 15k agents into 3k-capacity VIP bar must trigger bottleneck");
            assertEquals(50, waveJson.path("report").path("sampleBatchTransactionsSynced").asInt(),
                    "Wave must settle 50 synthetic POS transactions");
            assertEquals(6, waveJson.path("zones").size(), "Wave response must include updated zones");
            assertClose(totalBeforeWave, walletSumFromState(base), 1e-6, "Simulator wave must conserve total ledger money");

            assertEquals(400, sendPost(base + "/api/v1/simulator/run-wave", "{\"totalAgents\":0}").statusCode(),
                    "totalAgents < 1 -> 400");
            assertEquals(400, sendPost(base + "/api/v1/simulator/run-wave", "{\"totalAgents\":500001}").statusCode(),
                    "totalAgents > 500,000 -> 400");
        });
    }

    /**
     * TC-15: Verifies CORS headers on all responses, OPTIONS preflight (204), malformed/non-object JSON (400),
     * unknown routes & subpaths (404), wrong HTTP methods (405 + Allow header), and oversized payloads (413).
     */
    private static void testHttpProtocolCorsAndErrorBoundaries() throws Exception {
        withServer((base, service) -> {
            // OPTIONS preflight on valid route and unknown route
            HttpResponse<String> optSync = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/transactions/sync"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, optSync.statusCode(), "OPTIONS preflight on known route must return 204");
            assertCorsHeaders(optSync);

            HttpResponse<String> optUnknown = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/unknown"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, optUnknown.statusCode(), "OPTIONS preflight on fallback route must return 204");
            assertCorsHeaders(optUnknown);

            // 405 Method Not Allowed (GET on POST route, POST on GET route) + Allow header
            HttpResponse<String> getOnPost = sendGet(base + "/api/v1/qr/generate");
            assertEquals(405, getOnPost.statusCode(), "GET on POST endpoint must return 405");
            assertCorsHeaders(getOnPost);
            assertContains(getOnPost.headers().firstValue("Allow").orElse(""), "POST", "405 must specify Allow: POST");

            HttpResponse<String> postOnGet = sendPost(base + "/api/v1/health", "{}");
            assertEquals(405, postOnGet.statusCode(), "POST on GET endpoint must return 405");
            assertContains(postOnGet.headers().firstValue("Allow").orElse(""), "GET", "405 must specify Allow: GET");

            // 404 Not Found on unknown route and sub-path of registered prefix
            HttpResponse<String> unknownRoute = sendGet(base + "/api/v1/does-not-exist");
            assertEquals(404, unknownRoute.statusCode(), "Unknown route must return 404");
            assertCorsHeaders(unknownRoute);

            HttpResponse<String> subPath = sendGet(base + "/api/v1/health/extra");
            assertEquals(404, subPath.statusCode(), "Sub-path under exact route must return 404");

            // 400 Bad Request on malformed JSON and JSON array/primitive bodies
            HttpResponse<String> malformed = sendPost(base + "/api/v1/qr/generate", "{\"walletId\":");
            assertEquals(400, malformed.statusCode(), "Truncated JSON must return 400");
            assertContains(malformed.body(), "Malformed JSON", "Error body must indicate malformed JSON");

            HttpResponse<String> arrayBody = sendPost(base + "/api/v1/qr/generate", "[\"w_attendee_01\"]");
            assertEquals(400, arrayBody.statusCode(), "JSON array body must return 400");
            assertContains(arrayBody.body(), "JSON object", "Error body must require a JSON object");

            // 413 Payload Too Large (> 1 MiB)
            String oversizedPayload = "{\"padding\":\"" + "x".repeat((1 << 20) + 64) + "\"}";
            HttpResponse<String> tooLarge = sendPost(base + "/api/v1/qr/generate", oversizedPayload);
            assertEquals(413, tooLarge.statusCode(), "Body > 1 MiB must return 413");
            assertCorsHeaders(tooLarge);
            assertContains(tooLarge.body(), "too large", "413 error message must mention size limit");
        });
    }

    // --- Helpers ---

    private interface ServerAction {
        void execute(String baseUrl, PulseVenueService service) throws Exception;
    }

    private interface CheckedRunnable {
        void run() throws Exception;
    }

    private static Runnable safe(CheckedRunnable action) {
        return () -> {
            try {
                action.run();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
    }

    private static void withServer(ServerAction action) throws Exception {
        PulseVenueService service = new PulseVenueService();
        HttpServer server = new PulseVenueApplication(service, "in-memory").startServer(0);
        try {
            String baseUrl = "http://localhost:" + server.getAddress().getPort();
            action.execute(baseUrl, service);
        } finally {
            server.stop(0);
        }
    }

    private static void assertCorsHeaders(HttpResponse<?> response) {
        assertEquals("*", response.headers().firstValue("Access-Control-Allow-Origin").orElse(""),
                "Missing Access-Control-Allow-Origin: *");
        assertContains(response.headers().firstValue("Access-Control-Allow-Methods").orElse(""),
                "POST", "Access-Control-Allow-Methods must include POST");
        assertContains(response.headers().firstValue("Access-Control-Allow-Headers").orElse(""),
                "Content-Type", "Access-Control-Allow-Headers must include Content-Type");
    }

    private static HttpResponse<String> sendGet(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> sendPost(String url, String jsonBody) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static double walletSumFromState(String baseUrl) throws Exception {
        JsonNode wallets = JSON.readTree(sendGet(baseUrl + "/api/v1/state").body()).path("wallets");
        double sum = 0.0;
        for (JsonNode w : wallets) {
            sum += w.path("balance").asDouble();
        }
        return sum;
    }

    private static double walletBalanceFromState(String baseUrl, String walletId) throws Exception {
        JsonNode wallets = JSON.readTree(sendGet(baseUrl + "/api/v1/state").body()).path("wallets");
        for (JsonNode w : wallets) {
            if (walletId.equals(w.path("walletId").asText())) {
                return w.path("balance").asDouble();
            }
        }
        throw new AssertionError("Wallet not found in /api/v1/state: " + walletId);
    }
}
