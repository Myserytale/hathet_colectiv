# Final QA Test Plan, Verification Matrix & Release Sign-Off Report — PulseVenue (`v1.0.0`)

**Assigned Role:** QA / Tester  
**Covered Issues:** `ISS-08` (Sprint 1) · `ISS-17` (Sprint 2) · `ISS-25` (Sprint 4) · **`#50` (Phase 2 Consolidated QA & E2E Delivery)**  
**Backend Runner:** `backend/src/test/java/com/pulsevenue/PulseVenueTest.java` (`28` automated tests)  
**Frontend Runner:** `frontend/src/__tests__/*.test.{js,jsx}` (`14` Vitest + React Testing Library tests)  
**Database & Full-Stack E2E:** `database/verify_db.sql` (`13` SQL invariant checks) · `scripts/e2e_test.sh` (`E2E-01`) · `scripts/demo.sh smoke`

---

## 1. Executive Summary & Multi-Layer Test Strategy

PulseVenue operates as an **offline-first festival cashless commerce and Uber H3 spatial crowd-management platform** designed for 80,000+ attendees. Phase 2 QA expands the Phase 1 unit/benchmark baseline (`TC-01`..`TC-10`) into a 6-layer automated verification pipeline enforcing **zero monetary drift (`0.00 RON`)**, **cross-platform Java ↔ WebCrypto HMAC parity (`ADR-001`)**, **PostgreSQL 16 ACID durability across service restarts (`ADR-002`)**, **real Uber H3 Resolution-10 GPS coordinate indexing (`ADR-003`)**, and **Java 21 virtual-thread concurrency under `< 2000 ms` (`ADR-004`)**.

| Layer | Scope & Invariants Verified | Harness & Tooling | Count |
| :--- | :--- | :--- | :---: |
| **1. Unit & Cryptographic Core** | Rotating HMAC-SHA256 QR generation, TTL boundaries, offline balance reservation, input guards | Plain Java 21 (`PulseVenueTest`, `QrCryptoUnitTests`) | **4** (`SMOKE`, `TC-01`, `TC-04`, `TC-09`) |
| **2. Security & Sync Rules** | Tampered QR rejection, server-side sync re-verification, `±60s` clock-skew window, cross-terminal double-spend & replay defense, Java `Mac` ↔ Node/Browser `SubtleCrypto` parity | Java 21 + Node WebCrypto subprocess (`SecurityAndSyncTests`, `CryptoAndConcurrencyPhase2Tests`, `BackendPhase2Tests`) | **10** (`TC-02..03`, `TC-05..07`, `TC-10`, `TC-18..19`, `B-01..02`) |
| **3. HTTP REST API v1 Integration** | Ephemeral JDK virtual-thread `HttpServer`, all 9 `/api/v1/*` routes, CORS preflight (`OPTIONS` `204`), `400`/`404`/`405`/`409`/`413` error contracts | `java.net.http.HttpClient` + Jackson (`HttpApiIntegrationTests`, `BackendPhase2Tests`) | **9** (`TC-11..15`, `B-03..06`) |
| **4. PostgreSQL 16 Persistence & ACID** | `JdbcStore` durability across service/HTTP restarts, `UNIQUE(idempotency_key)` (`23505`), `CHECK (balance >= 0.00)` (`23514`), FK rollback (`23503`), `v_ledger_reconciliation` zero-drift | Live PostgreSQL 16 in CI + ACID JDBC harness (`PostgresPersistenceTests`, `verify_db.sql`) | **15** (`TC-16..17` + `13` SQL checks) |
| **5. Spatial H3 & 80k Virtual-Thread Load** | Native `com.uber:h3` 4.5.1 WGS-84 `(lat, lng)` → Resolution-10 hex mapping, 80,000-agent virtual-thread waves (`< 2000 ms`), multi-wallet POS settlement conservation | `H3Core` JNI + `Executors.newVirtualThreadPerTaskExecutor()` (`SimulatorBenchmarkTests`, `TC-20`) | **2** (`TC-08`, `TC-20`) |
| **6. Frontend & Full-Stack E2E** | Browser `SubtleCrypto` verification, `IndexedDB` POS queue & partial-rejection recovery, Phase 1 `localStorage` migration, React UI flows, live HTTP E2E smoke | Vitest 2 + React Testing Library + `fake-indexeddb` + `scripts/e2e_test.sh` | **16** (`FE-01..14`, `TC-21`, `E2E-01`) |
| **Total Automated Checks** | **End-to-End Platform Coverage** | **GitHub Actions CI (`.github/workflows/ci.yml`) & CD (`cd.yml`)** | **56 Passing** |

