-- PulseVenue PostgreSQL 16 Schema (ISS-04, ISS-21 / Phase 2 #49)
-- Idempotent: safe to re-run (CREATE ... IF NOT EXISTS, CREATE OR REPLACE VIEW).
-- Money is NUMERIC(12,2); timestamps are epoch seconds (BIGINT), matching the Java backend.

CREATE TABLE IF NOT EXISTS wallets (
    wallet_id       VARCHAR(64)    PRIMARY KEY,
    owner_name      VARCHAR(128)   NOT NULL,
    role            VARCHAR(32)    NOT NULL CHECK (role IN ('ATTENDEE', 'BARTENDER_POS', 'ORGANIZER')),
    balance         NUMERIC(12, 2) NOT NULL DEFAULT 0.00 CHECK (balance >= 0.00),
    -- Balance at seed/creation time; v_wallet_reconciliation checks
    -- balance = opening_balance + credits - debits for every wallet.
    opening_balance NUMERIC(12, 2) NOT NULL DEFAULT 0.00 CHECK (opening_balance >= 0.00),
    currency        VARCHAR(8)     NOT NULL DEFAULT 'RON',
    updated_at      BIGINT         NOT NULL
);

-- Double-entry ledger: every row moves `amount` from debit_wallet_id to credit_wallet_id.
CREATE TABLE IF NOT EXISTS ledger_entries (
    entry_id           BIGSERIAL      PRIMARY KEY,
    idempotency_key    VARCHAR(128)   NOT NULL UNIQUE,
    debit_wallet_id    VARCHAR(64)    NOT NULL REFERENCES wallets(wallet_id),
    credit_wallet_id   VARCHAR(64)    NOT NULL REFERENCES wallets(wallet_id),
    amount             NUMERIC(12, 2) NOT NULL CHECK (amount > 0.00),
    pos_terminal_id    VARCHAR(64)    NOT NULL,
    qr_nonce           VARCHAR(64)    NOT NULL,
    created_offline_at BIGINT         NOT NULL,
    synced_at          BIGINT         NOT NULL,
    CONSTRAINT chk_ledger_no_self_transfer CHECK (debit_wallet_id <> credit_wallet_id)
);

-- Status thresholds (shared with backend & frontend):
--   NORMAL < 0.70 <= ELEVATED < bottleneck_threshold (0.85) <= BOTTLENECK
CREATE TABLE IF NOT EXISTS zones (
    zone_id              VARCHAR(64)   PRIMARY KEY,
    h3_index             VARCHAR(32)   NOT NULL,
    name                 VARCHAR(128)  NOT NULL,
    zone_type            VARCHAR(32)   NOT NULL CHECK (zone_type IN ('STAGE', 'BAR', 'FOOD', 'GATE')),
    capacity             INTEGER       NOT NULL CHECK (capacity > 0),
    current_count        INTEGER       NOT NULL DEFAULT 0 CHECK (current_count >= 0),
    bottleneck_threshold NUMERIC(4, 2) NOT NULL DEFAULT 0.85 CHECK (bottleneck_threshold > 0.00 AND bottleneck_threshold <= 1.00),
    status               VARCHAR(32)   NOT NULL DEFAULT 'NORMAL' CHECK (status IN ('NORMAL', 'ELEVATED', 'BOTTLENECK')),
    updated_at           BIGINT        NOT NULL
);

CREATE TABLE IF NOT EXISTS flash_discounts (
    discount_id       VARCHAR(128) PRIMARY KEY,
    congested_zone_id VARCHAR(64)  NOT NULL REFERENCES zones(zone_id),
    target_zone_id    VARCHAR(64)  NOT NULL REFERENCES zones(zone_id),
    discount_percent  INTEGER      NOT NULL CHECK (discount_percent BETWEEN 5 AND 90),
    promo_message     TEXT         NOT NULL,
    active            BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at        BIGINT       NOT NULL,
    CONSTRAINT chk_discount_distinct_zones CHECK (congested_zone_id <> target_zone_id)
);

-- ---------------------------------------------------------------------------
-- Indexes (ISS-21)
-- ---------------------------------------------------------------------------
-- Wallet history lookups (newest first) and per-POS batch audits.
CREATE INDEX IF NOT EXISTS idx_ledger_debit_created  ON ledger_entries (debit_wallet_id, synced_at DESC);
CREATE INDEX IF NOT EXISTS idx_ledger_credit_created ON ledger_entries (credit_wallet_id, synced_at DESC);
CREATE INDEX IF NOT EXISTS idx_ledger_pos_synced     ON ledger_entries (pos_terminal_id, synced_at DESC);
-- Recent-ledger feed for GET /api/v1/state.
CREATE INDEX IF NOT EXISTS idx_ledger_synced         ON ledger_entries (synced_at DESC, entry_id DESC);
-- Telemetry resolves zones by H3 cell; one zone per cell (doubles as the UNIQUE constraint).
CREATE UNIQUE INDEX IF NOT EXISTS idx_zones_h3_index ON zones (h3_index);
CREATE INDEX IF NOT EXISTS idx_zones_status          ON zones (status, zone_type);
CREATE INDEX IF NOT EXISTS idx_discounts_active_target ON flash_discounts (active, target_zone_id);

-- ---------------------------------------------------------------------------
-- Reconciliation views (ISS-21)
-- ---------------------------------------------------------------------------
-- Per wallet: expected balance from the ledger vs the stored balance (drift must be 0.00).
CREATE OR REPLACE VIEW v_wallet_reconciliation AS
SELECT w.wallet_id,
       w.role,
       w.opening_balance,
       COALESCE(c.total, 0.00)                                              AS total_credited,
       COALESCE(d.total, 0.00)                                              AS total_debited,
       w.opening_balance + COALESCE(c.total, 0.00) - COALESCE(d.total, 0.00) AS expected_balance,
       w.balance                                                            AS actual_balance,
       w.balance - (w.opening_balance + COALESCE(c.total, 0.00) - COALESCE(d.total, 0.00)) AS drift
FROM wallets w
LEFT JOIN (SELECT credit_wallet_id AS wallet_id, SUM(amount) AS total
           FROM ledger_entries GROUP BY credit_wallet_id) c ON c.wallet_id = w.wallet_id
LEFT JOIN (SELECT debit_wallet_id AS wallet_id, SUM(amount) AS total
           FROM ledger_entries GROUP BY debit_wallet_id) d ON d.wallet_id = w.wallet_id;

-- Single-row system summary. Invariants: net_drift = 0.00, balance_drift = 0.00, wallets_out_of_balance = 0.
CREATE OR REPLACE VIEW v_ledger_reconciliation AS
SELECT l.entry_count,
       l.total_amount                                   AS total_debits,
       l.total_amount                                   AS total_credits,
       -- Every entry debits and credits the same amount, so this is 0.00 by construction.
       0.00::NUMERIC(12, 2)                             AS net_drift,
       SUM(r.opening_balance)                           AS total_opening_balance,
       SUM(r.actual_balance)                            AS total_current_balance,
       -- Money is only moved, never created: current total must equal opening total.
       SUM(r.actual_balance) - SUM(r.opening_balance)   AS balance_drift,
       COUNT(*) FILTER (WHERE r.drift <> 0.00)          AS wallets_out_of_balance
FROM v_wallet_reconciliation r
CROSS JOIN (SELECT COUNT(*) AS entry_count, COALESCE(SUM(amount), 0.00) AS total_amount
            FROM ledger_entries) l
GROUP BY l.entry_count, l.total_amount;

-- Live occupancy per zone plus the newest active flash discount pointing crowds to it.
CREATE OR REPLACE VIEW v_zone_occupancy AS
SELECT z.zone_id,
       z.name,
       z.zone_type,
       z.h3_index,
       z.current_count,
       z.capacity,
       ROUND(z.current_count::NUMERIC / z.capacity, 4) AS occupancy_ratio,
       z.bottleneck_threshold,
       z.status,
       fd.discount_id       AS active_discount_id,
       fd.discount_percent  AS active_discount_percent,
       fd.congested_zone_id AS relieves_zone_id
FROM zones z
LEFT JOIN LATERAL (
    SELECT f.discount_id, f.discount_percent, f.congested_zone_id
    FROM flash_discounts f
    WHERE f.active AND f.target_zone_id = z.zone_id
    ORDER BY f.created_at DESC
    LIMIT 1
) fd ON TRUE;
