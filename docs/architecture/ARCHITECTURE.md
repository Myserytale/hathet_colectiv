# Software Architecture — Technical Structure, Diagrams & API Contracts

**Completed Roles:** Software Architect (`ISS-03`, `ISS-20` / `#52`) · DevOps (`ISS-01` / `#52`)  
**Tech Stack:** Java 21 (JDK `HttpServer` with Virtual-Thread Executor + Jackson 2.18 + PostgreSQL JDBC + Uber `h3-java` 4.5.1) · React 18 (Vite + `qrcode.react`) · PostgreSQL 16 (with Reconciliation Views)  
**Project:** PulseVenue — Offline-First Event Operations & Cashless Commerce Platform

---

## 1. Architectural Simplification & Phase 2 Evolution

To enable a team of 7 members to deliver an end-to-end vertical slice in Phase 1 before hardening persistence, cryptography, spatial indexing, and concurrency in Phase 2:

| Subsystem | Phase 1 Barebone MVP | Phase 2 Productionized Implementation (Current `main`) |
| :--- | :--- | :--- |
| **1. Rotating Signed QR** | `javax.crypto.Mac` (`HmacSHA256`) signed JSON payload + `Locale.GERMANY` bug (`180,00`) + manual paste on POS | **ADR-001 Resolved (`Locale.US` dot decimals)**, configurable `PULSEVENUE_HMAC_SECRET`, Node/WebCrypto golden vector test (`B-01`), server-side `qrToken` re-verification on sync, and scannable `QRCodeSVG` rendering (`qrcode.react`) |
| **2. Offline POS Queue** | Browser `localStorage` (`pulsevenue_pending_txs`) + manual batch POST to `/api/v1/transactions/sync` | Offline-first queue with `qrToken` attached per item, exact-cent integer arithmetic, per-item server re-verification & rejection reporting without blocking valid batch items |
| **3. Double-Entry Ledger** | In-memory `ConcurrentHashMap` + starter SQL tables | **`Store` interface (`JdbcStore` for PostgreSQL 16 / `InMemoryStore` fallback)**, atomic per-tx SQL settlement (`ON CONFLICT (idempotency_key)` + guarded debit `balance >= amount` + `w_organizer` treasury top-ups), 7 composite/unique indexes, and reconciliation views (`v_wallet_reconciliation`, `v_ledger_reconciliation`, `v_zone_occupancy`) |
| **4. Uber H3 Telemetry & Flash Promos** | 3 named zones with `CONGESTED` tag | **6 resolution-10 H3 zones**, `com.uber:h3` 4.5.1 native GPS `(lat, lng)` → cell mapping (`POST /api/v1/telemetry/gps`), unified status thresholds (`NORMAL < 0.70 ≤ ELEVATED < 0.85 ≤ BOTTLENECK`), DB-persisted flash discounts that auto-deactivate when congestion clears |
| **5. 80,000-Agent Simulator** | Single-threaded deterministic formula in `CrowdSimulator.java` | **Java 21 `Executors.newVirtualThreadPerTaskExecutor()`** (`80,000` virtual-thread agents + lock-free `AtomicIntegerArray` counters), discount-driven crowd redirection (up to 15% capped at `ELEVATED` headroom), multi-wallet synthetic POS batches, exposed via `POST /api/v1/simulator/run-wave` |

---

## 2. C4 Level 1 — System Context Diagram

```mermaid
flowchart TB
    Attendee["Attendee (React Mobile Web App)"]
    Bartender["Bartender (React Offline Tablet POS)"]
    Organizer["Event Organizer (React Live Control Dashboard)"]
    Simulator["80k Agent Simulator (Java 21 Virtual Threads)"]

    subgraph PulseVenue["PulseVenue Platform"]
        Proxy["Nginx Reverse Proxy (:3000 -> :8080/api)"]
        Backend["Java 21 Backend API (HttpServer + Jackson + Uber H3)"]
        DB[("PostgreSQL 16 Database (Double-Entry Ledger & Spatial Zones)")]
    end

    Attendee -- "1. Requests signed QR token & views promos (HTTP/REST)" --> Proxy
    Attendee -- "2. Presents Rotating Signed QR Code (Offline)" --> Bartender
    Bartender -- "3. Verifies token, queues in localStorage, syncs batch (POST /api/v1/transactions/sync)" --> Proxy
    Attendee -- "4. Streams GPS coordinates (POST /api/v1/telemetry/gps)" --> Proxy
    Organizer -- "5. Monitors H3 zones & triggers 80k surge waves (POST /api/v1/simulator/run-wave)" --> Proxy
    Simulator -- "6. Executes 80k virtual-thread ticks & sample POS batches" --> Backend
    Proxy -- "Routes /api/v1/*" --> Backend
    Backend -- "7. Atomic Double-Entry SQL Transactions (JdbcStore)" --> DB
```