---

## 2. Test Suite Directory Structure

```text
hathet_colectiv/
├── backend/src/test/java/com/pulsevenue/
│   ├── PulseVenueTest.java                        ← Main Java 21 QA runner (28 tests, exit code 0/1)
│   └── tests/
│       ├── TestAssert.java                        ← Zero-dependency assertion & timing harness
│       ├── QrCryptoUnitTests.java                 ← ISS-08: TC-01, TC-04, TC-09
│       ├── SecurityAndSyncTests.java              ← ISS-17: TC-02, TC-03, TC-05..TC-07, TC-10
│       ├── SimulatorBenchmarkTests.java           ← ISS-25: TC-08 (3 × 80,000-agent SLA benchmark)
│       ├── BackendPhase2Tests.java                ← #46:    B-01..B-06 (Phase 2 backend regressions)
│       ├── HttpApiIntegrationTests.java           ← #50:    TC-11..TC-15 (Full REST API v1 & HTTP hardening)
│       ├── PostgresPersistenceTests.java          ← #50:    TC-16..TC-17 (JdbcStore restart & DB reconciliation)
│       └── CryptoAndConcurrencyPhase2Tests.java   ← #50:    TC-18..TC-21 (Java<->WebCrypto, H3/80k & HTTP E2E)
├── frontend/src/__tests__/
│   ├── setupTests.js                              ← Vitest + jest-dom + fake-indexeddb isolation setup
│   ├── testHelpers.js                             ← WebCrypto SubtleCrypto HMAC-SHA256 token signer
│   ├── offlineCrypto.test.js                      ← #50:    FE-01..FE-05 (ADR-001 WebCrypto, TTL, replay, cents)
│   ├── offlineQueue.test.js                       ← #50:    FE-06..FE-09 (IndexedDB queue, partial sync, migration)
│   └── components.test.jsx                        ← #50:    FE-10..FE-14 (AttendeeWallet, BartenderPos, Organizer, App)
├── database/verify_db.sql                         ← #49:    13 transactional PostgreSQL 16 constraint/view checks
└── scripts/e2e_test.sh                            ← #50:    E2E-01 standalone full-stack HTTP + WebCrypto smoke flow
```

---

## 3. Complete Test Case Verification Matrix

### 3.1 Backend Unit, Security, HTTP Integration, PostgreSQL & Concurrency Suite (`PulseVenueTest`)

