# PulseVenue — GitHub Issues Backlog & PR Plan (Java 21 + React + PostgreSQL)

> **Workflow:** Pick an open Phase 2 issue below, create a branch `feat/ISS-XX-short-name`, implement the scoped deliverable, verify locally (`bash scripts/verify_skeleton.sh`, `cd frontend && npm run lint && npm run build`, `bash scripts/demo.sh smoke`), and open a Pull Request against `main`.

---

## Phase 2 Consolidated Delivery Backlog (`#46`–`#52`)

In Phase 2, the remaining open Sprint 1–4 items were consolidated into 7 role-scoped GitHub issues (`#46`–`#52`):

| GitHub Issue | Role | Consolidated Legacy IDs | Status | Owned Files & Deliverables | Acceptance Summary |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **#49** | **Database Engineer** | `ISS-04`, `ISS-21` | ✅ **DONE** (PR #53) | `database/schema.sql`, `seed.sql`, `verify_db.sql`, `ER_DIAGRAM.md` | Full constraints, 7 indexes, `v_wallet_reconciliation` / `v_ledger_reconciliation` / `v_zone_occupancy`, 13 rolled-back invariant checks, 200k-row `EXPLAIN ANALYZE` plans. |
| **#46** | **Backend Developers** | `ISS-24` + Phase 2 Production | ✅ **DONE** (PR #55) | `backend/pom.xml`, `PulseVenueApplication.java`, `PulseVenueService.java`, `CrowdSimulator.java`, `store/*`, `BackendPhase2Tests.java` | `JdbcStore` PostgreSQL 16 persistence, `Locale.US` ADR-001 fix, Jackson JSON, CORS & status codes, `/topup`, `/gps` (Uber H3 4.5.1), `/simulator/run-wave`, virtual-thread 80k simulator. |
| **#52** | **PM / DevOps / Architect** | `ISS-18`, `ISS-20`, `ISS-27` (gate) | ✅ **DONE** (PR #56; `v1.0.0` tag pending `#51`) | `.github/workflows/{ci,cd,seed_issues}.yml`, `backend/config/*`, `backend/Dockerfile`, `docker-compose.yml`, `frontend/eslint.config.js`, `scripts/*`, `docs/architecture/ARCHITECTURE.md`, `docs/pm/*` | Checkstyle + SpotBugs + ESLint + `verify_db.sql` in CI; glibc non-root Docker & full Postgres smoke/restart checks in CD; Cloud Architecture + `ADR-004`; PM docs synced; `v1.0.0` release gate wired. |
| **#47** | **Frontend 1 & UI Designer** | `ISS-16`, `ISS-22`, `ISS-26` (UX) | ✅ **DONE** (PR #59) | `frontend/src/api/pulseVenueClient.js`, `App.jsx`, `AttendeeWallet.jsx`, `OrganizerDashboard.jsx`, `styles.css`, `docs/ui/UI_DESIGN_SPEC.md` | Multi-wallet selector + top-up + live flash promo banner, 6-zone Organizer H3 grid + 80k wave trigger, responsive accessibility polish. |
| **#48** | **Frontend 2 (POS)** | Phase 2 Offline POS | ✅ **DONE** (PR #57) | `frontend/src/components/BartenderPos.jsx`, `frontend/src/utils/offlineCrypto.js`, `frontend/src/utils/offlineQueue.js`, `frontend/public/sw.js` | Client-side `SubtleCrypto` HMAC verification (ADR-001), camera QR scanner (`html5-qrcode`) + paste fallback, quick keypad, resilient partial-rejection sync. |
| **#50** | **QA / Tester** | Phase 2 QA & E2E | ✅ **DONE** (PR #58) | `backend/src/test/**`, `frontend/src/__tests__/`, `docs/qa/TEST_PLAN.md` | Full-stack HTTP + PostgreSQL persistence tests, cross-platform Java/WebCrypto verification, Vitest component/utility tests, final Phase 2 QA sign-off. |
| **#51** | **Docs / BA & Tech Writer** | `ISS-09`, `ISS-23`, `ISS-26` (RTM), `ISS-27` (kit) | 📋 **Open** | `docs/technical_writing/USER_AND_API_GUIDE.md`, `docs/ba/REQUIREMENTS_AND_USE_CASES.md`, `README.md` | Verified setup + `curl` guide, persona manuals with screenshots, complete RTM (`FR-01`..`FR-10`, `NFR-01`..`NFR-05`), 5-minute defense walkthrough & release notes. |