---

## 3. C4 Level 2 — Container & Package Diagram (Java 21 + React + PostgreSQL 16)

```mermaid
flowchart LR
    subgraph Frontend["React 18 Frontend (frontend/src/)"]
        TabAtt["components/AttendeeWallet.jsx (QRCodeSVG + Countdown)"]
        TabPOS["components/BartenderPos.jsx (Offline Queue + Batch Sync)"]
        TabOrg["components/OrganizerDashboard.jsx (H3 Grid + Surge Controls)"]
        Nginx["Nginx (:80 / :3000) Static Assets + /api Proxy"]
    end

    subgraph Backend["Java 21 Backend (backend/src/main/java/com/pulsevenue/)"]
        App["PulseVenueApplication.java (Virtual-Thread HttpServer + Jackson + CORS)"]
        Svc["service/PulseVenueService.java (HMAC-SHA256 + Ledger Rules + H3Core)"]
        Sim["simulator/CrowdSimulator.java (80k Virtual-Thread Agent Waves)"]
        StoreIf["store/Store.java (Persistence Boundary)"]
        Jdbc["store/JdbcStore.java (PostgreSQL 16 JDBC)"]
        Mem["store/InMemoryStore.java (Unit Test / Local Fallback)"]
        Model["model/Models.java (Frozen Java 21 Record DTOs)"]
    end

    subgraph Database["PostgreSQL 16 (database/)"]
        Tables[("Tables: wallets, ledger_entries, zones, flash_discounts")]
        Views[("Views: v_wallet_reconciliation, v_ledger_reconciliation, v_zone_occupancy")]
    end

    TabAtt --> Nginx
    TabPOS --> Nginx
    TabOrg --> Nginx
    Nginx -- "REST JSON (:8080/api/v1/*)" --> App
    App --> Svc
    App --> Sim
    Sim --> Svc
    Svc --> StoreIf
    Svc --> Model
    StoreIf --> Jdbc
    StoreIf --> Mem
    Jdbc --> Tables
    Tables --> Views
```

---

## 4. C4 Level 3 — Sequence Diagrams

### 4.1 Offline QR Payment, Server-Side Re-Verification & Double-Entry Batch Sync

```mermaid
sequenceDiagram
    autonumber
    actor Att as Attendee Phone (React)
    participant POS as Bartender Tablet POS (React Offline)
    participant API as Java 21 Backend (:8080)
    participant DB as PostgreSQL 16 Ledger

    Note over Att,API: Phase 1: Signed Token Generation
    Att->>API: POST /api/v1/qr/generate {"walletId": "w_attendee_01", "ttlSeconds": 60}
    API-->>Att: 200 OK QrToken {walletId, balanceSnapshot: 180.0, nonce, issuedAt, expiresAt, signature}

    Note over Att,POS: Phase 2: Offline Payment at Bar (No Internet)
    Att->>POS: Presents Rotating QR Code
    POS->>POS: Verify HMAC-SHA256(canonicalPayload, secret) == signature (ADR-001)
    POS->>POS: Verify now <= expiresAt AND (balanceSnapshot - localSpent) >= 25.0
    POS->>POS: Append tx + full qrToken to localStorage["pulsevenue_pending_txs"]
    POS-->>Att: Approve Order Offline ("25.00 RON Approved")

    Note over POS,DB: Phase 3: Connectivity Restored -> Atomic Batch Sync
    POS->>API: POST /api/v1/transactions/sync {posTerminalId, transactions: [{..., qrToken}]}
    API->>API: Re-verify qrToken HMAC signature, wallet match, and validity window at createdOfflineAt
    API->>DB: BEGIN TRANSACTION
    API->>DB: INSERT INTO ledger_entries (...) ON CONFLICT (idempotency_key) DO NOTHING
    API->>DB: UPDATE wallets SET balance = balance - 25.00 WHERE wallet_id = 'w_attendee_01' AND balance >= 25.00
    API->>DB: UPDATE wallets SET balance = balance + 25.00 WHERE wallet_id = 'w_bar_north'
    API->>DB: COMMIT
    API-->>POS: 200 OK {posTerminalId, syncedCount: 1, skippedDuplicates: 0, rejectedReasons: []}
```