| Test ID | Suite File | Issue / Req | Scenario Tested | Expected Outcome / Invariant | Latency | Status |
| :--- | :--- | :---: | :--- | :--- | ---: | :---: |
| **SMOKE** | `PulseVenueTest` | `ISS-01` | Architectural skeleton contract smoke check | Service initializes and signs QR for `w_attendee_01` | ~85 ms | ✅ PASS |
| **TC-01** | `QrCryptoUnitTests` | `ISS-08` · `FR-01/02` | Valid rotating QR token generation & offline verification | `valid == true`, 64-hex HMAC, rotating nonce, `154.50 RON` remaining | ~2 ms | ✅ PASS |
| **TC-02** | `SecurityAndSyncTests` | `ISS-17` · `NFR-01` | Tampered `balanceSnapshot` or `expiresAt` in QR payload | Rejected (`valid == false`, `Invalid HMAC signature`) | ~1 ms | ✅ PASS |
| **TC-03** | `SecurityAndSyncTests` | `ISS-17` · `FR-01` | Expired QR token (`checkTimestamp > expiresAt`) & exact boundary | `== expiresAt` accepted; `expiresAt + 1s` rejected (`Token expired`) | ~1 ms | ✅ PASS |
| **TC-04** | `QrCryptoUnitTests` | `ISS-08` · `FR-03` | Order + `localAlreadySpent` exceeds balance snapshot | Over-limit rejected with exact remaining balance; exact boundary passes | ~2 ms | ✅ PASS |
| **TC-05** | `SecurityAndSyncTests` | `ISS-17` · `FR-05` | Double-entry batch sync balance conservation | Attendee debited, bar credited, `SUM(wallets)` strictly conserved | ~7 ms | ✅ PASS |
| **TC-06** | `SecurityAndSyncTests` | `ISS-17` · `FR-06` | Duplicate offline batch (`idempotencyKey` retry) | Retry reports `skippedDuplicates == 1`; wallet balances unchanged | ~1 ms | ✅ PASS |
| **TC-07** | `SecurityAndSyncTests` | `ISS-17` · `FR-08/09` | Zone occupancy `>= 85%` triggers `BOTTLENECK` & 20% promo | Status `BOTTLENECK`; 20% `FlashDiscount` targets lowest `NORMAL` bar | ~12 ms | ✅ PASS |
| **TC-08** | `SimulatorBenchmarkTests` | `ISS-25` · `NFR-04/05` | 3-wave 80,000-agent virtual-thread stress benchmark | All 3 waves `< 2000 ms`; bottlenecks detected; `0.0000000000 RON` drift | ~190 ms | ✅ PASS |
| **TC-09** | `QrCryptoUnitTests` | `ISS-08` · `FR-03` | Null token / zero / negative order amount | Safely rejected (`Invalid parameters`) without throwing | ~1 ms | ✅ PASS |
| **TC-10** | `SecurityAndSyncTests` | `ISS-17` · `FR-06` | Blank / whitespace `idempotencyKey` on batch item | Rejected in `rejectedReasons`; all wallet balances untouched | ~1 ms | ✅ PASS |
| **B-01** | `BackendPhase2Tests` | `#46` · `ADR-001` | `Locale.GERMANY` dot-decimal payload & golden HMAC vector | Matches `5d5129e9...0fb50119` regardless of JVM default locale | ~1 ms | ✅ PASS |
| **B-02** | `BackendPhase2Tests` | `#46` · `FR-05` | Server-side sync verification (forged, wrong wallet, self, overdraft) | All 7 bad items isolated in `rejectedReasons`; exact balance drain settles | ~7 ms | ✅ PASS |
| **B-03** | `BackendPhase2Tests` | `#46` · `ADR-002` | Wallet top-up transfers from `w_organizer` treasury idempotently | Credits attendee, debits treasury, idempotent on retry, rejects `< 0.01` | ~1 ms | ✅ PASS |
| **B-04** | `BackendPhase2Tests` | `#46` · `ADR-003` | Unified `NORMAL`/`ELEVATED`/`BOTTLENECK` thresholds & discount reset | `<0.70 NORMAL`, `0.70..0.849 ELEVATED`, `>=0.85 BOTTLENECK`; clears on reset | ~1 ms | ✅ PASS |
| **B-05** | `BackendPhase2Tests` | `#46` · `ISS-24` | Native Uber H3 GPS `(lat, lng)` → Resolution-10 zone cell mapping | Cell centroids map to `Z_BAR_NORTH`; out-of-venue points counted unmapped | ~14 ms | ✅ PASS |
| **B-06** | `BackendPhase2Tests` | `#46` · `ISS-11` | Baseline HTTP CORS preflight, error codes, and sync round-trip | `204` preflight, `400`/`404`/`405` errors, idempotent sync round-trip | ~490 ms | ✅ PASS |
| **TC-11** | `HttpApiIntegrationTests` | `#50` · `FR-07` | `GET /api/v1/health` & `GET /api/v1/state` full schema audit | `200 OK`, 9 seeded wallets, 6 H3 zones, `totalAttendeesTracked == 52,300` | ~17 ms | ✅ PASS |
| **TC-12** | `HttpApiIntegrationTests` | `#50` · `FR-01..03` | `POST /api/v1/qr/generate` & `POST /api/v1/qr/verify-offline` HTTP | Default/custom TTL, valid verify, tampered sig reject, `400`/`404` bounds | ~34 ms | ✅ PASS |
| **TC-13** | `HttpApiIntegrationTests` | `#50` · `FR-05/06` | `POST /api/v1/transactions/sync` & `POST /api/v1/wallets/topup` HTTP | Mixed batch partial-rejection (`2` synced, `3` rejected), retry skip, top-up | ~72 ms | ✅ PASS |
| **TC-14** | `HttpApiIntegrationTests` | `#50` · `FR-08..10` | `POST /api/v1/telemetry/{simulate-tick,gps}` & `/simulator/run-wave` | Wrapped & bare maps, H3 GPS ingestion, 15k wave, `400` boundary checks | ~79 ms | ✅ PASS |
| **TC-15** | `HttpApiIntegrationTests` | `#50` · `NFR-03` | HTTP protocol hardening: CORS, `OPTIONS`, `400`, `404`, `405` & `413` | CORS headers on all codes, `Allow` header on `405`, `>1 MiB` returns `413` | ~28 ms | ✅ PASS |
| **TC-16** | `PostgresPersistenceTests` | `#50` · `ADR-002` | `JdbcStore` durability across service & HTTP server restarts | Wallets, ledger nonces, zone headcounts & active promos survive restart | ~84 ms | ✅ PASS |
| **TC-17** | `PostgresPersistenceTests` | `#50` · `NFR-02` | DB `UNIQUE`/`CHECK`/`FK` rollbacks, 20-thread concurrency & `v_ledger_reconciliation` | `23505`/`23514`/`23503` enforced; `net_drift=0.00`, `balance_drift=0.00`, `out_of_balance=0` | ~12 ms | ✅ PASS |
| **TC-18** | `CryptoAndConcurrencyPhase2Tests` | `#50` · `ADR-001` | Live Cross-Platform Java `javax.crypto.Mac` ↔ WebCrypto `SubtleCrypto` | `DE`/`FR`/`RO` comma-locale immunity + live Node `offlineCrypto.js` verification | ~124 ms | ✅ PASS |
| **TC-19** | `CryptoAndConcurrencyPhase2Tests` | `#50` · `NFR-01` | Server-side sync tampering, `±60s` clock-skew (4h outage) & double-spend | Skew boundary exactness; stale-snapshot cross-bar double-spend blocked | ~1 ms | ✅ PASS |
| **TC-20** | `CryptoAndConcurrencyPhase2Tests` | `#50` · `ADR-003/04` | 600-point H3 res-10 GPS burst & 4 × 80k virtual-thread multi-wallet benchmark | 525 mapped / 75 unmapped; 320k virtual-thread decisions `< 90 ms`; `0` drift | ~75 ms | ✅ PASS |
| **TC-21** | `CryptoAndConcurrencyPhase2Tests` | `#50` · `FR-01..10` | Full-stack HTTP E2E: QR → Offline POS → Sync → Surge → 20% Promo → Top-Up | Complete attendee/bartender/organizer lifecycle settles with `0.00 RON` drift | ~27 ms | ✅ PASS |