### `v1.0.0` Release Readiness Checklist (`ISS-27`)
- [x] `#49` Database schema, indexes, reconciliation views, and `verify_db.sql` merged (`PR #53`)
- [x] `#46` Backend PostgreSQL persistence, ADR-001 fix, H3 GPS, and virtual-thread simulator merged (`PR #55`)
- [x] `#52` CI/CD static analysis (Checkstyle, SpotBugs, ESLint, `verify_db.sql`), Docker E2E + restart persistence gate, `ADR-004`, and Cloud Architecture merged (`PR #56`)
- [x] `#47` Frontend 1 (Attendee Wallet & Organizer H3 Control Room) merged to `main` (`PR #59`)
- [x] `#48` Frontend 2 (True Offline Crypto POS & Camera QR) merged to `main` (`PR #57`)
- [x] `#50` QA full-stack & E2E test suite + Phase 2 QA report merged to `main` (`PR #58`)
- [ ] `#51` Docs / BA RTM, user manuals & defense demo kit merged to `main`
- [ ] All CI/CD workflows green on `main`, then create and push signed/annotated tag `v1.0.0` (triggers `release-publish` in `.github/workflows/cd.yml`)

---

## Historical Sprint 1–4 Granular Task Traceability

### Sprint 1: Barebone Foundation & Contracts (Weeks 1–2)

| ID | Role | Status | Title & Target Files | SP | PR Acceptance Criteria |
| :--- | :--- | :---: | :--- | :---: | :--- |
| **ISS-01** | **Project Manager / DevOps** | ✅ **DONE** | Initialize Repo, GitHub Actions CI/CD, Docker Compose & PR/Issue Templates (`.github/`, `docker-compose.yml`, `docs/pm/`) | 3 | CI workflow runs Java 21 + React + SQL validation; PR & Issue templates active. |
| **ISS-02** | **Business Analyst** | ✅ **DONE** | Define Functional/Non-Functional Requirements & UML Use Case Diagram (`docs/ba/REQUIREMENTS_AND_USE_CASES.md`) | 3 | Document `FR-01`..`FR-10`, `NFR-01`..`NFR-05`, actor descriptions, and Mermaid Use Case diagram. |
| **ISS-03** | **Software Architect** | ✅ **DONE** | Create C4 Architecture Diagrams, Sequence Diagrams & Freeze Java/React REST Contracts (`docs/architecture/ARCHITECTURE.md`, `Models.java`) | 5 | C4 Context, Container, Sequence diagrams + frozen JSON DTOs in `Models.java` committed. |
| **ISS-04** | **Database Engineer** | ✅ **DONE** (`#49`) | Complete PostgreSQL Schema, Seed Data & ER Diagram (`database/schema.sql`, `database/seed.sql`, `database/ER_DIAGRAM.md`) | 3 | Tables `wallets`, `ledger_entries`, `zones`, `flash_discounts` with PK/FK/UNIQUE constraints & Mermaid ER diagram. |
| **ISS-05** | **Backend Developer 1** | ✅ **DONE** | Implement HMAC-SHA256 Rotating QR Signer & Offline Verifier (`PulseVenueService.java`) | 5 | Implement `generateQrToken()` and `verifyQrTokenOffline()` using `HmacSHA256` and constant-time comparison. |
| **ISS-06** | **Frontend Developer** | ✅ **DONE** | Build React 3-Tab Shell & Attendee Wallet QR Component (`frontend/src/App.jsx`, `frontend/src/components/AttendeeWallet.jsx`) | 5 | Attendee tab renders wallet selector, balance, rotating QR token payload, and countdown timer. |
| **ISS-07** | **UI Designer** | ✅ **DONE** | Create UI Wireframes, Festival Dark Theme & Status Tokens (`docs/ui/ISS-07_DESIGN_FOUNDATIONS.md`, `frontend/src/styles.css`) | 3 | Complete wireframes for Phone/Tablet/Desktop and CSS variables for Online/Offline/Bottleneck states. |
| **ISS-08** | **QA / Tester** | ✅ **DONE** | Write Initial Test Plan (`TC-01`..`TC-04`) & QR Crypto Unit Tests (`docs/qa/TEST_PLAN.md`, `QrCryptoUnitTests.java`) | 3 | Document test strategy and implement unit tests for valid QR generation and offline verification. |
| **ISS-09** | **Technical Writer** | 📋 Open (`#51`) | Write Developer Setup Guide & REST API Reference (`docs/technical_writing/USER_AND_API_GUIDE.md`, `README.md`) | 2 | Document Java 21 + React + Docker PostgreSQL setup and `curl` examples for all endpoints. |