### 4.2 GPS / H3 Telemetry, 80,000-Agent Wave & Geofenced Flash Discount Flow

```mermaid
sequenceDiagram
    autonumber
    participant Client as Attendee GPS / Organizer UI
    participant Sim as CrowdSimulator (80k Virtual Threads)
    participant Svc as PulseVenueService + Uber H3Core
    participant DB as PostgreSQL 16 (zones / flash_discounts)

    alt Raw GPS Ingestion
        Client->>Svc: POST /api/v1/telemetry/gps {points: [{lat, lng}, ...]}
        Svc->>Svc: h3.latLngToCellAddress(lat, lng, 10) -> aggregate matched zones
    else 80,000-Agent Surge Wave
        Client->>Sim: POST /api/v1/simulator/run-wave {totalAgents: 80000, surgeZoneId: "Z_BAR_NORTH"}
        Sim->>Sim: Dispatch 80k virtual threads -> AtomicIntegerArray counts + 15% discount redirect
        Sim->>Svc: updateZoneTelemetry(zoneCounts, now)
    end

    Svc->>DB: UPDATE zones SET current_count, status (NORMAL < 0.70 <= ELEVATED < 0.85 <= BOTTLENECK)
    Svc->>Svc: Pair each BOTTLENECK zone with lowest-occupancy NORMAL BAR/FOOD zone
    Svc->>DB: Deactivate stale discounts & upsert active 20% OFF FlashDiscount rows
    Svc->>Sim: Settle 50 synthetic signed offline POS transactions (0.00 RON drift)
    Svc-->>Client: 200 OK {report, zones, activeDiscounts}
```

---

## 5. REST API Contracts (Phase 2 Production `/api/v1`)

All endpoints are served by [`PulseVenueApplication.java`](../../backend/src/main/java/com/pulsevenue/PulseVenueApplication.java) on port `8080` (and proxied by Nginx at `:3000/api/*`) using Jackson JSON serialization and DTO records in [`Models.java`](../../backend/src/main/java/com/pulsevenue/model/Models.java).

### Global HTTP, CORS & Error Contract
- **CORS Headers (all responses):** `Access-Control-Allow-Origin: *`, `Access-Control-Allow-Methods: GET, POST, OPTIONS`, `Access-Control-Allow-Headers: Content-Type`, `Access-Control-Max-Age: 600`.
- **Preflight:** `OPTIONS` on any route returns `204 No Content`.
- **Body Limit:** `1 MiB` (`1,048,576` bytes); larger payloads return `413`.
- **Standard Error Body:** `{"error": "<message>"}` with status codes:
  - `400 Bad Request`: malformed JSON, non-object body, missing required field, invalid amount/TTL/coordinates.
  - `404 Not Found`: unknown route or unknown `walletId`.
  - `405 Method Not Allowed`: wrong HTTP method (includes `Allow` header).
  - `409 Conflict`: business conflict (e.g., insufficient treasury balance on top-up).
  - `500 Internal Server Error`: unexpected server/database exception.

### 5.1 `GET /api/v1/health`
Returns server status, active storage backend (`"postgresql"` when `SPRING_DATASOURCE_URL` is configured, `"in-memory"` otherwise), and seeded/active wallet count.
```json
{
  "status": "UP",
  "service": "pulsevenue-backend",
  "storage": "postgresql",
  "wallets": 9
}
```