### 3.2 Frontend Unit, IndexedDB Queue & React Component Suite (`npm test` — Vitest + RTL)

| Test ID | Test File | Module / Component | Scenario Tested | Expected Outcome | Status |
| :--- | :--- | :--- | :--- | :--- | :---: |
| **FE-01** | `offlineCrypto.test.js` | `offlineCrypto.js` | `ADR-001` canonical payload & Java golden HMAC vector via `SubtleCrypto` | Signature verifies `true`; `180.00 - 25.50 = 15450` remaining cents | ✅ PASS |
| **FE-02** | `offlineCrypto.test.js` | `offlineCrypto.js` | Tampered `balanceSnapshot`, tampered `expiresAt`, malformed JSON/pipe IDs | Signature returns `false`; `verifyQrTokenOffline` throws `Invalid HMAC signature` | ✅ PASS |
| **FE-03** | `offlineCrypto.test.js` | `offlineCrypto.js` | Exact TTL expiration boundary (`== expiresAt` vs `+1s`) & future clock skew | Boundary succeeds; `+1s` throws `Token expired`; `issuedAt > now + 60` rejected | ✅ PASS |
| **FE-04** | `offlineCrypto.test.js` | `offlineCrypto.js` | Local QR nonce replay defense across `PENDING_SYNC`, `SYNCED`, `DISMISSED` | Reusing any recorded nonce throws `already been used locally` | ✅ PASS |
| **FE-05** | `offlineCrypto.test.js` | `offlineCrypto.js` | Offline snapshot balance reservation & comma/dot currency input parsing | Reserves `PENDING_SYNC` + `REJECTED`, releases `DISMISSED`; parses `"25,50"` → `2550` | ✅ PASS |
| **FE-06** | `offlineQueue.test.js` | `offlineQueue.js` | `IndexedDB` durable queue persistence, duplicate key & nonce guards | Persists `PENDING_SYNC` in `pulsevenue-pos` DB; blocks duplicate key & nonce | ✅ PASS |
| **FE-07** | `offlineQueue.test.js` | `offlineQueue.js` | Partial-rejection batch sync (`applySyncResult` / `interpretSyncResult`) | Marks valid items `SYNCED`, retains rejected items with reason, guards bad totals | ✅ PASS |
| **FE-08** | `offlineQueue.test.js` | `offlineQueue.js` | Rejected payment `Retry` (original `idempotencyKey`) & `Dismiss` audit trail | Retry restores `PENDING_SYNC` with original key; dismiss transitions to `DISMISSED` | ✅ PASS |
| **FE-09** | `offlineQueue.test.js` | `offlineQueue.js` | Legacy Phase 1 `localStorage` (`pulsevenue_pending_txs`) automatic migration | Migrates legacy items into `IndexedDB` and removes legacy `localStorage` key | ✅ PASS |
| **FE-10** | `components.test.jsx` | `AttendeeWallet.jsx` | Generate rotating QR token, render balance/SVG, and expire after TTL | Displays `180.00 RON`, `QRCodeSVG`, countdown, and `Token expired` banner after TTL | ✅ PASS |
| **FE-11** | `components.test.jsx` | `AttendeeWallet.jsx` | API failure accessibility alert handling | Renders `role="alert"` message on HTTP `500` failure | ✅ PASS |
| **FE-12** | `components.test.jsx` | `BartenderPos.jsx` | Offline outage toggle → local WebCrypto verify → IndexedDB queue → reconnect sync | Queues `20.00 RON` Beer offline without HTTP, then syncs to `Confirmed in ledger` | ✅ PASS |
| **FE-13** | `components.test.jsx` | `OrganizerDashboard.jsx` | H3 occupancy cards, `BOTTLENECK` surge simulation, 20% Flash Discount & reset | Displays `BOTTLENECK` + `Flash Discount: 20% OFF` promo, clears cleanly on reset | ✅ PASS |
| **FE-14** | `components.test.jsx` | `App.jsx` | 3-role navigation shell switching | Switches cleanly across Attendee Wallet, Bartender Tablet POS, and Organizer views | ✅ PASS |

