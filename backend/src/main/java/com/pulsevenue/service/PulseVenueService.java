package com.pulsevenue.service;

import com.pulsevenue.model.Models.*;
import com.pulsevenue.store.InMemoryStore;
import com.pulsevenue.store.Store;
import com.uber.h3core.H3Core;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Business rules for wallets, QR tokens, ledger sync and crowd telemetry.
 * Error contract for callers: IllegalArgumentException = bad input (400),
 * NoSuchElementException = unknown wallet (404), IllegalStateException = conflict (409).
 */
public class PulseVenueService {

    /** ADR-001 HMAC key. Override with PULSEVENUE_HMAC_SECRET outside local dev. */
    public static final String VENUE_HMAC_SECRET = Optional.ofNullable(System.getenv("PULSEVENUE_HMAC_SECRET"))
            .filter(s -> !s.isBlank())
            .orElse("pulsevenue-offline-signing-secret-2026");

    public static final String TREASURY_WALLET_ID = "w_organizer";
    public static final double ELEVATED_RATIO = 0.70;
    public static final int FLASH_DISCOUNT_PERCENT = 20;
    public static final int H3_RESOLUTION = 10;
    /** Tolerated POS/phone clock difference when re-checking a token's validity window at sync time. */
    private static final long CLOCK_SKEW_SECONDS = 60;

    private final Store store;
    private H3Core h3; // loaded on first GPS call: native library

    public PulseVenueService() {
        this(new InMemoryStore());
    }

    public PulseVenueService(Store store) {
        this.store = store;
    }

    // --- QR tokens (ISS-05, ADR-001) -----------------------------------------

    public QrToken generateQrToken(String walletId, int ttlSeconds, long nowEpochSeconds) {
        if (ttlSeconds <= 0 || ttlSeconds > 3600) {
            throw new IllegalArgumentException("ttlSeconds must be between 1 and 3600");
        }
        Wallet wallet = requireWallet(walletId);
        String nonce = UUID.randomUUID().toString().substring(0, 8);
        long expiresAt = nowEpochSeconds + ttlSeconds;
        String signature = sign(wallet.walletId(), wallet.balance(), wallet.currency(), nonce, nowEpochSeconds, expiresAt);
        return new QrToken(wallet.walletId(), wallet.ownerName(), wallet.balance(), wallet.currency(),
                nonce, nowEpochSeconds, expiresAt, signature);
    }

    /** Offline check a POS performs: signature, expiry and remaining snapshot balance. */
    public OfflineVerificationResult verifyQrTokenOffline(
            QrToken token, double orderAmount, double localAlreadySpent, long checkTimestamp) {

        if (token == null || orderAmount <= 0) {
            return new OfflineVerificationResult(false, "Invalid parameters: token null or order amount <= 0", 0.0);
        }
        if (checkTimestamp > token.expiresAt()) {
            return new OfflineVerificationResult(false, "Token expired", 0.0);
        }
        if (!signatureValid(token)) {
            return new OfflineVerificationResult(false, "Invalid HMAC signature", 0.0);
        }
        long availableCents = cents(token.balanceSnapshot()) - cents(localAlreadySpent);
        long remainingCents = availableCents - cents(orderAmount);
        if (remainingCents < 0) {
            return new OfflineVerificationResult(false,
                    String.format(Locale.US, "Insufficient balance. Available: %.2f RON", Math.max(0, availableCents) / 100.0),
                    Math.max(0, availableCents) / 100.0);
        }
        return new OfflineVerificationResult(true, "Offline verification successful", remainingCents / 100.0);
    }

