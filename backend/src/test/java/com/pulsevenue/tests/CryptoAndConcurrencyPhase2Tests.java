package com.pulsevenue.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsevenue.PulseVenueApplication;
import com.pulsevenue.model.Models.GpsIngestResult;
import com.pulsevenue.model.Models.GpsPoint;
import com.pulsevenue.model.Models.H3Zone;
import com.pulsevenue.model.Models.OfflineTransaction;
import com.pulsevenue.model.Models.QrToken;
import com.pulsevenue.model.Models.SyncBatchResult;
import com.pulsevenue.model.Models.Wallet;
import com.pulsevenue.service.PulseVenueService;
import com.pulsevenue.simulator.CrowdSimulator;
import com.pulsevenue.simulator.CrowdSimulator.SimulationTickReport;
import com.sun.net.httpserver.HttpServer;
import com.uber.h3core.H3Core;
import com.uber.h3core.util.LatLng;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.pulsevenue.tests.TestAssert.assertClose;
import static com.pulsevenue.tests.TestAssert.assertContains;
import static com.pulsevenue.tests.TestAssert.assertEquals;
import static com.pulsevenue.tests.TestAssert.assertFalse;
import static com.pulsevenue.tests.TestAssert.assertTrue;
import static com.pulsevenue.tests.TestAssert.runTest;

/**
 * Issue #50 (QA / Tester) — Sections 3, 4 & 5:
 *   TC-18: Cross-Platform ADR-001 Crypto Parity (Java javax.crypto.Mac <-> WebCrypto SubtleCrypto)
 *   TC-19: Server-Side Sync Signature Verification, Clock-Skew Boundaries & Replay/Double-Spend Protection
 *   TC-20: Real Uber H3 Resolution-10 Spatial Mapping & 80,000-Agent Virtual-Thread Multi-Wallet Benchmark
 *   TC-21: Automated Full-Stack E2E Smoke Flow (Attendee QR -> Offline POS -> Sync -> Bottleneck -> Promo)
 */
public final class CryptoAndConcurrencyPhase2Tests {

    private static final long BASE_TIME = 1762250000L;
    private static final int BENCHMARK_AGENTS = 80_000;
    private static final long MAX_TICK_MS = 2000L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private CryptoAndConcurrencyPhase2Tests() {}

    public static void runAll() {
        System.out.println("\n--- [#50] Cross-Platform Crypto, H3/80k Concurrency & E2E Suite (TC-18..TC-21) ---");
        runTest("TC-18", "Cross-platform ADR-001 Java Mac <-> WebCrypto SubtleCrypto parity",
                safe(CryptoAndConcurrencyPhase2Tests::testCrossPlatformJavaAndWebCryptoParity));
        runTest("TC-19", "Server-side sync signature, clock-skew & replay/double-spend defense",
                CryptoAndConcurrencyPhase2Tests::testServerSideSyncClockSkewAndReplayProtection);
        runTest("TC-20", "Real Uber H3 res-10 GPS mapping & 80k virtual-thread multi-wallet load",
                safe(CryptoAndConcurrencyPhase2Tests::testRealH3SpatialAnd80kVirtualThreadBenchmark));
        runTest("TC-21", "Full-stack HTTP E2E flow: QR -> Offline POS -> Sync -> Surge -> Promo",
                safe(CryptoAndConcurrencyPhase2Tests::testFullStackHttpEndToEndSmokeFlow));
    }

