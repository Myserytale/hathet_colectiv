package com.pulsevenue.tests;

import com.pulsevenue.PulseVenueApplication;
import com.pulsevenue.model.Models.*;
import com.pulsevenue.service.PulseVenueService;
import com.sun.net.httpserver.HttpServer;
import com.uber.h3core.H3Core;
import com.uber.h3core.util.LatLng;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.pulsevenue.tests.TestAssert.*;

/** Phase 2 backend (#46): ADR-001 vector, server-side sync checks, top-up, zone statuses, H3 GPS, HTTP layer. */
public final class BackendPhase2Tests {

    private static final long T = 1762250000L;

    private BackendPhase2Tests() {}

    public static void runAll() {
        System.out.println("\n--- [#46] Backend Phase 2 ---");
        runTest("B-01", "ADR-001 payload uses dot decimals and matches the WebCrypto/Node golden HMAC", BackendPhase2Tests::testAdr001GoldenVector);
        runTest("B-02", "Sync re-verifies QR server-side and rejects bad items without moving money", BackendPhase2Tests::testSyncServerSideVerification);
        runTest("B-03", "Top-up is a treasury transfer and idempotent per key", BackendPhase2Tests::testTopUp);
        runTest("B-04", "Zone statuses NORMAL/ELEVATED/BOTTLENECK and discounts clear on reset", BackendPhase2Tests::testZoneStatusesAndDiscountReset);
        runTest("B-05", "GPS (lat, lng) maps to resolution-10 H3 zone cells", safe(BackendPhase2Tests::testGpsToH3));
        runTest("B-06", "HTTP: CORS preflight, 400/404/405, state contract, sync round trip", safe(BackendPhase2Tests::testHttpLayer));
    }

