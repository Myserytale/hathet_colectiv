package com.pulsevenue.store;

import com.pulsevenue.model.Models.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL 16 store over database/schema.sql. DB failures surface as plain RuntimeException (HTTP 500);
 * IllegalStateException is reserved for business conflicts (HTTP 409).
 * The DB enforces the money invariants
 * (UNIQUE idempotency_key, CHECK balance >= 0, FKs); this class only maps their outcomes.
 */
public final class JdbcStore implements Store {

    private static final String FK_VIOLATION = "23503";

    private final String url;
    private final String user;
    private final String password;

    public JdbcStore(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
        try (Connection c = connect()) {
            c.isValid(5); // fail fast at startup if the DB is unreachable
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot connect to PostgreSQL at " + url, e);
        }
    }

    // ponytail: connection per call, add a pool (HikariCP) if request volume makes connects show up in latency
    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    private static BigDecimal money(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);
    }

    // --- Wallets & ledger ---------------------------------------------------

    private static final String WALLET_COLUMNS = "SELECT wallet_id, owner_name, role, balance, currency, updated_at FROM wallets";

    private static Wallet wallet(ResultSet rs) throws SQLException {
        return new Wallet(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getBigDecimal(4).doubleValue(), rs.getString(5), rs.getLong(6));
    }

    @Override
    public List<Wallet> wallets() {
        return query(WALLET_COLUMNS + " ORDER BY wallet_id", ps -> {}, JdbcStore::wallet);
    }

    @Override
    public Optional<Wallet> wallet(String walletId) {
        return query(WALLET_COLUMNS + " WHERE wallet_id = ?", ps -> ps.setString(1, walletId), JdbcStore::wallet)
                .stream().findFirst();
    }

    @Override
    public Settlement settle(LedgerEntry e) {
        BigDecimal amount = money(e.amount());
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try {
                Settlement result = settleInTransaction(c, e, amount);
                if (result == Settlement.SETTLED) c.commit(); else c.rollback();
                return result;
            } catch (SQLException ex) {
                c.rollback();
                if (FK_VIOLATION.equals(ex.getSQLState())) return Settlement.UNKNOWN_WALLET;
                throw ex;
            }
        } catch (SQLException ex) {
            throw new RuntimeException("Ledger settlement failed: " + ex.getMessage(), ex);
        }
    }

    private static Settlement settleInTransaction(Connection c, LedgerEntry e, BigDecimal amount) throws SQLException {
        try (PreparedStatement insert = c.prepareStatement("""
                INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount,
                                            pos_terminal_id, qr_nonce, created_offline_at, synced_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING""")) {
            insert.setString(1, e.idempotencyKey());
            insert.setString(2, e.debitWalletId());
            insert.setString(3, e.creditWalletId());
            insert.setBigDecimal(4, amount);
            insert.setString(5, e.posTerminalId());
            insert.setString(6, e.qrNonce());
            insert.setLong(7, e.createdOfflineAt());
            insert.setLong(8, e.syncedAt());
            if (insert.executeUpdate() == 0) return Settlement.DUPLICATE;
        }
        // Both wallets exist (FK passed). The guarded UPDATE avoids a CHECK violation for the common case.
        try (PreparedStatement debit = c.prepareStatement(
                "UPDATE wallets SET balance = balance - ?, updated_at = ? WHERE wallet_id = ? AND balance >= ?")) {
            debit.setBigDecimal(1, amount);
            debit.setLong(2, e.syncedAt());
            debit.setString(3, e.debitWalletId());
            debit.setBigDecimal(4, amount);
            if (debit.executeUpdate() == 0) return Settlement.INSUFFICIENT_FUNDS;
        }
        try (PreparedStatement credit = c.prepareStatement(
                "UPDATE wallets SET balance = balance + ?, updated_at = ? WHERE wallet_id = ?")) {
            credit.setBigDecimal(1, amount);
            credit.setLong(2, e.syncedAt());
            credit.setString(3, e.creditWalletId());
            credit.executeUpdate();
        }
        return Settlement.SETTLED;
    }

    @Override
    public List<LedgerEntry> recentLedger(int limit) {
        return query("""
                SELECT entry_id, idempotency_key, debit_wallet_id, credit_wallet_id, amount,
                       pos_terminal_id, qr_nonce, created_offline_at, synced_at
                FROM ledger_entries ORDER BY synced_at DESC, entry_id DESC LIMIT ?""",
                ps -> ps.setInt(1, limit),
                rs -> new LedgerEntry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5).doubleValue(), rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9)));
    }

    // --- Zones & discounts --------------------------------------------------

    @Override
    public List<H3Zone> zones() {
        return query("""
                SELECT zone_id, h3_index, name, zone_type, capacity, current_count,
                       bottleneck_threshold, status, updated_at
                FROM zones ORDER BY zone_id""",
                ps -> {},
                rs -> new H3Zone(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getInt(5), rs.getInt(6), rs.getBigDecimal(7).doubleValue(), rs.getString(8),
                        (double) rs.getInt(6) / rs.getInt(5), rs.getLong(9)));
    }

    @Override
    public void saveZones(List<H3Zone> zones) {
        transaction(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE zones SET current_count = ?, status = ?, updated_at = ? WHERE zone_id = ?")) {
                for (H3Zone z : zones) {
                    ps.setInt(1, z.currentCount());
                    ps.setString(2, z.status());
                    ps.setLong(3, z.updatedAt());
                    ps.setString(4, z.zoneId());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        });
    }

    @Override
    public List<FlashDiscount> activeDiscounts() {
        return query("""
                SELECT discount_id, congested_zone_id, target_zone_id, discount_percent, promo_message, active, created_at
                FROM flash_discounts WHERE active ORDER BY created_at DESC, discount_id""",
                ps -> {},
                rs -> new FlashDiscount(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getString(5), rs.getBoolean(6), rs.getLong(7)));
    }

    @Override
    public void replaceActiveDiscounts(List<FlashDiscount> discounts) {
        transaction(c -> {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE flash_discounts SET active = FALSE WHERE active");
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO flash_discounts (discount_id, congested_zone_id, target_zone_id, discount_percent,
                                                 promo_message, active, created_at)
                    VALUES (?, ?, ?, ?, ?, TRUE, ?)
                    ON CONFLICT (discount_id) DO UPDATE SET active = TRUE,
                        discount_percent = EXCLUDED.discount_percent,
                        promo_message = EXCLUDED.promo_message,
                        created_at = EXCLUDED.created_at""")) {
                for (FlashDiscount d : discounts) {
                    ps.setString(1, d.discountId());
                    ps.setString(2, d.congestedZoneId());
                    ps.setString(3, d.targetZoneId());
                    ps.setInt(4, d.discountPercent());
                    ps.setString(5, d.promoMessage());
                    ps.setLong(6, d.createdAt());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        });
    }

    // --- JDBC plumbing ------------------------------------------------------

    private interface Binder { void bind(PreparedStatement ps) throws SQLException; }
    private interface RowMapper<T> { T map(ResultSet rs) throws SQLException; }
    private interface Work { void run(Connection c) throws SQLException; }

    private <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            binder.bind(ps);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> rows = new ArrayList<>();
                while (rs.next()) rows.add(mapper.map(rs));
                return rows;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Query failed: " + e.getMessage(), e);
        }
    }

    private void transaction(Work work) {
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try {
                work.run(c);
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Transaction failed: " + e.getMessage(), e);
        }
    }
}