### 3.3 Standalone & Containerized Full-Stack E2E Suites

| Test ID | Script | Stack Exercised | Scenario Verified | Status |
| :--- | :--- | :--- | :--- | :---: |
| **E2E-01** | `scripts/e2e_test.sh` | Java 21 `HttpServer` + Node `SubtleCrypto` + `JdbcStore` (PostgreSQL 16 in CI / in-memory locally) | Health/CORS → Attendee QR → Frontend `offlineCrypto.js` verify → Mixed Batch Sync (valid + forged QR) + Duplicate Retry → Bottleneck Surge + 20% Promo + 80k Virtual-Thread Wave → Treasury Top-Up → `0.00 RON` drift | ✅ PASS |
| **DB-01..13** | `database/verify_db.sql` | PostgreSQL 16 (`schema.sql` + `seed.sql`) | Seed counts, status thresholds, `23505` duplicate key, `23514` negative balance / self-transfer / zero amount / bad status, `23503` FK, `v_ledger_reconciliation` drift detection, `v_zone_occupancy` join | ✅ PASS |
| **CD-SMOKE** | `scripts/demo.sh smoke` + `.github/workflows/cd.yml` | Docker Compose (`postgres:16-alpine` + `backend` + `frontend` Nginx `:3000`) | Full container stack E2E + `docker compose restart backend` ledger persistence & `v_ledger_reconciliation` (`0.00\|0.00\|0`) | ✅ PASS |

