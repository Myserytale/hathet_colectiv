#!/usr/bin/env bash
# Script for Project Manager / GitHub Actions to sync the consolidated Phase 2 issues on GitHub idempotently.
# Usage: bash scripts/create_github_issues.sh [--dry-run]
set -euo pipefail

DRY_RUN=false
if [ "${1:-}" = "--dry-run" ]; then
  DRY_RUN=true
fi

if ! command -v gh &>/dev/null; then
  echo "Error: GitHub CLI ('gh') is not installed." >&2
  exit 1
fi

existing_titles="$(gh issue list --limit 200 --state all --json title --jq '.[].title' || true)"

create_issue() {
  local match_prefix="$1"
  local title="$2"
  local labels="$3"
  local body="$4"
  if printf '%s\n' "$existing_titles" | grep -Fq "$match_prefix"; then
    echo "Skipping $match_prefix (already exists)"
    return 0
  fi
  if [ "$DRY_RUN" = true ]; then
    echo "[dry-run] Would create GitHub Issue: $title"
    return 0
  fi
  echo "Creating GitHub Issue: $title"
  gh issue create --title "$title" --label "$labels" --body "$body"
}

create_issue "[Phase 2] [Backend]" \
  "[Phase 2] [Backend] Full Backend Productionization: PostgreSQL Persistence, Complete v1 REST API, Crypto Hardening, Real Uber H3 & 80k Simulator" \
  "backend,enhancement,java,phase-2" \
  "### Role: Backend Developers (Java 21)
- **Owned Files:** \`backend/pom.xml\`, \`backend/src/main/java/com/pulsevenue/**\`
- **Scope:** Wire PostgreSQL 16 persistence (\`JdbcStore\`), fix ADR-001 \`Locale.US\`, replace regex JSON with Jackson, expose full \`/api/v1/*\` contracts, integrate \`com.uber:h3\`, and run 80k-agent virtual-thread simulations."

create_issue "[Phase 2] [Frontend 1]" \
  "[Phase 2] [Frontend 1] Attendee Wallet, Organizer H3 Control Room, Live API Integration & UI/UX Polish" \
  "accessibility,enhancement,frontend,javascript,phase-2,ui-ux" \
  "### Role: Frontend Developer 1 & UI Designer
- **Owned Files:** \`frontend/src/App.jsx\`, \`frontend/src/components/AttendeeWallet.jsx\`, \`frontend/src/components/OrganizerDashboard.jsx\`, \`frontend/src/styles.css\`, \`docs/ui/\`
- **Scope:** Multi-wallet selector, top-up flow, flash discount banner, 6-zone Organizer H3 control room, 80k wave trigger, and responsive WCAG polish."

create_issue "[Phase 2] [Frontend 2]" \
  "[Phase 2] [Frontend 2] Bartender Offline-First Tablet POS: True Offline Crypto, Camera QR Scanner, Quick Keypad & Resilient Sync" \
  "accessibility,enhancement,frontend,javascript,phase-2" \
  "### Role: Frontend Developer 2 (POS)
- **Owned Files:** \`frontend/src/components/BartenderPos.jsx\`
- **Scope:** True browser \`SubtleCrypto\` HMAC-SHA256 verification (ADR-001), camera QR scanner + paste fallback, quick keypad, and resilient partial-rejection batch sync."

create_issue "[Phase 2] [Database]" \
  "[Phase 2] [Database] Complete PostgreSQL Schema, Realistic Seed Data, Performance Indexes, Reconciliation Views & ER Diagram" \
  "database,enhancement,phase-2" \
  "### Role: Database Engineer (PostgreSQL 16)
- **Owned Files:** \`database/schema.sql\`, \`database/seed.sql\`, \`database/verify_db.sql\`, \`database/ER_DIAGRAM.md\`
- **Scope:** Finalize constraints, 7 composite/unique indexes, \`v_wallet_reconciliation\` / \`v_ledger_reconciliation\` / \`v_zone_occupancy\` views, automated invariant verification, and 200k-row \`EXPLAIN ANALYZE\` plans."

create_issue "[Phase 2] [QA / Testing]" \
  "[Phase 2] [QA / Testing] Full-Stack API Integration Tests, PostgreSQL & Crypto Security Suite, Frontend/E2E Tests & Final QA Report" \
  "enhancement,phase-2,qa" \
  "### Role: QA / Tester
- **Owned Files:** \`backend/src/test/**\`, \`docs/qa/TEST_PLAN.md\`
- **Scope:** Full-stack API integration & PostgreSQL persistence tests, cross-platform Java/WebCrypto test vector, frontend/E2E verification, and Phase 2 QA report."

create_issue "[Phase 2] [Docs / BA & Technical Writing]" \
  "[Phase 2] [Docs / BA & Technical Writing] Complete API Reference, Role User Manuals, Requirements Traceability Matrix & Defense Demo Kit" \
  "documentation,phase-2" \
  "### Role: Business Analyst & Technical Writer
- **Owned Files:** \`docs/technical_writing/USER_AND_API_GUIDE.md\`, \`docs/ba/REQUIREMENTS_AND_USE_CASES.md\`, \`README.md\`
- **Scope:** Verified Phase 2 setup/API reference, role manuals with screenshots, full Requirements Traceability Matrix (\`FR-01\`..\`FR-10\`, \`NFR-01\`..\`NFR-05\`), and 5-minute defense walkthrough + \`v1.0.0\` release notes."

create_issue "[Phase 2] [DevOps & Architecture]" \
  "[Phase 2] [DevOps & Architecture] CI/CD Static Code Analysis, Maven/Docker Pipeline Upgrade, ADR-004 Concurrency & Cloud Architecture, and v1.0.0 Release" \
  "devops,docker,enhancement,github_actions,phase-2" \
  "### Role: Project Manager / DevOps / Software Architect
- **Owned Files:** \`.github/workflows/\`, \`backend/config/\`, \`backend/Dockerfile\`, \`docker-compose.yml\`, \`docs/architecture/ARCHITECTURE.md\`, \`docs/pm/\`, \`scripts/\`
- **Scope:** Checkstyle + SpotBugs + ESLint + \`verify_db.sql\` in CI, upgraded Docker/Maven/CD smoke & persistence checks, Cloud Deployment diagram & ADR-004, synced PM docs, and \`v1.0.0\` release gate."

echo "✅ All consolidated Phase 2 GitHub issues synced!"
