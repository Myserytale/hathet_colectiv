# Database Entity-Relationship Diagram & Constraints

**Assigned Role:** Database Engineer
**Related Issues:** `ISS-04`, `ISS-10`, `ISS-21` (consolidated in Phase 2 #49)
**SQL Files:** [`schema.sql`](schema.sql) · [`seed.sql`](seed.sql) · [`verify_db.sql`](verify_db.sql)

```bash
psql -v ON_ERROR_STOP=1 -f database/schema.sql
psql -v ON_ERROR_STOP=1 -f database/seed.sql
psql -v ON_ERROR_STOP=1 -f database/verify_db.sql   # constraint + reconciliation checks, rolled back
```

---

## 1. Entity-Relationship Diagram

```mermaid
erDiagram
    WALLETS ||--o{ LEDGER_ENTRIES : "debited by (debit_wallet_id)"
    WALLETS ||--o{ LEDGER_ENTRIES : "credited by (credit_wallet_id)"
    ZONES   ||--o{ FLASH_DISCOUNTS : "congested (congested_zone_id)"
    ZONES   ||--o{ FLASH_DISCOUNTS : "relief target (target_zone_id)"

    WALLETS {
        varchar_64     wallet_id        PK
        varchar_128    owner_name
        varchar_32     role             "ATTENDEE | BARTENDER_POS | ORGANIZER"
        numeric_12_2   balance          "CHECK >= 0.00"
        numeric_12_2   opening_balance  "CHECK >= 0.00"
        varchar_8      currency         "default RON"
        bigint         updated_at       "epoch seconds"
    }

    LEDGER_ENTRIES {
        bigserial      entry_id            PK
        varchar_128    idempotency_key     UK
        varchar_64     debit_wallet_id     FK
        varchar_64     credit_wallet_id    FK
        numeric_12_2   amount              "CHECK > 0.00"
        varchar_64     pos_terminal_id
        varchar_64     qr_nonce
        bigint         created_offline_at
        bigint         synced_at
    }

    ZONES {
        varchar_64     zone_id              PK
        varchar_32     h3_index             UK "H3 resolution-10 cell"
        varchar_128    name
        varchar_32     zone_type            "STAGE | BAR | FOOD | GATE"
        integer        capacity             "CHECK > 0"
        integer        current_count        "CHECK >= 0"
        numeric_4_2    bottleneck_threshold "default 0.85"
        varchar_32     status               "NORMAL | ELEVATED | BOTTLENECK"
        bigint         updated_at
    }

    FLASH_DISCOUNTS {
        varchar_128    discount_id        PK
        varchar_64     congested_zone_id  FK
        varchar_64     target_zone_id     FK
        integer        discount_percent   "CHECK 5..90"
        text           promo_message
        boolean        active
        bigint         created_at
    }
```

**Cardinalities:** a wallet appears in zero or more ledger entries on each side; every ledger entry has exactly one debit and one credit wallet, which must differ. A zone can be the congested side or the relief target of zero or more flash discounts.

---

## 2. Constraint Summary

| Table | Constraint | Purpose |
| :--- | :--- | :--- |
| `wallets` | `CHECK (balance >= 0.00)` | Overdraft prevention: a sync that would overspend fails at the DB. |
| `wallets` | `CHECK (role IN (...))` | Only the three personas exist. |
| `wallets` | `opening_balance` | Baseline for per-wallet reconciliation (`v_wallet_reconciliation`). |
| `ledger_entries` | `UNIQUE (idempotency_key)` | Offline batch retries settle exactly once. |
| `ledger_entries` | `CHECK (amount > 0.00)` | No zero or negative transfers. |
| `ledger_entries` | `chk_ledger_no_self_transfer` | `debit_wallet_id <> credit_wallet_id`. |
| `ledger_entries` | `FK → wallets` (both sides) | No money moves to/from unknown wallets. |
| `zones` | `UNIQUE (h3_index)` (`idx_zones_h3_index`) | One zone per H3 cell; telemetry resolves zones by cell. |
| `zones` | `CHECK (status IN ('NORMAL','ELEVATED','BOTTLENECK'))` | Same status tokens as backend and frontend. |
| `zones` | `CHECK (bottleneck_threshold > 0 AND <= 1)` | Threshold is a ratio. |
| `flash_discounts` | `CHECK (discount_percent BETWEEN 5 AND 90)` | Sane promo range. |
| `flash_discounts` | `chk_discount_distinct_zones` | A zone cannot relieve itself. |

**Zone status thresholds** (shared contract): `NORMAL` < 0.70 ≤ `ELEVATED` < `bottleneck_threshold` (0.85) ≤ `BOTTLENECK`.

**Top-ups keep double entry:** a top-up is a ledger transfer from the `w_organizer` treasury wallet, so the total of all balances never changes and `balance_drift` stays `0.00`.

---

## 3. Indexes

| Index | Columns | Serves |
| :--- | :--- | :--- |
| `idx_ledger_debit_created` | `(debit_wallet_id, synced_at DESC)` | Wallet spend history, newest first |
| `idx_ledger_credit_created` | `(credit_wallet_id, synced_at DESC)` | Bar revenue history, newest first |
| `idx_ledger_pos_synced` | `(pos_terminal_id, synced_at DESC)` | Per-POS batch audit |
| `idx_ledger_synced` | `(synced_at DESC, entry_id DESC)` | `recentLedger` feed in `GET /api/v1/state` |
| `idx_zones_h3_index` (unique) | `(h3_index)` | Telemetry lookup by H3 cell |
| `idx_zones_status` | `(status, zone_type)` | "Find NORMAL bars/food" for flash-discount targeting |
| `idx_discounts_active_target` | `(active, target_zone_id)` | Active promo lookup per zone (`v_zone_occupancy`) |

### Query plans (`EXPLAIN ANALYZE`, PostgreSQL 16, 200,000 synthetic ledger rows)

| Query | Plan | Execution |
| :--- | :--- | ---: |
| `... WHERE debit_wallet_id = 'w_attendee_01' ORDER BY synced_at DESC LIMIT 20` | Index Scan using `idx_ledger_debit_created` (no Sort node) | 0.037 ms |
| `... WHERE pos_terminal_id = 'POS_7' ORDER BY synced_at DESC LIMIT 50` | Index Scan using `idx_ledger_pos_synced` | 0.053 ms |
| `... ORDER BY synced_at DESC, entry_id DESC LIMIT 20` (recent ledger) | Index Scan using `idx_ledger_synced` | 0.043 ms |
| `... WHERE idempotency_key = ?` (dedup on sync) | Index Only Scan using the `UNIQUE` index | 0.034 ms |
| `SELECT * FROM v_ledger_reconciliation` | Parallel Seq Scans (it sums the whole ledger by design) | 70 ms |

The rows were generated inside a rolled-back transaction:

```sql
BEGIN;
INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id, qr_nonce, created_offline_at, synced_at)
SELECT 'bench_' || g, 'w_attendee_0' || (1 + g % 5), (ARRAY['w_bar_north','w_bar_south','w_bar_vip'])[1 + g % 3],
       1 + (g % 40), 'POS_' || (g % 25), 'n' || g, 1797000000 + g, 1797000000 + g
FROM generate_series(1, 200000) g;
ANALYZE ledger_entries;
EXPLAIN ANALYZE ...;
ROLLBACK;
```

> On the 6-row seeded `zones` table PostgreSQL correctly prefers a Seq Scan; the zone indexes only pay off at larger venue sizes.

---

## 4. Views

| View | Rows | Invariant |
| :--- | :--- | :--- |
| `v_wallet_reconciliation` | one per wallet: `opening_balance`, `total_credited`, `total_debited`, `expected_balance`, `actual_balance`, `drift` | `drift = 0.00` for every wallet |
| `v_ledger_reconciliation` | one summary row: `entry_count`, `total_debits`, `total_credits`, `net_drift`, `total_opening_balance`, `total_current_balance`, `balance_drift`, `wallets_out_of_balance` | `net_drift = 0.00`, `balance_drift = 0.00`, `wallets_out_of_balance = 0` |
| `v_zone_occupancy` | one per zone: `occupancy_ratio`, `status`, newest active discount targeting it (`active_discount_id`, `active_discount_percent`, `relieves_zone_id`) | — |

```sql
SELECT * FROM v_ledger_reconciliation;
SELECT * FROM v_wallet_reconciliation WHERE drift <> 0;   -- must return 0 rows
SELECT * FROM v_zone_occupancy ORDER BY occupancy_ratio DESC;
```

---

## 5. Seed Data (`seed.sql`)

| Wallet | Role | Balance (RON) |
| :--- | :--- | ---: |
| `w_attendee_01` … `w_attendee_05` | ATTENDEE | 180 / 250 / 120 / 300 / 95 |
| `w_bar_north`, `w_bar_south`, `w_bar_vip` | BARTENDER_POS | 5000 / 3200 / 7500 |
| `w_organizer` | ORGANIZER (top-up treasury) | 1,000,000 |

| Zone | H3 cell (res 10) | Type | Capacity | Count | Status |
| :--- | :--- | :--- | ---: | ---: | :--- |
| `Z_STAGE_MAIN` | `8a2a1072b59ffff` | STAGE | 45000 | 28500 | NORMAL (63.3%) |
| `Z_BAR_NORTH` | `8a2a1072b51ffff` | BAR | 15000 | 11800 | ELEVATED (78.7%) |
| `Z_BAR_SOUTH` | `8a2a1072b12ffff` | BAR | 18000 | 4400 | NORMAL (24.4%) |
| `Z_BAR_VIP` | `8a2a1072b5a7fff` | BAR | 3000 | 1500 | NORMAL (50.0%) |
| `Z_FOOD_COURT` | `8a2a1072b5affff` | FOOD | 10000 | 3500 | NORMAL (35.0%) |
| `Z_GATE_MAIN` | `8a2a1072b5b7fff` | GATE | 12000 | 2600 | NORMAL (21.7%) |