### 5.2 `GET /api/v1/state`
Returns the full `VenueState` snapshot (`recentLedger` capped at the newest 20 entries).
```json
{
  "wallets": [
    {
      "walletId": "w_attendee_01",
      "ownerName": "Alex Popescu (Attendee)",
      "role": "ATTENDEE",
      "balance": 180.0,
      "currency": "RON",
      "updatedAt": 1762250000
    }
  ],
  "recentLedger": [
    {
      "entryId": 1,
      "idempotencyKey": "tx_pos01_1762250015_001",
      "debitWalletId": "w_attendee_01",
      "creditWalletId": "w_bar_north",
      "amount": 25.0,
      "posTerminalId": "POS_BAR_NORTH_01",
      "qrNonce": "9f8e7d6c",
      "createdOfflineAt": 1762250015,
      "syncedAt": 1762250020
    }
  ],
  "zones": [
    {
      "zoneId": "Z_BAR_NORTH",
      "h3Index": "8a2a1072b51ffff",
      "name": "North Main Bar",
      "zoneType": "BAR",
      "capacity": 15000,
      "currentCount": 13800,
      "bottleneckThreshold": 0.85,
      "status": "BOTTLENECK",
      "occupancyRatio": 0.92,
      "updatedAt": 1762250100
    }
  ],
  "activeDiscounts": [
    {
      "discountId": "FD_Z_BAR_NORTH_Z_BAR_SOUTH",
      "congestedZoneId": "Z_BAR_NORTH",
      "targetZoneId": "Z_BAR_SOUTH",
      "discountPercent": 20,
      "promoMessage": "Crowd alert at North Main Bar (92% full)! Head to South Chill Bar for 20% OFF!",
      "active": true,
      "createdAt": 1762250100
    }
  ],
  "totalAttendeesTracked": 52300
}
```

### 5.3 `POST /api/v1/qr/generate`
- **Request:** `{ "walletId": "w_attendee_01", "ttlSeconds": 300 }` (`ttlSeconds` optional, default `300`, valid range `1..3600`). Returns `404` if `walletId` does not exist.
- **Response (`200 OK`):**
```json
{
  "walletId": "w_attendee_01",
  "ownerName": "Alex Popescu (Attendee)",
  "balanceSnapshot": 180.0,
  "currency": "RON",
  "nonce": "9f8e7d6c",
  "issuedAt": 1762250000,
  "expiresAt": 1762250300,
  "signature": "e4d909c290d0fb1ca068ffaddf22cbd0..."
}
```

### 5.4 `POST /api/v1/qr/verify-offline`
- **Request:** `QrToken` fields plus `orderAmount` and `localAlreadySpent`:
```json
{
  "walletId": "w_attendee_01",
  "ownerName": "Alex Popescu (Attendee)",
  "balanceSnapshot": 180.0,
  "currency": "RON",
  "nonce": "9f8e7d6c",
  "issuedAt": 1762250000,
  "expiresAt": 1762250300,
  "signature": "...",
  "orderAmount": 25.0,
  "localAlreadySpent": 0.0
}
```
- **Response (`200 OK`):** `{ "valid": true, "reason": "Offline verification successful", "remainingOfflineBalance": 155.0 }`

### 5.5 `POST /api/v1/transactions/sync`
Each item is validated and settled atomically and independently; invalid items (missing/forged `qrToken`, expired at `createdOfflineAt ± 60s`, wallet mismatch, self-transfer, overdraft, unknown wallet) are reported in `rejectedReasons` without rolling back valid items.
- **Request:**
```json
{
  "posTerminalId": "POS_BAR_NORTH_01",
  "transactions": [
    {
      "idempotencyKey": "tx_pos01_1762250015_001",
      "debitWalletId": "w_attendee_01",
      "creditWalletId": "w_bar_north",
      "amount": 25.0,
      "createdOfflineAt": 1762250015,
      "qrToken": {
        "walletId": "w_attendee_01",
        "ownerName": "Alex Popescu (Attendee)",
        "balanceSnapshot": 180.0,
        "currency": "RON",
        "nonce": "9f8e7d6c",
        "issuedAt": 1762250000,
        "expiresAt": 1762250300,
        "signature": "..."
      }
    }
  ]
}
```
- **Response (`200 OK`):**
```json
{
  "posTerminalId": "POS_BAR_NORTH_01",
  "syncedCount": 1,
  "skippedDuplicates": 0,
  "rejectedReasons": []
}
```