---

## 4. Phase 2 Performance & Concurrency Benchmark Results (`TC-08` & `TC-20`)

Measured on Java 21 (`Executors.newVirtualThreadPerTaskExecutor()` + lock-free `AtomicIntegerArray` zone accumulators + `com.uber:h3` 4.5.1 JNI + multi-wallet double-entry settlement):

| Benchmark Run | Surge Target | Concurrent Agents | Measured Latency | SLA Limit | Margin | Synthetic POS Settled | Active Promos | Bottlenecks Detected |
| :--- | :--- | ---: | ---: | ---: | :---: | ---: | :---: | :--- |
| **`TC-08` Wave 1** | Uniform Baseline (`null`) | 80,000 | **103 ms** | `< 2000 ms` | **19.4× faster** | 50 | 0 | None (proportional to capacity) |
| **`TC-08` Wave 2** | `Z_STAGE_MAIN` (`zoneId`) | 80,000 | **41 ms** | `< 2000 ms` | **48.8× faster** | 50 | 1 | `Main Stage Arena [Z_STAGE_MAIN]` (~115%) |
| **`TC-08` Wave 3** | `Z_BAR_NORTH` (`zoneId`) | 80,000 | **31 ms** | `< 2000 ms` | **64.5× faster** | 43–50 | 1 | `North Main Bar [Z_BAR_NORTH]` (~346%) |
| **`TC-20` H3 GPS Burst** | 6 Resolution-10 H3 Hexes | 600 GPS fixes | **~14 ms** | `< 500 ms` | **35.7× faster** | N/A | 0 | 525 mapped across 6 hexes, 75 unmapped |
| **`TC-20` 4-Wave Load** | Baseline → Stage → `8a2a1072b51ffff` → VIP | 320,000 (4 × 80k) | **~75 ms total** | `< 8000 ms` | **106× faster** | ≥ 150 | 1–2 | Raw H3 index & `Z_BAR_VIP` bottlenecks + 15% promo redirection |

- **System Monetary Conservation (`9` seeded wallets including `1,000,000.00 RON` `w_organizer` treasury):**
  - Opening System Balance: **`1,016,645.00 RON`**
  - Closing System Balance: **`1,016,645.00 RON`**
  - Measured Double-Entry Drift: **`0.0000000000 RON`** (`v_ledger_reconciliation`: `net_drift = 0.00`, `balance_drift = 0.00`, `wallets_out_of_balance = 0`).
  - Live Demo Isolation: `w_attendee_01` (`180.00 RON`) remains untouched while synthetic traffic distributes across `w_attendee_02`..`w_attendee_05` and `w_bar_north`/`w_bar_south`/`w_bar_vip`.

---

## 5. Defect, Security & Regression Log (Phase 1 → Phase 2)