### Sprint 2: Working End-to-End MVP (Weeks 3–5)

| ID | Role | Status | Title & Target Files | SP | PR Acceptance Criteria |
| :--- | :--- | :---: | :--- | :---: | :--- |
| **ISS-10** | **Database & Backend 1** | ✅ **DONE** | Implement Atomic Double-Entry Batch Sync with Idempotency (`PulseVenueService.java`, `database/schema.sql`) | 5 | `syncOfflineBatch()` debits attendee, credits bar POS, and skips duplicate `idempotencyKey`s. |
| **ISS-11** | **Backend Developer 1** | ✅ **DONE** | Expose REST API Endpoints for State, QR & Batch Sync (`PulseVenueApplication.java`) | 5 | Serve `/api/v1/state`, `/api/v1/qr/generate`, `/api/v1/qr/verify-offline`, `/api/v1/transactions/sync` with CORS. |
| **ISS-12** | **Backend Developer 2** | ✅ **DONE** | Implement H3 Zone Bottleneck Detector & Flash Discount Engine (`PulseVenueService.java`) | 5 | When zone `currentCount / capacity >= 0.85`, status becomes `BOTTLENECK` and triggers a 20% discount at a `NORMAL` bar. |
| **ISS-13** | **Frontend Developer** | ✅ **DONE** | Implement Bartender Offline Tablet POS & `localStorage` Queue (`frontend/src/components/BartenderPos.jsx`) | 5 | Bartender can toggle Offline Mode, verify QR locally, queue txs in `localStorage`, and click "Sync Batch to Ledger". |
| **ISS-14** | **Frontend Developer** | ✅ **DONE** | Connect Organizer Dashboard to Live H3 Zone Telemetry & Promos (`frontend/src/components/OrganizerDashboard.jsx`) | 3 | Organizer tab displays occupancy bars, `BOTTLENECK` badges, and active flash discount banners. |
| **ISS-15** | **Business Analyst** | ✅ **DONE** | Create UML Activity Diagrams for Offline Sync & Crowd Redirection (`docs/ba/REQUIREMENTS_AND_USE_CASES.md`) | 3 | Add swimlane activity diagrams covering both happy paths and error/rejection branches. |
| **ISS-16** | **UI Designer** | 📋 Open (`#47`) | Style H3 Zone Heatmap Cards, POS Keypad & Flash Promo Banner (`frontend/src/styles.css`) | 3 | Add responsive grid cards, progress bars (Green/Amber/Red), and pulsing discount banner. |
| **ISS-17** | **QA / Tester** | ✅ **DONE** | Add Security & Edge-Case Tests (`TC-05`..`TC-07`: Tampered QR, Expired Token, Duplicate Sync) (`SecurityAndSyncTests.java`) | 5 | Automated tests verify tampered balance rejection, expired token rejection, and idempotent batch retry. |
| **ISS-18** | **Project Manager** | ✅ **DONE** (`#52`) | Conduct End-to-End Integration Review & Upgrade CI/CD Static Analysis | 2 | PRs `#53` and `#55` integrated; Checkstyle, SpotBugs, ESLint, `verify_db.sql`, and Docker E2E active. |