    /**
     * TC-18: Verifies ADR-001 canonical payload formatting across comma-decimal locales (DE, FR, RO),
     * validates multiple golden vectors, and executes live cross-runtime verification against
     * frontend/src/utils/offlineCrypto.js using Node's W3C WebCrypto (globalThis.crypto.subtle).
     */
    private static void testCrossPlatformJavaAndWebCryptoParity() throws Exception {
        Locale originalLocale = Locale.getDefault();
        try {
            for (Locale commaLocale : List.of(Locale.GERMANY, Locale.FRANCE, Locale.forLanguageTag("ro-RO"))) {
                Locale.setDefault(commaLocale);
                assertEquals("w_attendee_01|180.00|RON|abcd1234|1762250000|1762250300",
                        PulseVenueService.canonicalPayload("w_attendee_01", 180.0, "RON", "abcd1234",
                                BASE_TIME, BASE_TIME + 300),
                        "ADR-001 payload must force dot decimal separator under locale " + commaLocale);
                assertEquals("w_attendee_05|0.05|RON|ef901234|1762250000|1762250060",
                        PulseVenueService.canonicalPayload("w_attendee_05", 0.05, "RON", "ef901234",
                                BASE_TIME, BASE_TIME + 60),
                        "Sub-unit balance must format to 2 dot-separated decimals under locale " + commaLocale);
            }

            PulseVenueService service = new PulseVenueService();
            QrToken golden = new QrToken("w_attendee_01", "Alex Popescu (Attendee)", 180.00, "RON",
                    "abcd1234", BASE_TIME, BASE_TIME + 300,
                    "5d5129e9524c700f85adf09cd669b35aaae6da5d621c55f405bede5d0fb50119");
            assertTrue(service.verifyQrTokenOffline(golden, 25.00, 0.0, BASE_TIME + 30).valid(),
                    "ADR-001 golden HMAC vector must pass Java offline verification");

            // Live cross-runtime interoperability: sign in Java, verify in frontend offlineCrypto.js (WebCrypto)
            Path frontendCrypto = resolveRepoFile("frontend/src/utils/offlineCrypto.js");
            if (frontendCrypto != null && isNodeRuntimeAvailable()) {
                Locale.setDefault(Locale.forLanguageTag("ro-RO"));
                QrToken liveToken = service.generateQrToken("w_attendee_01", 180, BASE_TIME);
                String tokenB64 = Base64.getEncoder().encodeToString(
                        JSON.writeValueAsString(liveToken).getBytes(StandardCharsets.UTF_8));
                String uriB64 = Base64.getEncoder().encodeToString(
                        frontendCrypto.toAbsolutePath().normalize().toUri().toString().getBytes(StandardCharsets.UTF_8));

                String nodeScript = "const uri = Buffer.from(process.argv[1], 'base64').toString('utf8');"
                        + "const tok = JSON.parse(Buffer.from(process.argv[2], 'base64').toString('utf8'));"
                        + "import(uri).then(async (m) => {"
                        + " const sigOk = await m.verifyLocalSignature(tok);"
                        + " const res = await m.verifyQrTokenOffline(tok, 2550, [], " + (BASE_TIME + 15) + ");"
                        + " if (!sigOk || res.remainingCents !== 15450) { process.exit(2); }"
                        + " console.log('WEBCRYPTO_OK:' + res.remainingCents);"
                        + "}).catch((e) => { console.error(e); process.exit(1); });";

                Process proc = new ProcessBuilder("node", "--input-type=module", "-e", nodeScript, uriB64, tokenB64)
                        .redirectErrorStream(true)
                        .start();
                boolean finished = proc.waitFor(10, TimeUnit.SECONDS);
                String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                assertTrue(finished && proc.exitValue() == 0,
                        "Frontend WebCrypto offlineCrypto.js failed to verify Java QrToken: " + out);
                assertContains(out, "WEBCRYPTO_OK:15450",
                        "WebCrypto remainingCents must equal 15450 (180.00 - 25.50 RON)");
            }
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    /**
     * TC-19: Verifies server-side QR signature re-verification on batch sync, exact +-60s clock-skew
     * offline acceptance window (even when synced hours later), idempotency replay protection, and
     * offline double-spend protection across multiple POS terminals sharing a stale balance snapshot.
     */
    private static void testServerSideSyncClockSkewAndReplayProtection() {
        PulseVenueService service = new PulseVenueService();
        double initialSystemTotal = sumWallets(service);
        QrToken validToken = service.generateQrToken("w_attendee_01", 120, BASE_TIME);

        // 1. Field-level tampering variants must all be rejected cleanly during sync
        QrToken tamperedCurrency = new QrToken(validToken.walletId(), validToken.ownerName(),
                validToken.balanceSnapshot(), "EUR", validToken.nonce(),
                validToken.issuedAt(), validToken.expiresAt(), validToken.signature());
        QrToken tamperedNonce = new QrToken(validToken.walletId(), validToken.ownerName(),
                validToken.balanceSnapshot(), validToken.currency(), "deadbeef",
                validToken.issuedAt(), validToken.expiresAt(), validToken.signature());
        QrToken upperHexSig = new QrToken(validToken.walletId(), validToken.ownerName(),
                validToken.balanceSnapshot(), validToken.currency(), validToken.nonce(),
                validToken.issuedAt(), validToken.expiresAt(), validToken.signature().toUpperCase(Locale.US));

        SyncBatchResult tamperedResult = service.syncOfflineBatch("POS_SEC_01", List.of(
                new OfflineTransaction("tc19_cur", "w_attendee_01", "w_bar_north", 10.0, tamperedCurrency, BASE_TIME + 5),
                new OfflineTransaction("tc19_non", "w_attendee_01", "w_bar_north", 10.0, tamperedNonce, BASE_TIME + 5),
                new OfflineTransaction("tc19_hex", "w_attendee_01", "w_bar_north", 10.0, upperHexSig, BASE_TIME + 5)
        ), BASE_TIME + 30);
        assertEquals(0, tamperedResult.syncedCount(), "All tampered signature variants must be rejected");
        assertEquals(3, tamperedResult.rejectedReasons().size(), "Each tampered item must report Invalid QR signature");

        // 2. Clock-skew boundaries (+-60s around [issuedAt, expiresAt]) synced 4 hours later
        long delayedSyncTime = BASE_TIME + 14_400L; // 4-hour venue backhaul outage
        SyncBatchResult skewResult = service.syncOfflineBatch("POS_SEC_01", List.of(
                new OfflineTransaction("tc19_skew_early_bad", "w_attendee_01", "w_bar_north", 10.0,
                        validToken, BASE_TIME - 61),
                new OfflineTransaction("tc19_skew_early_ok", "w_attendee_01", "w_bar_north", 10.0,
                        validToken, BASE_TIME - 60),
                new OfflineTransaction("tc19_skew_late_ok", "w_attendee_01", "w_bar_north", 15.0,
                        validToken, BASE_TIME + 120 + 60),
                new OfflineTransaction("tc19_skew_late_bad", "w_attendee_01", "w_bar_north", 10.0,
                        validToken, BASE_TIME + 120 + 61)
        ), delayedSyncTime);
        assertEquals(2, skewResult.syncedCount(), "Payments within +-60s offline skew must settle even 4h later");
        assertEquals(2, skewResult.rejectedReasons().size(), "Payments outside +-60s skew must be rejected");
        assertClose(155.00, walletBalance(service, "w_attendee_01"), 1e-6, "180.00 - 10.00 - 15.00 = 155.00");

        // 3. Cross-terminal replay & stale-snapshot double-spend defense
        // Replay of already-settled idempotencyKey from another terminal -> skippedDuplicates == 1
        SyncBatchResult replay = service.syncOfflineBatch("POS_SEC_02", List.of(
                new OfflineTransaction("tc19_skew_early_ok", "w_attendee_01", "w_bar_north", 10.0,
                        validToken, BASE_TIME - 60)
        ), delayedSyncTime + 10);
        assertEquals(0, replay.syncedCount(), "Replayed idempotencyKey must not re-settle");
        assertEquals(1, replay.skippedDuplicates(), "Replayed idempotencyKey must increment skippedDuplicates");

        // Stale snapshot double-spend: w_attendee_01 has 155.00 left, tries two 100.00 offline spends at North & South bars
        SyncBatchResult barNorth = service.syncOfflineBatch("POS_NORTH_01", List.of(
                new OfflineTransaction("tc19_ds_north", "w_attendee_01", "w_bar_north", 100.00, validToken, BASE_TIME + 20)
        ), delayedSyncTime + 20);
        SyncBatchResult barSouth = service.syncOfflineBatch("POS_SOUTH_01", List.of(
                new OfflineTransaction("tc19_ds_south", "w_attendee_01", "w_bar_south", 100.00, validToken, BASE_TIME + 25)
        ), delayedSyncTime + 25);

        assertEquals(1, barNorth.syncedCount(), "First 100.00 spend within real 155.00 balance settles");
        assertEquals(0, barSouth.syncedCount(), "Second 100.00 spend exceeding remaining 55.00 is rejected");
        assertEquals(1, barSouth.rejectedReasons().size(), "Double-spend attempt reports insufficient funds");
        assertClose(55.00, walletBalance(service, "w_attendee_01"), 1e-6, "Attendee balance stays at 55.00 (>= 0)");
        assertClose(initialSystemTotal, sumWallets(service), 1e-9, "Zero money created or lost under attacks");
    }

    /**
     * TC-20: Validates real Uber H3 resolution-10 spatial coordinate indexing across all 6 venue hexes
     * and runs a 4-wave 80,000-agent virtual-thread concurrency benchmark across multiple attendee & bar
     * wallets (< 2000ms per wave, 0.000000 RON drift).
     */
    private static void testRealH3SpatialAnd80kVirtualThreadBenchmark() throws Exception {
        PulseVenueService service = new PulseVenueService();
        H3Core h3 = H3Core.newInstance();

        // 1. Verify all 6 seeded zones carry valid, distinct resolution-10 H3 hex indices and map GPS centroids
        List<H3Zone> seededZones = service.getZones();
        assertEquals(6, seededZones.size(), "Expected 6 seeded H3 venue zones");
        Set<String> uniqueCells = new HashSet<>();
        List<GpsPoint> burst = new ArrayList<>();

        for (int idx = 0; idx < seededZones.size(); idx++) {
            H3Zone z = seededZones.get(idx);
            assertTrue(h3.isValidCell(z.h3Index()), "Invalid H3 cell index: " + z.h3Index());
            assertEquals(10, h3.getResolution(z.h3Index()), "Zone " + z.zoneId() + " must be H3 resolution 10");
            uniqueCells.add(z.h3Index());

            LatLng centroid = h3.cellToLatLng(z.h3Index());
            int copies = (idx + 1) * 25; // 25, 50, 75, 100, 125, 150 = 525 mapped GPS fixes
            for (int c = 0; c < copies; c++) {
                burst.add(new GpsPoint(centroid.lat, centroid.lng));
            }
        }
        assertEquals(6, uniqueCells.size(), "All 6 venue zones must occupy distinct H3 resolution-10 cells");

        // Add 75 out-of-venue GPS points (Bucharest & Cluj) -> 600 total fixes
        for (int i = 0; i < 75; i++) {
            burst.add(new GpsPoint(44.4268, 26.1025));
        }

        GpsIngestResult gpsResult = service.ingestGps(burst, BASE_TIME);
        assertEquals(525, gpsResult.mappedPoints(), "All 525 in-cell GPS coordinates must map to their H3 zones");
        assertEquals(75, gpsResult.unmappedPoints(), "All 75 out-of-venue coordinates must be counted as unmapped");
        assertEquals(6, gpsResult.zoneCounts().size(), "All 6 H3 zones must receive mapped headcounts");

        // 2. Re-run 80,000-agent virtual-thread benchmark across 4 waves (including H3 hex surge + multi-wallet check)
        PulseVenueService simService = new PulseVenueService();
        CrowdSimulator simulator = new CrowdSimulator(simService);
        double totalBefore = sumWallets(simService);
        double demoWalletBefore = walletBalance(simService, "w_attendee_01");

        List<SimulationTickReport> waves = List.of(
                simulator.runTick(BENCHMARK_AGENTS, null),
                simulator.runTick(BENCHMARK_AGENTS, "Z_STAGE_MAIN"),
                simulator.runTick(BENCHMARK_AGENTS, "8a2a1072b51ffff"), // surge by raw H3 cell index (Z_BAR_NORTH)
                simulator.runTick(BENCHMARK_AGENTS, "Z_BAR_VIP")
        );

        int totalPosSettled = 0;
        for (SimulationTickReport r : waves) {
            assertEquals(BENCHMARK_AGENTS, r.totalAgentsSimulated(), "Wave must simulate 80,000 virtual-thread agents");
            assertTrue(r.elapsedMillis() < MAX_TICK_MS,
                    "80k virtual-thread wave exceeded 2000ms SLA: " + r.elapsedMillis() + "ms");
            totalPosSettled += r.sampleBatchTransactionsSynced();
        }

        assertFalse(waves.get(2).bottlenecksTriggered().isEmpty(),
                "Surging by raw H3 cell index 8a2a1072b51ffff must trigger Z_BAR_NORTH bottleneck");
        assertTrue(waves.get(2).activeDiscountsCount() >= 1, "H3 surge wave must activate relief flash discount");
        assertTrue(totalPosSettled >= 150,
                "Multi-wallet synthetic spenders (w_attendee_02..05) must settle >= 150 txns across 4 waves, got "
                        + totalPosSettled);

        // Demo wallet w_attendee_01 must remain untouched while synthetic attendee & bar wallets move funds
        assertClose(demoWalletBefore, walletBalance(simService, "w_attendee_01"), 1e-9,
                "Live demo wallet w_attendee_01 must not be drained by simulator waves");
        assertTrue(walletBalance(simService, "w_bar_north") > 5000.00
                        && walletBalance(simService, "w_bar_south") > 3200.00
                        && walletBalance(simService, "w_bar_vip") > 7500.00,
                "All 3 bar POS wallets must receive settled payments during multi-wallet simulation");

        double totalAfter = sumWallets(simService);
        assertClose(totalBefore, totalAfter, 1e-6, "Zero ledger drift across 320,000 virtual-thread agent decisions");
    }

    /**
     * TC-21: Automated Full-Stack HTTP E2E Smoke Test:
     *   1. Attendee generates rotating signed QR token
     *   2. Offline Bartender POS verifies QR offline & queues order
     *   3. Bartender reconnects & syncs batch (plus duplicate retry check)
     *   4. Crowd surge triggers BOTTLENECK at North Main Bar -> 20% Flash Discount at South Chill Bar
     *   5. Attendee redeems discounted order at South Chill Bar, tops up wallet, and ledger drift == 0.00 RON
     */
    private static void testFullStackHttpEndToEndSmokeFlow() throws Exception {
        PulseVenueService service = new PulseVenueService();
        HttpServer server = new PulseVenueApplication(service, "in-memory").startServer(0);
        try {
            String base = "http://localhost:" + server.getAddress().getPort();
            HttpClient http = HttpClient.newHttpClient();
            double initialTotal = sumWalletsFromHttp(http, base);

            // Step 1: Attendee generates QR token
            JsonNode qr1 = JSON.readTree(postJson(http, base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":300}").body());
            assertEquals("w_attendee_01", qr1.path("walletId").asText(), "E2E Step 1: Attendee QR generated");

            // Step 2: Bartender POS verifies QR offline for 25.00 RON order
            String verifyPayload = String.format(Locale.US,
                    "{\"walletId\":\"%s\",\"ownerName\":\"%s\",\"balanceSnapshot\":%.2f,\"currency\":\"%s\","
                            + "\"nonce\":\"%s\",\"issuedAt\":%d,\"expiresAt\":%d,\"signature\":\"%s\","
                            + "\"orderAmount\":25.00,\"localAlreadySpent\":0.00}",
                    qr1.path("walletId").asText(), qr1.path("ownerName").asText(),
                    qr1.path("balanceSnapshot").asDouble(), qr1.path("currency").asText(),
                    qr1.path("nonce").asText(), qr1.path("issuedAt").asLong(),
                    qr1.path("expiresAt").asLong(), qr1.path("signature").asText());
            JsonNode verifyRes = JSON.readTree(postJson(http, base + "/api/v1/qr/verify-offline", verifyPayload).body());
            assertTrue(verifyRes.path("valid").asBoolean(), "E2E Step 2: Offline POS verification must pass");
            assertClose(155.00, verifyRes.path("remainingOfflineBalance").asDouble(), 1e-6, "Remaining = 155.00 RON");

            // Step 3: POS batch sync + duplicate retry
            long now = Instant.now().getEpochSecond();
            String syncBatch1 = "{\"posTerminalId\":\"POS_NORTH_01\",\"transactions\":[{"
                    + "\"idempotencyKey\":\"e2e_tx_01\",\"debitWalletId\":\"w_attendee_01\","
                    + "\"creditWalletId\":\"w_bar_north\",\"amount\":25.00,\"createdOfflineAt\":" + now
                    + ",\"qrToken\":" + JSON.writeValueAsString(qr1) + "}]}";
            JsonNode sync1 = JSON.readTree(postJson(http, base + "/api/v1/transactions/sync", syncBatch1).body());
            JsonNode sync1Retry = JSON.readTree(postJson(http, base + "/api/v1/transactions/sync", syncBatch1).body());
            assertEquals(1, sync1.path("syncedCount").asInt(), "E2E Step 3: Batch sync settles 1 payment");
            assertEquals(1, sync1Retry.path("skippedDuplicates").asInt(), "E2E Step 3b: Retry deduplicated");

            // Step 4: Crowd bottleneck surge at North Main Bar -> 20% Flash Discount at South Chill Bar
            JsonNode surgeRes = JSON.readTree(postJson(http, base + "/api/v1/telemetry/simulate-tick",
                    "{\"zoneCounts\":{\"8a2a1072b51ffff\":14250,\"8a2a1072b12ffff\":4400}}").body());
            assertEquals(1, surgeRes.path("activeDiscountsCount").asInt(), "E2E Step 4: Bottleneck triggers promo");
            JsonNode promo = surgeRes.path("discounts").get(0);
            assertEquals("Z_BAR_NORTH", promo.path("congestedZoneId").asText(), "Congested zone is Z_BAR_NORTH");
            assertEquals("Z_BAR_SOUTH", promo.path("targetZoneId").asText(), "Relief target zone is Z_BAR_SOUTH");
            int discountPct = promo.path("discountPercent").asInt();
            assertEquals(20, discountPct, "Flash discount is 20% OFF");

            // Step 5: Attendee moves to South Chill Bar, buys 20.00 RON Beer at 20% OFF (16.00 RON), then tops up 41.00
            double discountedPrice = 20.00 * (100 - discountPct) / 100.0; // 16.00 RON
            String qr2Raw = postJson(http, base + "/api/v1/qr/generate",
                    "{\"walletId\":\"w_attendee_01\",\"ttlSeconds\":300}").body();
            String syncBatch2 = String.format(Locale.US,
                    "{\"posTerminalId\":\"POS_SOUTH_01\",\"transactions\":[{"
                            + "\"idempotencyKey\":\"e2e_tx_02_promo\",\"debitWalletId\":\"w_attendee_01\","
                            + "\"creditWalletId\":\"w_bar_south\",\"amount\":%.2f,\"createdOfflineAt\":%d,"
                            + "\"qrToken\":%s}]}",
                    discountedPrice, now + 5, qr2Raw);
            JsonNode sync2 = JSON.readTree(postJson(http, base + "/api/v1/transactions/sync", syncBatch2).body());
            assertEquals(1, sync2.path("syncedCount").asInt(), "E2E Step 5a: Discounted South Bar payment settled");

            JsonNode toppedUp = JSON.readTree(postJson(http, base + "/api/v1/wallets/topup",
                    "{\"walletId\":\"w_attendee_01\",\"amount\":41.00,\"idempotencyKey\":\"e2e_topup_01\"}").body());
            assertClose(180.00, toppedUp.path("balance").asDouble(), 1e-6,
                    "E2E Step 5b: 180.00 - 25.00 - 16.00 + 41.00 restores attendee balance to 180.00 RON");

            double finalTotal = sumWalletsFromHttp(http, base);
            assertClose(initialTotal, finalTotal, 1e-6, "E2E final invariant: 0.00 RON system-wide drift");
        } finally {
            server.stop(0);
        }
    }

    // --- Helpers ---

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

    private static Path resolveRepoFile(String relativePath) {
        Path direct = Path.of(relativePath);
        if (Files.exists(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(relativePath);
        if (Files.exists(parent)) {
            return parent;
        }
        return null;
    }

    private static boolean isNodeRuntimeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "-v").start();
            return p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static HttpResponse<String> postJson(HttpClient http, String url, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static double sumWalletsFromHttp(HttpClient http, String baseUrl) throws Exception {
        HttpResponse<String> res = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/state")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        double sum = 0.0;
        for (JsonNode w : JSON.readTree(res.body()).path("wallets")) {
            sum += w.path("balance").asDouble();
        }
        return sum;
    }

    private static double sumWallets(PulseVenueService service) {
        return service.getWallets().stream().mapToDouble(Wallet::balance).sum();
    }

    private static double walletBalance(PulseVenueService service, String walletId) {
        return service.getWallets().stream()
                .filter(w -> walletId.equals(w.walletId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Wallet not found: " + walletId))
                .balance();
    }
}