| Defect ID | Severity | Subsystem | Root Cause Identified in QA | Resolution & Regression Guard | Status |
| :--- | :---: | :--- | :--- | :--- | :---: |
| **DEF-01** | **Critical** | QR Crypto (`ADR-001`) | `String.format("%.2f")` formatted balances as `"180,00"` on European/Romanian locales (`de-DE`, `ro-RO`), breaking browser `SubtleCrypto` dot-decimal HMAC verification | Forced `Locale.US` in `PulseVenueService.canonicalPayload()`; guarded by `B-01`, `TC-18` (live Java ↔ Node WebCrypto), and `FE-01` | ✅ Closed |
| **DEF-02** | **Critical** | Offline Batch Sync | Phase 1 `syncOfflineBatch()` trusted POS batch payloads without re-verifying the original signed `QrToken` on the server | Added mandatory server-side `qrToken` HMAC, wallet-match, and `createdOfflineAt ± 60s` window checks; guarded by `B-02`, `TC-13`, `TC-19` | ✅ Closed |
| **DEF-03** | **High** | Ledger Conservation | Wallet top-ups previously risked creating unbacked balances; floating-point `double` math risked sub-cent drift under load | Top-ups transfer from `w_organizer` treasury (`ADR-002`); all stores settle in integer cents / `NUMERIC(12,2)`; guarded by `TC-13`, `TC-17`, `verify_db.sql` | ✅ Closed |
| **DEF-04** | **Medium** | Crowd Simulator | Phase 1 simulator spent exclusively from `w_attendee_01`, draining the live demo wallet after 3 ticks | `CrowdSimulator` now rotates across `w_attendee_02..05` and 3 bar POS wallets, leaving `w_attendee_01` intact; guarded by `TC-20` | ✅ Closed |
| **DEF-05** | **Medium** | H3 Zone Statuses & Promos | Phase 1 mixed `"CONGESTED"` vs `"BOTTLENECK"` labels and retained stale discounts after crowd dispersal | Unified `NORMAL (<0.70) / ELEVATED (0.70..0.849) / BOTTLENECK (>=0.85)` across SQL/Java/React and auto-clear discounts; guarded by `B-04`, `TC-14`, `FE-13` | ✅ Closed |
| **DEF-06** | **Low** | Frontend Test Runtime | Node 25+ experimental `globalThis.localStorage` stub lacks Web Storage methods when `--localstorage-file` is omitted | Added spec-compliant Web Storage guard in `frontend/src/__tests__/setupTests.js` compatible with Node 22 LTS & Node 25+; guarded by `FE-06..14` | ✅ Closed |

---

## 6. How to Run All QA Suites Locally & in CI

```bash
# 1. Backend Static Analysis (Checkstyle + SpotBugs) & 28-Test Java 21 QA Suite
cd backend
mvn -B clean verify
java -cp target/pulsevenue-backend.jar:target/test-classes com.pulsevenue.PulseVenueTest

# 2. Frontend ESLint, 14-Test Vitest + React Testing Library Suite & Production Bundle
cd ../frontend
npm ci
npm run lint
npm test
npm run build

# 3. Standalone Full-Stack E2E Smoke Flow (HTTP + WebCrypto + 80k Simulator + Zero-Drift Audit)
cd ..
bash scripts/e2e_test.sh

# 4. Full Docker Compose Stack + PostgreSQL 16 Reconciliation & Restart Durability (requires Docker)
bash scripts/demo.sh up
bash scripts/demo.sh smoke
bash scripts/demo.sh down
```

---

## 7. Final QA Release Sign-Off (`v1.0.0`)

> [!IMPORTANT]
> **QA Release Verdict: APPROVED FOR `v1.0.0` RELEASE**
> - **Backend QA Suite:** `28 / 28 PASSED` (`0` Checkstyle violations, `0` SpotBugs errors)
> - **Frontend QA Suite:** `14 / 14 PASSED` (`0` ESLint errors/warnings, clean Vite production build)
> - **Database Invariant Suite:** `13 / 13 PASSED` (`v_ledger_reconciliation` verified at `0.00 | 0.00 | 0`)
> - **Full-Stack E2E Smoke (`E2E-01`):** `PASSED` (Java 21 ↔ WebCrypto `SubtleCrypto` ↔ 80k Virtual-Thread Wave ↔ Double-Entry Ledger)
> - **Open Critical / High Severity Defects:** `0`
