package com.pulsevenue.store;

import com.pulsevenue.model.Models.*;

import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary. {@link JdbcStore} (PostgreSQL 16) when SPRING_DATASOURCE_URL is set,
 * otherwise {@link InMemoryStore} (unit tests, quick local runs).
 */
public interface Store {

    enum Settlement { SETTLED, DUPLICATE, INSUFFICIENT_FUNDS, UNKNOWN_WALLET }

    List<Wallet> wallets();

    Optional<Wallet> wallet(String walletId);

    /**
     * Atomically records the ledger entry and moves {@code entry.amount()} from the debit to the
     * credit wallet. Nothing changes unless the result is {@link Settlement#SETTLED}.
     * {@code entry.entryId()} is ignored; the store assigns it.
     */
    Settlement settle(LedgerEntry entry);

    /** Newest first. */
    List<LedgerEntry> recentLedger(int limit);

    List<H3Zone> zones();

    void saveZones(List<H3Zone> zones);

    List<FlashDiscount> activeDiscounts();

    /** Deactivates every active discount, then stores {@code discounts} as the active set. */
    void replaceActiveDiscounts(List<FlashDiscount> discounts);
}