    private boolean signatureValid(QrToken t) {
        if (t.walletId() == null || t.currency() == null || t.nonce() == null || t.signature() == null) return false;
        String expected = sign(t.walletId(), t.balanceSnapshot(), t.currency(), t.nonce(), t.issuedAt(), t.expiresAt());
        return java.security.MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), t.signature().getBytes(StandardCharsets.UTF_8));
    }

    /** ADR-001 canonical payload: walletId|balance(2dp, dot decimal)|currency|nonce|issuedAt|expiresAt. */
    public static String canonicalPayload(String walletId, double balance, String currency, String nonce, long issuedAt, long expiresAt) {
        return String.format(Locale.US, "%s|%.2f|%s|%s|%d|%d", walletId, balance, currency, nonce, issuedAt, expiresAt);
    }

    private static String sign(String walletId, double balance, String currency, String nonce, long issuedAt, long expiresAt) {
        return hmacSha256Hex(canonicalPayload(walletId, balance, currency, nonce, issuedAt, expiresAt), VENUE_HMAC_SECRET);
    }

    static String hmacSha256Hex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to calculate HMAC-SHA256 signature", e);
        }
    }

    // --- Ledger (ISS-10) ----------------------------------------------------

    /**
     * Settles each transaction atomically and independently: one bad transaction is reported in
     * rejectedReasons without blocking the rest of the batch.
     */
    public SyncBatchResult syncOfflineBatch(String posTerminalId, List<OfflineTransaction> transactions, long syncTimestamp) {
        if (transactions == null || transactions.isEmpty()) {
            return new SyncBatchResult(posTerminalId, 0, 0, List.of());
        }
        int synced = 0;
        int duplicates = 0;
        List<String> rejected = new ArrayList<>();

        for (OfflineTransaction tx : transactions) {
            String key = tx.idempotencyKey() == null ? "" : tx.idempotencyKey().trim();
            String problem = validate(tx);
            if (problem != null) {
                rejected.add((key.isEmpty() ? "(no idempotencyKey)" : key) + ": " + problem);
                continue;
            }
            LedgerEntry entry = new LedgerEntry(0, key, tx.debitWalletId(), tx.creditWalletId(), roundCents(tx.amount()),
                    posTerminalId, tx.qrToken().nonce(), tx.createdOfflineAt(), syncTimestamp);
            switch (store.settle(entry)) {
                case SETTLED -> synced++;
                case DUPLICATE -> duplicates++;
                case INSUFFICIENT_FUNDS -> rejected.add(key + ": Insufficient funds in wallet " + tx.debitWalletId());
                case UNKNOWN_WALLET -> rejected.add(key + ": Unknown wallet " + tx.debitWalletId() + " or " + tx.creditWalletId());
            }
        }
        return new SyncBatchResult(posTerminalId, synced, duplicates, rejected);
    }

    /** @return null when the transaction may be settled, otherwise the rejection reason. */
    private String validate(OfflineTransaction tx) {
        if (tx.idempotencyKey() == null || tx.idempotencyKey().isBlank()) {
            return "Missing idempotency key for transaction debiting " + tx.debitWalletId();
        }
        if (tx.debitWalletId() == null || tx.creditWalletId() == null) return "Missing debit or credit wallet";
        if (tx.debitWalletId().equals(tx.creditWalletId())) return "Debit and credit wallet must differ";
        if (roundCents(tx.amount()) <= 0) return "Amount must be at least 0.01";
        QrToken t = tx.qrToken();
        if (t == null) return "Missing qrToken: the server re-verifies every offline payment";
        if (!tx.debitWalletId().equals(t.walletId())) return "qrToken belongs to " + t.walletId() + ", not " + tx.debitWalletId();
        if (!signatureValid(t)) return "Invalid QR signature";
        // The token must have been valid when the bartender accepted it offline (not when it syncs).
        if (tx.createdOfflineAt() < t.issuedAt() - CLOCK_SKEW_SECONDS || tx.createdOfflineAt() > t.expiresAt() + CLOCK_SKEW_SECONDS) {
            return "QR token was not valid at createdOfflineAt";
        }
        return null;
    }

    /** Top-up = ledger transfer from the organizer treasury, so double entry holds. Idempotent per key. */
    public Wallet topUp(String walletId, double amount, String idempotencyKey, long now) {
        requireWallet(walletId);
        if (TREASURY_WALLET_ID.equals(walletId)) throw new IllegalArgumentException("Cannot top up the treasury wallet");
        double rounded = roundCents(amount);
        if (rounded <= 0 || rounded > 10_000) throw new IllegalArgumentException("amount must be between 0.01 and 10000.00");
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? "topup_" + UUID.randomUUID() : idempotencyKey.trim();

        Store.Settlement result = store.settle(new LedgerEntry(0, key, TREASURY_WALLET_ID, walletId, rounded, "TOPUP", "TOPUP", now, now));
        if (result == Store.Settlement.INSUFFICIENT_FUNDS) throw new IllegalStateException("Treasury has insufficient funds");
        if (result == Store.Settlement.UNKNOWN_WALLET) throw new NoSuchElementException("Unknown wallet: " + walletId);
        return requireWallet(walletId); // SETTLED or DUPLICATE (retry of the same top-up)
    }

    // --- Crowd telemetry (ISS-12) ---------------------------------------------

    public static String statusFor(double occupancyRatio, double bottleneckThreshold) {
        if (occupancyRatio >= bottleneckThreshold) return "BOTTLENECK";
        if (occupancyRatio >= ELEVATED_RATIO) return "ELEVATED";
        return "NORMAL";
    }

    /**
     * Applies headcounts (keyed by zoneId or H3 index), recomputes statuses, and recomputes the
     * active flash discounts: every BOTTLENECK zone points to the least-occupied NORMAL bar/food zone.
     * @return the active discounts after this update (empty once congestion clears).
     */
    // ponytail: synchronized = one telemetry writer per backend instance; move to DB row locks if we run replicas
    public synchronized List<FlashDiscount> updateZoneTelemetry(Map<String, Integer> newZoneCounts, long now) {
        if (newZoneCounts == null || newZoneCounts.isEmpty()) {
            return store.activeDiscounts();
        }
        Map<String, H3Zone> zones = new LinkedHashMap<>();
        store.zones().forEach(z -> zones.put(z.zoneId(), z));

        List<H3Zone> changed = new ArrayList<>();
        newZoneCounts.forEach((key, count) -> {
            if (count == null || count < 0) throw new IllegalArgumentException("Headcount for " + key + " must be >= 0");
            H3Zone z = zones.get(key);
            if (z == null) z = zones.values().stream().filter(c -> c.h3Index().equalsIgnoreCase(key)).findFirst().orElse(null);
            if (z == null) return; // unknown zone: ignored
            double ratio = (double) count / z.capacity();
            H3Zone updated = new H3Zone(z.zoneId(), z.h3Index(), z.name(), z.zoneType(), z.capacity(), count,
                    z.bottleneckThreshold(), statusFor(ratio, z.bottleneckThreshold()), ratio, now);
            zones.put(z.zoneId(), updated);
            changed.add(updated);
        });
        if (!changed.isEmpty()) store.saveZones(changed);

        Optional<H3Zone> relief = zones.values().stream()
                .filter(z -> ("BAR".equals(z.zoneType()) || "FOOD".equals(z.zoneType())) && "NORMAL".equals(z.status()))
                .min(Comparator.comparingDouble(H3Zone::occupancyRatio));

        List<FlashDiscount> discounts = relief.map(target -> zones.values().stream()
                .filter(z -> "BOTTLENECK".equals(z.status()))
                .map(congested -> new FlashDiscount(
                        "FD_" + congested.zoneId() + "_" + target.zoneId(),
                        congested.zoneId(), target.zoneId(), FLASH_DISCOUNT_PERCENT,
                        String.format(Locale.US, "Crowd alert at %s (%.0f%% full)! Head to %s for %d%% OFF!",
                                congested.name(), congested.occupancyRatio() * 100, target.name(), FLASH_DISCOUNT_PERCENT),
                        true, now))
                .toList()).orElse(List.of());

        store.replaceActiveDiscounts(discounts);
        return discounts;
    }

    /** ISS-24: maps GPS fixes to resolution-10 H3 cells and sets each matched zone's headcount. */
    public GpsIngestResult ingestGps(List<GpsPoint> points, long now) {
        if (points == null || points.isEmpty()) throw new IllegalArgumentException("points must not be empty");
        Map<String, String> zoneByCell = store.zones().stream()
                .collect(Collectors.toMap(H3Zone::h3Index, H3Zone::zoneId));
        H3Core h3 = h3();

        Map<String, Integer> counts = new TreeMap<>();
        int unmapped = 0;
        for (GpsPoint p : points) {
            if (p == null || !(p.lat() >= -90 && p.lat() <= 90 && p.lng() >= -180 && p.lng() <= 180)) {
                throw new IllegalArgumentException("Each point needs lat in [-90, 90] and lng in [-180, 180]");
            }
            String zoneId = zoneByCell.get(h3.latLngToCellAddress(p.lat(), p.lng(), H3_RESOLUTION));
            if (zoneId == null) unmapped++;
            else counts.merge(zoneId, 1, Integer::sum);
        }
        List<FlashDiscount> discounts = updateZoneTelemetry(counts, now);
        return new GpsIngestResult(points.size() - unmapped, unmapped, counts, discounts);
    }

    private synchronized H3Core h3() {
        if (h3 == null) {
            try {
                h3 = H3Core.newInstance();
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot load the H3 native library", e);
            }
        }
        return h3;
    }

    // --- Reads ----------------------------------------------------------------

    public List<Wallet> getWallets() {
        return store.wallets();
    }

    public List<H3Zone> getZones() {
        return store.zones();
    }

    public List<FlashDiscount> getActiveDiscounts() {
        return store.activeDiscounts();
    }

    public VenueState getState(int recentLedgerLimit) {
        List<H3Zone> zones = store.zones();
        return new VenueState(store.wallets(), store.recentLedger(recentLedgerLimit), zones,
                store.activeDiscounts(), zones.stream().mapToLong(H3Zone::currentCount).sum());
    }

    private Wallet requireWallet(String walletId) {
        if (walletId == null || walletId.isBlank()) throw new IllegalArgumentException("walletId is required");
        return store.wallet(walletId).orElseThrow(() -> new NoSuchElementException("Unknown wallet: " + walletId));
    }

    private static long cents(double amount) {
        return Math.round(amount * 100);
    }

    private static double roundCents(double amount) {
        return cents(amount) / 100.0;
    }
}