### 5.6 `POST /api/v1/wallets/topup`
Transfers funds from the organizer treasury wallet (`w_organizer`) into an attendee/bar wallet so total system money remains conserved (`balance_drift = 0.00`). Idempotent per `idempotencyKey`.
- **Request:** `{ "walletId": "w_attendee_01", "amount": 50.0, "idempotencyKey": "topup_001" }` (`amount` in `0.01..10000.00`; `idempotencyKey` optional, auto-generated if omitted).
- **Response (`200 OK`):** Updated `Wallet` object (`404` on unknown `walletId`, `400` on invalid amount or treasury target, `409` if treasury lacks funds).

### 5.7 `POST /api/v1/telemetry/simulate-tick`
Updates headcounts by `zoneId` or resolution-10 `h3Index`, recomputes `NORMAL` (`< 0.70`) / `ELEVATED` (`0.70..0.849`) / `BOTTLENECK` (`>= bottleneckThreshold`), and replaces active flash discounts (clearing them when congestion resolves).
- **Request:** `{ "zoneCounts": { "8a2a1072b51ffff": 14000 } }` (also accepts the bare map `{ "8a2a1072b51ffff": 14000 }`).
- **Response (`200 OK`):** `{ "status": "processed", "activeDiscountsCount": 1, "discounts": [...] }`

### 5.8 `POST /api/v1/telemetry/gps`
Maps raw WGS-84 `(lat, lng)` coordinates to resolution-10 H3 hex cells using `com.uber:h3` (`H3Core`) and applies aggregated headcounts to matching zones.
- **Request:** `{ "points": [{ "lat": 40.7155, "lng": -74.0005 }, { "lat": 44.4268, "lng": 26.1025 }] }`
- **Response (`200 OK`):** `{ "mappedPoints": 1, "unmappedPoints": 1, "zoneCounts": { "Z_BAR_NORTH": 1 }, "activeDiscounts": [...] }`

### 5.9 `POST /api/v1/simulator/run-wave`
Runs one autonomous virtual-thread crowd wave and settles a 50-transaction synthetic POS batch.
- **Request:** `{ "totalAgents": 80000, "surgeZoneId": "Z_BAR_NORTH" }` (`totalAgents` optional, default `80000`, valid range `1..500000`; `surgeZoneId` optional).
- **Response (`200 OK`):**
```json
{
  "report": {
    "tickNumber": 1,
    "totalAgentsSimulated": 80000,
    "elapsedMillis": 48,
    "bottlenecksTriggered": ["North Main Bar [Z_BAR_NORTH] (Occupancy: 346.7%)"],
    "activeDiscountsCount": 1,
    "sampleBatchTransactionsSynced": 50
  },
  "zones": [...],
  "activeDiscounts": [...]
}
```

---

## 6. Cloud Deployment Architecture

PulseVenue is designed to deploy cleanly from its single-host Docker Compose stack (`postgres` + `backend` + `frontend`) to a multi-replica cloud topology for live festivals (80,000+ attendees):

```mermaid
flowchart TB
    subgraph Clients["Festival Edge Clients (Offline-First)"]
        AttPhone["Attendee Mobile Web / PWA"]
        PosTab["Bartender Tablet POS PWA (localStorage / IndexedDB Queue)"]
        OrgDash["Organizer Control Room Browser"]
    end

    subgraph Edge["Edge & Ingress Tier"]
        CDN["CDN / Static Asset Cache (React Vite Bundle + Service Worker)"]
        TLS["HTTPS / TLS 1.3 Termination & L7 Load Balancer / Nginx Ingress"]
    end

    subgraph Compute["Stateless Containerized API Tier (glibc JRE 21)"]
        API1["Backend Replica 1 (Java 21 + Uber H3 Native)"]
        API2["Backend Replica 2 (Java 21 + Uber H3 Native)"]
        APIN["Backend Replica N (/api/v1/health Readiness Probe)"]
        KMS["Secrets Manager (PULSEVENUE_HMAC_SECRET + DB Credentials)"]
    end

    subgraph Data["Managed Data Tier"]
        Pool["Connection Pooler (PgBouncer / HikariCP)"]
        PGPrimary[("Managed PostgreSQL 16 Primary (ACID Ledger + H3 Zones)")]
        PGRead[("PostgreSQL 16 Standby / Read Replica (Reconciliation & Analytics)")]
    end

    AttPhone --> CDN
    PosTab --> CDN
    AttPhone -- "HTTPS REST" --> TLS
    PosTab -- "Deferred Batch Sync (HTTPS)" --> TLS
    OrgDash -- "HTTPS REST" --> TLS
    TLS --> API1
    TLS --> API2
    TLS --> APIN
    KMS -. "Env Injection" .-> API1
    KMS -. "Env Injection" .-> API2
    KMS -. "Env Injection" .-> APIN
    API1 --> Pool
    API2 --> Pool
    APIN --> Pool
    Pool --> PGPrimary
    PGPrimary -- "Streaming WAL Replication" --> PGRead
```