    private static void testAdr001GoldenVector() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY); // the old bug: 180,00
            String payload = PulseVenueService.canonicalPayload("w_attendee_01", 180.0, "RON", "abcd1234", T, T + 300);
            assertEquals("w_attendee_01|180.00|RON|abcd1234|1762250000|1762250300", payload, "Canonical payload must use Locale.US");

            // Golden signature computed independently with Node's crypto.createHmac (same as SubtleCrypto HMAC-SHA256).
            QrToken token = new QrToken("w_attendee_01", "Alex", 180.0, "RON", "abcd1234", T, T + 300,
                    "5d5129e9524c700f85adf09cd669b35aaae6da5d621c55f405bede5d0fb50119");
            assertTrue(new PulseVenueService().verifyQrTokenOffline(token, 10.0, 0.0, T + 1).valid(),
                    "Golden vector signature must verify");
        } finally {
            Locale.setDefault(previous);
        }
    }

    private static void testSyncServerSideVerification() {
        PulseVenueService s = new PulseVenueService();
        double totalBefore = total(s);
        QrToken token = s.generateQrToken("w_attendee_01", 300, T);
        QrToken forged = new QrToken(token.walletId(), token.ownerName(), 9999.0, token.currency(), token.nonce(),
                token.issuedAt(), token.expiresAt(), token.signature());
        QrToken otherWallet = s.generateQrToken("w_attendee_02", 300, T);

        SyncBatchResult r = s.syncOfflineBatch("POS_TEST", List.of(
                new OfflineTransaction("k_no_token", "w_attendee_01", "w_bar_north", 5, null, T + 5),
                new OfflineTransaction("k_forged", "w_attendee_01", "w_bar_north", 5, forged, T + 5),
                new OfflineTransaction("k_wrong_wallet", "w_attendee_01", "w_bar_north", 5, otherWallet, T + 5),
                new OfflineTransaction("k_expired", "w_attendee_01", "w_bar_north", 5, token, T + 3600),
                new OfflineTransaction("k_overdraft", "w_attendee_01", "w_bar_north", 180.01, token, T + 5),
                new OfflineTransaction("k_unknown_credit", "w_attendee_01", "w_ghost", 5, token, T + 5),
                new OfflineTransaction("k_self", "w_attendee_01", "w_attendee_01", 5, token, T + 5)
        ), T + 10);
        assertEquals(0, r.syncedCount(), "No invalid transaction may settle");
        assertEquals(7, r.rejectedReasons().size(), "Every invalid transaction gets a reason: " + r.rejectedReasons());
        assertClose(totalBefore, total(s), 1e-9, "Rejected items must not move money");
        assertClose(180.0, balance(s, "w_attendee_01"), 1e-9, "Attendee balance untouched");

        SyncBatchResult ok = s.syncOfflineBatch("POS_TEST", List.of(
                new OfflineTransaction("k_ok", "w_attendee_01", "w_bar_north", 180.00, token, T + 5)), T + 10);
        assertEquals(1, ok.syncedCount(), "Spending the exact balance settles");
        assertClose(0.0, balance(s, "w_attendee_01"), 1e-9, "Attendee drained to 0.00, never below");
        assertEquals(token.nonce(), s.getState(5).recentLedger().getFirst().qrNonce(), "Ledger stores the real QR nonce");
    }

    private static void testTopUp() {
        PulseVenueService s = new PulseVenueService();
        double totalBefore = total(s);
        Wallet w = s.topUp("w_attendee_03", 50.0, "topup_test_1", T);
        assertClose(170.0, w.balance(), 1e-9, "120.00 + 50.00");
        s.topUp("w_attendee_03", 50.0, "topup_test_1", T + 1); // retry
        assertClose(170.0, balance(s, "w_attendee_03"), 1e-9, "Same idempotency key must not top up twice");
        assertClose(1_000_000.0 - 50.0, balance(s, PulseVenueService.TREASURY_WALLET_ID), 1e-9, "Treasury debited");
        assertClose(totalBefore, total(s), 1e-9, "Top-up conserves total money");
        assertThrows(java.util.NoSuchElementException.class, () -> s.topUp("w_ghost", 10, null, T), "Unknown wallet");
        assertThrows(IllegalArgumentException.class, () -> s.topUp("w_attendee_03", 0.001, null, T), "Sub-cent amount");
    }

    private static void testZoneStatusesAndDiscountReset() {
        assertEquals("NORMAL", PulseVenueService.statusFor(0.6999, 0.85), "< 70% is NORMAL");
        assertEquals("ELEVATED", PulseVenueService.statusFor(0.70, 0.85), "70% is ELEVATED");
        assertEquals("BOTTLENECK", PulseVenueService.statusFor(0.85, 0.85), "85% is BOTTLENECK");

        PulseVenueService s = new PulseVenueService();
        List<FlashDiscount> surge = s.updateZoneTelemetry(Map.of("8a2a1072b51ffff", 14000), T); // north bar by H3 index
        assertEquals(1, surge.size(), "North bar at 93% must emit one discount");
        assertEquals("Z_BAR_SOUTH", surge.getFirst().targetZoneId(), "Target is the least-occupied NORMAL bar/food zone");
        assertEquals(1, s.getActiveDiscounts().size(), "Discount is stored as active");

        List<FlashDiscount> reset = s.updateZoneTelemetry(Map.of("Z_BAR_NORTH", 11800), T + 5);
        assertTrue(reset.isEmpty() && s.getActiveDiscounts().isEmpty(), "Discounts deactivate once congestion clears");
        long tracked = s.getState(5).totalAttendeesTracked();
        assertEquals(s.getZones().stream().mapToLong(H3Zone::currentCount).sum(), tracked, "totalAttendeesTracked = sum of zone counts");
    }

    private static void testGpsToH3() throws Exception {
        LatLng northBar = H3Core.newInstance().cellToLatLng("8a2a1072b51ffff");
        PulseVenueService s = new PulseVenueService();
        GpsIngestResult r = s.ingestGps(List.of(
                new GpsPoint(northBar.lat, northBar.lng),
                new GpsPoint(northBar.lat, northBar.lng),
                new GpsPoint(44.4268, 26.1025) // Bucharest: no venue zone
        ), T);
        assertEquals(2, r.mappedPoints(), "Points at the zone cell centre are mapped");
        assertEquals(1, r.unmappedPoints(), "Points outside every zone cell are unmapped");
        assertEquals(2, r.zoneCounts().get("Z_BAR_NORTH"), "Headcount aggregated per zone");
        assertThrows(IllegalArgumentException.class, () -> s.ingestGps(List.of(new GpsPoint(91, 0)), T), "Latitude out of range");
    }

    private static void testHttpLayer() throws Exception {
        HttpServer server = new PulseVenueApplication(new PulseVenueService(), "in-memory").startServer(0);
        try {
            String base = "http://localhost:" + server.getAddress().getPort();
            HttpClient http = HttpClient.newHttpClient();

            HttpResponse<String> preflight = http.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/transactions/sync"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, preflight.statusCode(), "OPTIONS preflight answers 204");
            assertContains(preflight.headers().firstValue("Access-Control-Allow-Methods").orElse(""), "POST", "Preflight allows POST");

            assertEquals(405, get(http, base + "/api/v1/qr/generate").statusCode(), "GET on a POST route is 405");
            assertEquals(404, get(http, base + "/api/v1/nope").statusCode(), "Unknown route is 404");
            assertEquals(400, post(http, base + "/api/v1/qr/generate", "{not json").statusCode(), "Malformed JSON is 400");
            assertEquals(404, post(http, base + "/api/v1/qr/generate", "{\"walletId\":\"w_ghost\"}").statusCode(), "Unknown wallet is 404");

            String state = get(http, base + "/api/v1/state").body();
            for (String key : List.of("wallets", "recentLedger", "zones", "activeDiscounts", "totalAttendeesTracked")) {
                assertContains(state, "\"" + key + "\"", "State contract has " + key);
            }

            String token = post(http, base + "/api/v1/qr/generate", "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":300}").body();
            long now = System.currentTimeMillis() / 1000;
            String batch = "{\"posTerminalId\":\"POS_HTTP\",\"transactions\":[{\"idempotencyKey\":\"http_1\",\"debitWalletId\":\"w_attendee_01\","
                    + "\"creditWalletId\":\"w_bar_north\",\"amount\":12.5,\"createdOfflineAt\":" + now + ",\"qrToken\":" + token + "}]}";
            String first = post(http, base + "/api/v1/transactions/sync", batch).body();
            String retry = post(http, base + "/api/v1/transactions/sync", batch).body();
            assertContains(first, "\"syncedCount\":1", "First sync settles: " + first);
            assertContains(retry, "\"skippedDuplicates\":1", "Retry is skipped: " + retry);
        } finally {
            server.stop(0);
        }
    }

    // --- helpers ---

    private interface Body { void run() throws Exception; }

    private static Runnable safe(Body body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
    }

    private static HttpResponse<String> get(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient http, String url, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static double total(PulseVenueService s) {
        return s.getWallets().stream().mapToDouble(Wallet::balance).sum();
    }

    private static double balance(PulseVenueService s, String id) {
        return s.getWallets().stream().filter(w -> w.walletId().equals(id)).findFirst().orElseThrow().balance();
    }

    private static void assertThrows(Class<? extends Throwable> type, Runnable action, String message) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw new AssertionError(message + ": expected " + type.getSimpleName() + " but got " + t);
        }
        throw new AssertionError(message + ": expected " + type.getSimpleName());
    }
}
