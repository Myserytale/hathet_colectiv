-- PulseVenue database invariant checks (Phase 2 #49).
-- Run after schema.sql + seed.sql:  psql -v ON_ERROR_STOP=1 -f database/verify_db.sql
-- Any failed check raises an exception (non-zero exit). Everything runs inside a
-- transaction that is rolled back, so the database is left untouched.

BEGIN;
\o /dev/null

-- Raises unless `stmt` fails with SQLSTATE `expected`.
CREATE FUNCTION pg_temp.expect_error(label TEXT, stmt TEXT, expected TEXT) RETURNS VOID AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
    EXCEPTION WHEN OTHERS THEN
        IF SQLSTATE = expected THEN
            RAISE NOTICE 'PASS  %', label;
            RETURN;
        END IF;
        RAISE EXCEPTION 'FAIL  % (expected SQLSTATE %, got % : %)', label, expected, SQLSTATE, SQLERRM;
    END;
    RAISE EXCEPTION 'FAIL  % (statement was accepted)', label;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION pg_temp.expect(label TEXT, ok BOOLEAN) RETURNS VOID AS $$
BEGIN
    IF ok IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'PASS  %', label;
END;
$$ LANGUAGE plpgsql;

-- 1. Seed data matches backend/frontend contracts --------------------------
SELECT pg_temp.expect('seed: 5 attendee, 3 bar POS, 1 organizer wallet',
    (SELECT COUNT(*) FILTER (WHERE role = 'ATTENDEE') = 5
        AND COUNT(*) FILTER (WHERE role = 'BARTENDER_POS') = 3
        AND COUNT(*) FILTER (WHERE role = 'ORGANIZER') = 1 FROM wallets));
SELECT pg_temp.expect('seed: core zones present',
    (SELECT COUNT(*) = 3 FROM zones WHERE zone_id IN ('Z_STAGE_MAIN', 'Z_BAR_NORTH', 'Z_BAR_SOUTH')));
SELECT pg_temp.expect('seed: zone status matches occupancy thresholds',
    NOT EXISTS (SELECT 1 FROM v_zone_occupancy
                WHERE status <> CASE WHEN occupancy_ratio >= bottleneck_threshold THEN 'BOTTLENECK'
                                     WHEN occupancy_ratio >= 0.70 THEN 'ELEVATED'
                                     ELSE 'NORMAL' END));

-- 2. Constraints ------------------------------------------------------------
INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
VALUES ('verify_tx_001', 'w_attendee_01', 'w_bar_north', 25.00, 'POS_VERIFY', 'n0nce001', 1762250100, 1762250200);
UPDATE wallets SET balance = balance - 25.00 WHERE wallet_id = 'w_attendee_01';
UPDATE wallets SET balance = balance + 25.00 WHERE wallet_id = 'w_bar_north';

SELECT pg_temp.expect_error('duplicate idempotency_key rejected',
    $q$INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
       VALUES ('verify_tx_001', 'w_attendee_01', 'w_bar_north', 5.00, 'POS_VERIFY', 'n0nce002', 1762250100, 1762250200)$q$,
    '23505');
SELECT pg_temp.expect_error('negative wallet balance rejected',
    $q$UPDATE wallets SET balance = balance - 1000000.00 WHERE wallet_id = 'w_attendee_01'$q$,
    '23514');
SELECT pg_temp.expect_error('self-transfer rejected',
    $q$INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
       VALUES ('verify_tx_self', 'w_bar_north', 'w_bar_north', 5.00, 'POS_VERIFY', 'n0nce003', 1762250100, 1762250200)$q$,
    '23514');
SELECT pg_temp.expect_error('zero amount rejected',
    $q$INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
       VALUES ('verify_tx_zero', 'w_attendee_01', 'w_bar_north', 0.00, 'POS_VERIFY', 'n0nce004', 1762250100, 1762250200)$q$,
    '23514');
SELECT pg_temp.expect_error('unknown wallet rejected (FK)',
    $q$INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
       VALUES ('verify_tx_fk', 'w_ghost', 'w_bar_north', 5.00, 'POS_VERIFY', 'n0nce005', 1762250100, 1762250200)$q$,
    '23503');
SELECT pg_temp.expect_error('invalid zone status rejected',
    $q$UPDATE zones SET status = 'CONGESTED' WHERE zone_id = 'Z_BAR_NORTH'$q$,
    '23514');
SELECT pg_temp.expect_error('duplicate h3_index rejected',
    $q$INSERT INTO zones (zone_id, h3_index, name, zone_type, capacity, updated_at)
       VALUES ('Z_DUP', '8a2a1072b59ffff', 'Duplicate Cell', 'GATE', 100, 1762250000)$q$,
    '23505');

-- 3. Reconciliation views ---------------------------------------------------
SELECT pg_temp.expect('v_ledger_reconciliation: 0 drift after a balanced transfer',
    (SELECT entry_count >= 1 AND net_drift = 0.00 AND balance_drift = 0.00 AND wallets_out_of_balance = 0
     FROM v_ledger_reconciliation));

-- The view must actually catch drift: a balance change without a ledger entry.
UPDATE wallets SET balance = balance + 1.00 WHERE wallet_id = 'w_bar_south';
SELECT pg_temp.expect('v_ledger_reconciliation detects an unbalanced wallet',
    (SELECT balance_drift = 1.00 AND wallets_out_of_balance = 1 FROM v_ledger_reconciliation));
UPDATE wallets SET balance = balance - 1.00 WHERE wallet_id = 'w_bar_south';

INSERT INTO flash_discounts (discount_id, congested_zone_id, target_zone_id, discount_percent, promo_message, active, created_at)
VALUES ('FD_VERIFY', 'Z_BAR_NORTH', 'Z_BAR_SOUTH', 20, 'verify', TRUE, 1762250300);
SELECT pg_temp.expect('v_zone_occupancy exposes the active discount on its target zone',
    (SELECT active_discount_id = 'FD_VERIFY' AND relieves_zone_id = 'Z_BAR_NORTH'
     FROM v_zone_occupancy WHERE zone_id = 'Z_BAR_SOUTH'));

ROLLBACK;
\o

-- Summary of the real (untouched) data.
SELECT * FROM v_ledger_reconciliation;
SELECT zone_id, status, occupancy_ratio, active_discount_id FROM v_zone_occupancy ORDER BY zone_id;