### Cloud Operational Notes & Scaling Path
- **Stateless API Replicas:** QR signing/verification (`HmacSHA256`), JSON serialization, and virtual-thread request handling hold zero session state in RAM. Replicas share `PULSEVENUE_HMAC_SECRET` via Secrets Manager / Kubernetes Secrets and expose `GET /api/v1/health` for liveness/readiness checks.
- **glibc Runtime Requirement (`eclipse-temurin:21-jre`):** `com.uber:h3` 4.5.1 extracts and loads a native JNI shared library compiled against glibc. Production containers run non-root (`pulsevenue` UID) on glibc-based `eclipse-temurin:21-jre` rather than Alpine/musl.
- **Database Connection Pooling & Multi-Replica Telemetry:** Current `JdbcStore` opens a JDBC connection per call (sufficient for single-node Docker demos and low-latency LAN Postgres). Before horizontal scaling beyond one replica, add HikariCP / PgBouncer pooling and replace the instance-local `synchronized` guard on `PulseVenueService.updateZoneTelemetry()` with PostgreSQL row-level locks (`SELECT ... FOR UPDATE`) or an advisory lock so concurrent telemetry writes across replicas remain serialized.
- **Offline-First Edge Resilience:** Static assets (`frontend/dist`) are served with immutable content hashes behind Nginx/CDN so Bartender POS tablets retain full local queuing capability during venue backhaul outages and drain queued batches idempotently via `POST /api/v1/transactions/sync`.

---

## 7. Architecture Decision Records (ADRs)

- **ADR-001 (Canonical QR Signature String & Asymmetric Evaluation):**  
  To guarantee identical HMAC-SHA256 digests between Java 21 (`javax.crypto.Mac`) and browser JavaScript (`SubtleCrypto`), the canonical message format is `walletId|balanceSnapshot(2 decimals, dot separator)|currency|nonce|issuedAt|expiresAt`.  
  *Phase 2 Resolution:* `PulseVenueService.canonicalPayload()` now forces `Locale.US` (resolving the `Locale.GERMANY` comma bug), verified by test `B-01` against an independent Node/WebCrypto golden vector. `VENUE_HMAC_SECRET` is injected via `PULSEVENUE_HMAC_SECRET` (with a local-dev fallback).  
  *Asymmetric Key Evaluation:* Switching offline POS verification from shared HMAC-SHA256 to Ed25519/ECDSA would eliminate the shared secret from POS tablets (`NFR-01`) at the cost of larger QR payloads (~64-byte raw signature + key ID) and key-distribution caching on offline tablets. For Phase 2, PulseVenue retains compact HMAC-SHA256 tokens and enforces **mandatory server-side `qrToken` re-verification during `/api/v1/transactions/sync`**, preventing unverified offline mutations from reaching the PostgreSQL ledger; Ed25519 remains a backward-compatible drop-in upgrade behind `signatureValid()`.

- **ADR-002 (Idempotent Double-Entry Settlement & Treasury Conservation):**  
  Offline POS tablets generate a unique `idempotencyKey` per payment. `JdbcStore.settle()` executes each transaction inside an ACID PostgreSQL transaction (`ON CONFLICT (idempotency_key) DO NOTHING`, guarded debit `balance >= amount`, credit update). Wallet top-ups transfer funds from the seeded `w_organizer` treasury wallet rather than minting balances out of thin air, so `v_wallet_reconciliation` and `v_ledger_reconciliation` enforce `net_drift = 0.00`, `balance_drift = 0.00`, and `wallets_out_of_balance = 0` at all times.

