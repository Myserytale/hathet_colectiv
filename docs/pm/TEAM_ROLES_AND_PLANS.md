# Team Roles, PR Workflow & Implementation Plans (Java 21 + React + PostgreSQL)

**Merged on `main`:** Database Phase 2 (`#49` / PR #53), Backend Phase 2 (`#46` / PR #55), Phase 1 Foundations (`ISS-01`..`ISS-03`, `ISS-05`..`ISS-08`, `ISS-10`..`ISS-15`, `ISS-17`, `ISS-19`, `ISS-25`)  
**Team Size:** 7 Members covering 9 Role Areas (Consolidated Phase 2 Issues `#46`–`#52`)

---

## 1. Role Allocation Across the 7 Team Members

| Member Slot | Primary Role | Secondary / Paired Role | Phase 2 Issue & Status | Directories Owned for Pull Requests |
| :--- | :--- | :--- | :---: | :--- |
| **Member 1 (You)** | **Project Manager & DevOps** | **Software Architect** | 🟡 **`#52` In Progress** (`v1.0.0` tag pending `#47/#48/#50/#51`) | `.github/`, `backend/config/`, `backend/Dockerfile`, `docker-compose.yml`, `frontend/eslint.config.js`, `docs/pm/`, `docs/architecture/`, `scripts/` |
| **Member 2** | **Backend Developer 1** | *(Crypto QR & Ledger Sync)* | ✅ **Done (`#46` / PR #55)** | `backend/src/main/java/com/pulsevenue/service/`, `store/`, `PulseVenueApplication.java` |
| **Member 3** | **Backend Developer 2** | *(H3 Telemetry & 80k Simulator)* | ✅ **Done (`#46` / PR #55)** | `backend/src/main/java/com/pulsevenue/simulator/`, `service/`, `backend/pom.xml` |
| **Member 4** | **Database Engineer** | *(PostgreSQL Schema & Views)* | ✅ **Done (`#49` / PR #53)** | `database/` |
| **Member 5** | **Frontend Developer 1 & 2** | *(Attendee/Organizer & Offline POS)* | 📋 **Open (`#47`, `#48`)** | `frontend/src/components/`, `frontend/src/App.jsx` |
| **Member 6** | **UI Designer** | **Business Analyst (BA)** | 📋 **Open (`#47` UX, `#51` RTM)** | `docs/ui/`, `docs/ba/`, `frontend/src/styles.css` |
| **Member 7** | **QA / Tester** | **Technical Writer** | 📋 **Open (`#50`, `#51`)** | `backend/src/test/`, `docs/qa/`, `docs/technical_writing/`, `README.md` |

---

## 2. Git & Pull Request Workflow for the Team

1. **Pick an Open Phase 2 Issue** (`#47`, `#48`, `#50`, `#51`) from `docs/pm/ISSUES_BACKLOG.md` or GitHub Issues.
2. **Create a Feature Branch** from up-to-date `main`:
   ```bash
   git checkout main && git pull origin main
   git checkout -b feat/ISS-XX-short-name
   ```
3. **Implement only the scoped task** in your assigned directory, following the REST contracts in `docs/architecture/ARCHITECTURE.md`.
4. **Run local verification checks** before pushing:
   - Full Backend Static Analysis (`Checkstyle` + `SpotBugs`), Maven Build, QA Suite (`17` tests), ESLint & Docs Check:
     ```bash
     bash scripts/verify_skeleton.sh
     ```
   - Frontend ESLint & Production Bundle:
     ```bash
     cd frontend && npm ci && npm run lint && npm run build
     ```
   - Full Docker Stack E2E + PostgreSQL Ledger Reconciliation (`v_ledger_reconciliation`):
     ```bash
     bash scripts/demo.sh up && bash scripts/demo.sh smoke && bash scripts/demo.sh down
     ```
5. **Open a Pull Request** against `main` using `.github/PULL_REQUEST_TEMPLATE.md` and link `Closes #XX`.
6. **CI/CD Gate:** GitHub Actions (`.github/workflows/ci.yml`) runs Maven `package` + Checkstyle + SpotBugs + `PulseVenueTest`, Frontend `npm run lint` + `npm run build`, PostgreSQL `schema.sql` / `seed.sql` / `verify_db.sql`, and `scripts/verify_skeleton.sh`. On `main` and `v*.*.*` tags, `.github/workflows/cd.yml` executes the full Docker Compose E2E smoke + backend restart persistence check.

---

## 3. Implementation Status & Remaining Plans by Role

### Role A: Backend Developers (Java 21) — `#46` ✅ Merged (`PR #55`)
- Completed `Store`, `JdbcStore` (PostgreSQL 16 ACID settlement), and `InMemoryStore` (test fallback).
- Resolved `ADR-001` (`Locale.US` dot decimals + Node/WebCrypto golden vector `B-01`), replaced regex JSON parsing with Jackson 2.18, added CORS preflight + `400`/`404`/`405`/`409`/`413`/`500` error handling, and added `/api/v1/wallets/topup`, `/api/v1/telemetry/gps` (`com.uber:h3` 4.5.1), and `/api/v1/simulator/run-wave` (80k Java 21 virtual threads).

### Role B: Database Engineer (PostgreSQL 16) — `#49` ✅ Merged (`PR #53`)
- Completed `database/schema.sql`, `database/seed.sql` (9 wallets including `w_organizer` treasury, 6 resolution-10 H3 zones), 7 indexes (`idx_ledger_debit_created`, `idx_ledger_credit_created`, `idx_ledger_pos_synced`, `idx_ledger_synced`, `idx_zones_h3_index`, `idx_zones_status`, `idx_discounts_active_target`), reconciliation views (`v_wallet_reconciliation`, `v_ledger_reconciliation`, `v_zone_occupancy`), `database/verify_db.sql` (13 checks), and `database/ER_DIAGRAM.md` with 200k-row `EXPLAIN ANALYZE` plans.

### Role C: Frontend Developers (React 18 + Vite) — `#47` & `#48` 📋 Open
- **Phase 1 MVP Done:** `AttendeeWallet.jsx`, `BartenderPos.jsx`, and `OrganizerDashboard.jsx` are wired into the 3-tab shell (`App.jsx`) with `QRCodeSVG`.
- **Remaining in `#47` (Frontend 1 & UI):** Multi-wallet selector + top-up UI + live flash promo banner on Attendee tab, 6-zone Organizer grid + `POST /api/v1/simulator/run-wave` trigger, responsive & WCAG contrast polish.
- **Remaining in `#48` (Frontend 2 POS):** Browser `SubtleCrypto` offline HMAC-SHA256 verification matching `ADR-001`, camera QR scanner + manual paste fallback, quick keypad, resilient partial-rejection batch sync handling.

### Role D & E: UI Designer & Business Analyst — `#47` & `#51` 📋 Open
- **Done:** `FR-01`..`FR-10`, `NFR-01`..`NFR-05`, UML Use Case & Activity diagrams (`docs/ba/REQUIREMENTS_AND_USE_CASES.md`), and Design Foundations (`docs/ui/ISS-07_DESIGN_FOUNDATIONS.md`).
- **Remaining:** Complete Requirements Traceability Matrix in `docs/ba/REQUIREMENTS_AND_USE_CASES.md` (`#51`) and final responsive/contrast audit (`#47`).

### Role F: QA / Tester — `#50` 📋 Open
- **Done:** `TC-01`..`TC-10` + `B-01`..`B-06` (`17/17` passing in `PulseVenueTest.java`).
- **Remaining in `#50`:** Full-stack HTTP + PostgreSQL persistence tests, frontend component/E2E tests, and updated Phase 2 QA report in `docs/qa/TEST_PLAN.md`.

### Role G: Technical Writer — `#51` 📋 Open
- **Remaining in `#51`:** Update `docs/technical_writing/USER_AND_API_GUIDE.md` and `README.md` with verified Phase 2 setup/env vars/`curl` examples, persona user manuals with screenshots, 5-minute defense script, and `v1.0.0` release notes.

### Role H: PM / DevOps / Software Architect — `#52` 🟡 PR Ready (`v1.0.0` tag pending `#47/#48/#50/#51`)
- Configured Checkstyle + SpotBugs (`backend/pom.xml`, `backend/config/`), Frontend ESLint (`frontend/eslint.config.js`), non-root glibc `backend/Dockerfile`, `docker-compose.yml` (`pgdata` volume + `PULSEVENUE_HMAC_SECRET`), `scripts/verify_skeleton.sh`, `scripts/demo.sh`, CI/CD workflows (`.github/workflows/ci.yml`, `cd.yml`, `seed_issues.yml`), and `docs/architecture/ARCHITECTURE.md` (`ADR-004`, Cloud Architecture diagram, Phase 2 REST contracts).
- **Final Release Gate:** Tag `v1.0.0` once `#47`, `#48`, `#50`, and `#51` are merged and CI/CD is green.
