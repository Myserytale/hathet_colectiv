package com.pulsevenue.simulator;

import com.pulsevenue.model.Models.*;
import com.pulsevenue.service.PulseVenueService;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicInteger;

public class CrowdSimulator {

    /** Share of agents sent to the surge zone. */
    private static final double SURGE_SHARE = 0.65;
    /** Max share of a congested zone's crowd that follows an active flash discount to its target zone. */
    private static final double REDIRECT_SHARE = 0.15;
    private static final int POS_BATCH_SIZE = 50;
    /**
     * Synthetic spenders. w_attendee_01 is left out so the live demo wallet is not drained by waves.
     */
    private static final List<String> SIM_ATTENDEES = List.of("w_attendee_02", "w_attendee_03", "w_attendee_04", "w_attendee_05");
    private static final List<String> SIM_BARS = List.of("w_bar_north", "w_bar_south", "w_bar_vip");

    private final PulseVenueService service;
    private final AtomicInteger tickCounter = new AtomicInteger(0);

    public CrowdSimulator(PulseVenueService service) {
        this.service = service;
    }

    public record SimulationTickReport(
            int tickNumber,
            int totalAgentsSimulated,
            long elapsedMillis,
            List<String> bottlenecksTriggered,
            int activeDiscountsCount,
            int sampleBatchTransactionsSynced
    ) {}

    /**
     * ISS-19: one crowd wave. Agents pick zones concurrently on virtual threads, active flash
     * discounts pull part of each congested crowd to the promoted zone, telemetry is applied,
     * then a batch of signed offline POS payments is synced.
     */
    public SimulationTickReport runTick(int totalAgents, String surgeZoneId) {
        long startTime = System.currentTimeMillis();
        int currentTick = tickCounter.incrementAndGet();
        long now = Instant.now().getEpochSecond();

        List<H3Zone> zones = service.getZones();
        if (zones.isEmpty()) {
            return new SimulationTickReport(currentTick, totalAgents, 0L, List.of(), 0, 0);
        }

        Map<String, Integer> zoneCounts = distributeAgents(zones, totalAgents, surgeZoneId);
        applyDiscountRedirection(zones, zoneCounts, service.getActiveDiscounts());
        List<FlashDiscount> activeDiscounts = service.updateZoneTelemetry(zoneCounts, now);

        List<String> bottlenecksTriggered = service.getZones().stream()
                .filter(z -> "BOTTLENECK".equals(z.status()))
                .map(z -> String.format(Locale.US, "%s [%s] (Occupancy: %.1f%%)", z.name(), z.zoneId(), z.occupancyRatio() * 100))
                .toList();

        int synced = simulateOfflineTransactionBatch(now);

        return new SimulationTickReport(currentTick, totalAgents, System.currentTimeMillis() - startTime,
                bottlenecksTriggered, activeDiscounts.size(), synced);
    }

    /**
     * One virtual thread per agent; each picks a zone weighted by capacity, or the surge zone
     * with probability {@link #SURGE_SHARE}.
     */
    private Map<String, Integer> distributeAgents(List<H3Zone> zones, int totalAgents, String surgeZoneId) {
        int surgeIndex = -1;
        for (int i = 0; i < zones.size(); i++) {
            H3Zone z = zones.get(i);
            if (surgeZoneId != null && (z.zoneId().equalsIgnoreCase(surgeZoneId) || z.h3Index().equalsIgnoreCase(surgeZoneId))) {
                surgeIndex = i;
            }
        }
        // Cumulative capacity weights over the non-surge zones.
        double[] cumulative = new double[zones.size()];
        double total = 0;
        for (int i = 0; i < zones.size(); i++) {
            total += i == surgeIndex ? 0 : zones.get(i).capacity();
            cumulative[i] = total;
        }
        double totalWeight = total;
        int surge = surgeIndex;

        AtomicIntegerArray counts = new AtomicIntegerArray(zones.size());
        try (ExecutorService agents = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int a = 0; a < totalAgents; a++) {
                agents.submit(() -> {
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    if (surge >= 0 && (totalWeight == 0 || rnd.nextDouble() < SURGE_SHARE)) {
                        counts.incrementAndGet(surge);
                        return;
                    }
                    double pick = rnd.nextDouble(totalWeight);
                    int i = 0;
                    while (cumulative[i] <= pick) i++;
                    counts.incrementAndGet(i);
                });
            }
        } // close() waits for every agent

        Map<String, Integer> result = new LinkedHashMap<>();
        for (int i = 0; i < zones.size(); i++) result.put(zones.get(i).zoneId(), counts.get(i));
        return result;
    }

    /** Moves part of each congested crowd to the promoted zone, without pushing that zone past ELEVATED. */
    private static void applyDiscountRedirection(List<H3Zone> zones, Map<String, Integer> counts, List<FlashDiscount> discounts) {
        Map<String, Integer> capacity = new HashMap<>();
        zones.forEach(z -> capacity.put(z.zoneId(), z.capacity()));
        for (FlashDiscount d : discounts) {
            Integer from = counts.get(d.congestedZoneId());
            Integer to = counts.get(d.targetZoneId());
            if (from == null || to == null) continue;
            int headroom = (int) (capacity.get(d.targetZoneId()) * PulseVenueService.ELEVATED_RATIO) - to;
            int moved = Math.max(0, Math.min((int) (from * REDIRECT_SHARE), headroom));
            counts.put(d.congestedZoneId(), from - moved);
            counts.put(d.targetZoneId(), to + moved);
        }
    }

    /** Synthetic offline payments: QR generation, offline verification, then one batch sync. */
    private int simulateOfflineTransactionBatch(long now) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        List<OfflineTransaction> transactions = new ArrayList<>();
        for (int i = 0; i < POS_BATCH_SIZE; i++) {
            String walletId = SIM_ATTENDEES.get(i % SIM_ATTENDEES.size());
            QrToken token = service.generateQrToken(walletId, 300, now);
            double amount = Math.round((1.0 + rnd.nextDouble(4.0)) * 100) / 100.0; // 1.00 - 5.00 RON
            if (service.verifyQrTokenOffline(token, amount, 0.0, now).valid()) {
                transactions.add(new OfflineTransaction("tx_sim_" + UUID.randomUUID(), walletId,
                        SIM_BARS.get(i % SIM_BARS.size()), amount, token, now));
            }
        }
        return service.syncOfflineBatch("POS_SIMULATOR_01", transactions, now).syncedCount();
    }
}
