package com.pulsevenue.store;

import com.pulsevenue.model.Models.*;

import java.util.*;

/** Thread-safe in-memory store seeded with the same data as database/seed.sql (keep them in sync). */
public final class InMemoryStore implements Store {

    private static final long SEED_TIME = 1762250000L;

    private final Map<String, Wallet> wallets = new LinkedHashMap<>();
    private final Map<String, H3Zone> zones = new LinkedHashMap<>();
    private final List<LedgerEntry> ledger = new ArrayList<>();
    private final Set<String> idempotencyKeys = new HashSet<>();
    private List<FlashDiscount> activeDiscounts = List.of();

    public InMemoryStore() {
        wallet("w_attendee_01", "Alex Popescu (Attendee)", "ATTENDEE", 180.00);
        wallet("w_attendee_02", "Maria Ionescu (Attendee)", "ATTENDEE", 250.00);
        wallet("w_attendee_03", "Andrei Dumitru (Attendee)", "ATTENDEE", 120.00);
        wallet("w_attendee_04", "Elena Stan (Attendee)", "ATTENDEE", 300.00);
        wallet("w_attendee_05", "Mihai Georgescu (Attendee)", "ATTENDEE", 95.00);
        wallet("w_bar_north", "North Arena Bar POS", "BARTENDER_POS", 5000.00);
        wallet("w_bar_south", "South Chill Bar POS", "BARTENDER_POS", 3200.00);
        wallet("w_bar_vip", "VIP Lounge Bar POS", "BARTENDER_POS", 7500.00);
        wallet("w_organizer", "PulseVenue Organizer Treasury", "ORGANIZER", 1_000_000.00);

        zone("Z_STAGE_MAIN", "8a2a1072b59ffff", "Main Stage Arena", "STAGE", 45000, 28500, "NORMAL");
        zone("Z_BAR_NORTH", "8a2a1072b51ffff", "North Main Bar", "BAR", 15000, 11800, "ELEVATED");
        zone("Z_BAR_SOUTH", "8a2a1072b12ffff", "South Chill Bar", "BAR", 18000, 4400, "NORMAL");
        zone("Z_BAR_VIP", "8a2a1072b5a7fff", "VIP Lounge Bar", "BAR", 3000, 1500, "NORMAL");
        zone("Z_FOOD_COURT", "8a2a1072b5affff", "Food Court", "FOOD", 10000, 3500, "NORMAL");
        zone("Z_GATE_MAIN", "8a2a1072b5b7fff", "Main Entrance Gate", "GATE", 12000, 2600, "NORMAL");
    }

    private void wallet(String id, String owner, String role, double balance) {
        wallets.put(id, new Wallet(id, owner, role, balance, "RON", SEED_TIME));
    }

    private void zone(String id, String h3, String name, String type, int capacity, int count, String status) {
        zones.put(id, new H3Zone(id, h3, name, type, capacity, count, 0.85, status, (double) count / capacity, SEED_TIME));
    }

    @Override
    public synchronized List<Wallet> wallets() {
        return List.copyOf(wallets.values());
    }

    @Override
    public synchronized Optional<Wallet> wallet(String walletId) {
        return Optional.ofNullable(wallets.get(walletId));
    }

    @Override
    public synchronized Settlement settle(LedgerEntry e) {
        if (idempotencyKeys.contains(e.idempotencyKey())) return Settlement.DUPLICATE;
        Wallet debit = wallets.get(e.debitWalletId());
        Wallet credit = wallets.get(e.creditWalletId());
        if (debit == null || credit == null) return Settlement.UNKNOWN_WALLET;
        // Integer cents so repeated double arithmetic never drifts.
        long amountCents = Math.round(e.amount() * 100);
        long debitCents = Math.round(debit.balance() * 100);
        if (debitCents < amountCents) return Settlement.INSUFFICIENT_FUNDS;

        idempotencyKeys.add(e.idempotencyKey());
        ledger.add(new LedgerEntry(ledger.size() + 1, e.idempotencyKey(), e.debitWalletId(), e.creditWalletId(),
                e.amount(), e.posTerminalId(), e.qrNonce(), e.createdOfflineAt(), e.syncedAt()));
        wallets.put(debit.walletId(), withBalance(debit, debitCents - amountCents, e.syncedAt()));
        wallets.put(credit.walletId(), withBalance(credit, Math.round(credit.balance() * 100) + amountCents, e.syncedAt()));
        return Settlement.SETTLED;
    }

    private static Wallet withBalance(Wallet w, long cents, long at) {
        return new Wallet(w.walletId(), w.ownerName(), w.role(), cents / 100.0, w.currency(), at);
    }

    @Override
    public synchronized List<LedgerEntry> recentLedger(int limit) {
        List<LedgerEntry> recent = new ArrayList<>(ledger.subList(Math.max(0, ledger.size() - limit), ledger.size()));
        Collections.reverse(recent);
        return recent;
    }

    @Override
    public synchronized List<H3Zone> zones() {
        return List.copyOf(zones.values());
    }

    @Override
    public synchronized void saveZones(List<H3Zone> updated) {
        updated.forEach(z -> zones.put(z.zoneId(), z));
    }

    @Override
    public synchronized List<FlashDiscount> activeDiscounts() {
        return activeDiscounts;
    }

    @Override
    public synchronized void replaceActiveDiscounts(List<FlashDiscount> discounts) {
        activeDiscounts = List.copyOf(discounts);
    }
}