- **ADR-003 (Phased Spatial Indexing with Real Uber H3):**  
  Phase 1 used 3 named H3 zone buckets (`Z_STAGE_MAIN`, `Z_BAR_NORTH`, `Z_BAR_SOUTH`) so all 7 teammates could build end-to-end flows immediately. Phase 2 upgrades `zones` to 6 resolution-10 H3 cells with `UNIQUE(h3_index)`, adds `com.uber:h3` 4.5.1 GPS coordinate indexing (`POST /api/v1/telemetry/gps`), and aligns all three layers on `NORMAL < 0.70 ≤ ELEVATED < 0.85 ≤ BOTTLENECK`.

- **ADR-004 (80,000-Agent Concurrency Model: Vectorized vs Java 21 Virtual Threads):**  
  - **Status:** Accepted (Phase 2, `#46` / `#52`).  
  - **Context:** PulseVenue must simulate an 80,000-attendee venue wave, apply active flash-discount crowd redirection, update H3 zone occupancy/discounts, and settle a 50-transaction synthetic POS batch within a strict `< 2000 ms` SLA (`TC-08` / `NFR-04` / `NFR-05`) while maintaining `0.00 RON` ledger drift.  
  - **Options Considered:**

  | Model | Concurrency Mechanism | Throughput / Latency (80k Agents) | Memory & Contention Profile | Trade-offs |
  | :--- | :--- | :--- | :--- | :--- |
  | **Option A: Vectorized / Single-Thread Multinomial Tick** | Compute analytical proportions `capacity[i] / totalCapacity` on 1 thread | `< 5 ms` per tick | Minimal (~kilobytes), zero thread contention | Deterministic macro math only; does not exercise per-agent concurrent execution, independent RNG streams, or JVM virtual-thread scheduling |
  | **Option B: Fixed OS Platform Thread Pool** | `Executors.newFixedThreadPool(N)` (`N = cores`) partitioning agent loops | `~10–30 ms` (chunked), or `> 1500 ms` if 1 task per agent on OS threads | ~1 MB native stack per OS thread; spawning 80k OS threads exhausts memory/OS limits | Poor 1:1 agent isolation; requires manual batch chunking |
  | **Option C: Java 21 Virtual Threads + Lock-Free `AtomicIntegerArray` (Chosen)** | `Executors.newVirtualThreadPerTaskExecutor()` submitting 80,000 lightweight agent tasks writing via `ThreadLocalRandom` into an `AtomicIntegerArray` sized by zone count (`6` zones) | **`32–82 ms` measured** in `TC-08` (`40–150 ms` end-to-end HTTP + PostgreSQL batch) — **~25×–60× faster than the `2000 ms` SLA** | Carrier-thread-backed continuations (~few KB per active virtual thread); structured `try-with-resources` `ExecutorService.close()` joins all 80k tasks cleanly | Higher allocation rate than vectorized math (~80k task objects/tick) and CAS contention on hot surge zones if scaled past `500k` agents |

  - **Decision:** Adopt **Option C** in `CrowdSimulator.distributeAgents()` with a bounded `MAX_WAVE_AGENTS = 500_000` API guard (`PulseVenueApplication.java`). Each agent runs as an independent virtual thread picking a zone weighted by non-surge capacity (or the surge zone with probability `SURGE_SHARE = 0.65`), avoiding coarse synchronized maps by accumulating directly into `AtomicIntegerArray`. Flash-discount redirection (`REDIRECT_SHARE = 0.15`, capped at `ELEVATED_RATIO` headroom) and `simulateOfflineTransactionBatch()` run immediately afterward over the aggregated counts.  
  - **Consequences & Future Scaling Path:** Current 80k-agent ticks complete well under 200 ms with `0.0000000000 RON` drift. If future stress tests scale beyond `500,000` concurrent agents per tick or experience heavy CAS contention on a single surge cell, swap `AtomicIntegerArray` for `LongAdder[]` striped counters or switch high-frequency background ticks to Option A (vectorized multinomial sampling) while keeping virtual threads for I/O-bound telemetry and PostgreSQL batch sync.