### Sprint 3: 80k Simulator, Visual Polish & DB Indexing (Weeks 6–8)

| ID | Role | Status | Title & Target Files | SP | PR Acceptance Criteria |
| :--- | :--- | :---: | :--- | :---: | :--- |
| **ISS-19** | **Backend Developer 2** | ✅ **DONE** | Build 80,000-Agent Autonomous Crowd & Commerce Simulator (`CrowdSimulator.java`) | 5 | Simulate 80,000 attendees moving across H3 zones, triggering bottlenecks and settling sample tx batches. |
| **ISS-20** | **Software Architect** | ✅ **DONE** (`#52`) | Document Scalability Model, Cloud Deployment & Virtual Thread Concurrency ADR (`docs/architecture/ARCHITECTURE.md`) | 3 | Add `ADR-004` detailing vectorized vs Java 21 virtual-thread agent simulation and Cloud Deployment Architecture diagram. |
| **ISS-21** | **Database Engineer** | ✅ **DONE** (`#49`) | Add Composite Indexes & Double-Entry Reconciliation SQL View (`database/schema.sql`) | 3 | Add `v_ledger_reconciliation`, `v_wallet_reconciliation`, `v_zone_occupancy` views and benchmark query plans. |
| **ISS-22** | **Frontend Developer** | 📋 Open (`#47`) | Add Visual QR Matrix SVG Renderer & Simulator Control Panel (`frontend/src/App.jsx`) | 3 | Render scannable QR SVG on Attendee tab and "Run 80k Agent Wave" button on Organizer tab. |
| **ISS-23** | **Technical Writer** | 📋 Open (`#51`) | Write Role-by-Role User Manuals (Attendee, Bartender, Organizer) (`docs/technical_writing/USER_AND_API_GUIDE.md`) | 3 | Step-by-step operational guide with screenshots and troubleshooting section. |

### Sprint 4: Heavy Extensions & Final Grading Deliverables (Weeks 9–12)

| ID | Role | Status | Title & Target Files | SP | PR Acceptance Criteria |
| :--- | :--- | :---: | :--- | :---: | :--- |
| **ISS-24** | **Backend Developer 2** | ✅ **DONE** (`#46`) | Integrate Real Uber H3 (`com.uber:h3`) Coordinate Indexing (`pom.xml`, `PulseVenueService.java`) | 5 | Convert raw `(lat, lng)` GPS points to Resolution-10 H3 hex indices. |
| **ISS-25** | **QA / Tester** | ✅ **DONE** | Execute 80,000-Agent Stress Benchmark (`TC-08`) & Publish QA Report (`docs/qa/TEST_PLAN.md`, `SimulatorBenchmarkTests.java`) | 5 | Verify 80,000-agent tick finishes in `<2000ms` with 0 ledger discrepancies; record latency table. |
| **ISS-26** | **UI Designer & BA** | 📋 Open (`#47`/`#51`) | Complete Requirements Traceability Matrix & UX Accessibility Audit (`docs/ba/`, `docs/ui/`) | 3 | Map every `FR-01`..`FR-10` to code class + test method; verify contrast ratios. |
| **ISS-27** | **Project Manager & Tech Writer** | 🟡 **IN PROGRESS** (`#51`/`#52`) | Final Release `v1.0.0`, Presentation Deck & Live Demo Script (`README.md`, `docs/technical_writing/`) | 3 | `release-publish` gate wired in `cd.yml`; tag `v1.0.0` once `#51` merges with green CI/CD. |
