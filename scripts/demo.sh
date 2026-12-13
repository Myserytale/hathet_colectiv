#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

BASE_URL="${PULSEVENUE_URL:-http://localhost:3000}"

require_docker() {
  if ! docker info >/dev/null 2>&1; then
    echo "Error: Docker daemon is not running. Start Docker Desktop / dockerd first." >&2
    exit 1
  fi
}

extract_json_string() {
  local json="$1"
  local key="$2"
  printf '%s' "$json" | sed -n "s/.*\"${key}\":\"\([^\"]*\)\".*/\1/p"
}

extract_json_number() {
  local json="$1"
  local key="$2"
  printf '%s' "$json" | sed -n "s/.*\"${key}\":\([0-9.]*\).*/\1/p"
}

assert_contains() {
  local haystack="$1"
  local needle="$2"
  local label="$3"
  if ! printf '%s' "$haystack" | grep -Fq "$needle"; then
    echo "ASSERTION FAILED [$label]: expected output to contain '$needle'" >&2
    echo "Actual output: $haystack" >&2
    exit 1
  fi
}

cmd_up() {
  require_docker
  echo "=== Building & Starting PulseVenue Demo Stack (Postgres + Java 21 + React Nginx) ==="
  docker compose up -d --build --wait

  echo ""
  echo "=== Container Status ==="
  docker compose ps

  echo ""
  echo "=== Smoke Check via Nginx Proxy ($BASE_URL/api/v1/health) ==="
  curl -fsS "$BASE_URL/api/v1/health"
  echo ""

  echo ""
  echo "=================================================================="
  echo "  PulseVenue Docker Demo Stack is READY"
  echo "=================================================================="
  echo "  Frontend (Nginx + API Proxy):  $BASE_URL"
  echo "  Backend API Direct:            http://localhost:8080/api/v1/health"
  echo "  PostgreSQL 16:                 localhost:5432 (db/user: pulsevenue)"
  echo ""
  echo "  Useful presentation commands:"
  echo "    bash scripts/demo.sh smoke   # Run full live API + DB + 80k sim walkthrough"
  echo "    bash scripts/demo.sh sim     # Run 80,000-agent simulator inside Docker"
  echo "    bash scripts/demo.sh logs    # Follow live container logs"
  echo "    bash scripts/demo.sh down    # Stop containers & reset demo data"
  echo "=================================================================="
}

cmd_sim() {
  require_docker
  echo "=== Running 80,000-Agent Simulator inside pulsevenue-backend ==="
  docker compose exec -T backend java -cp /app/app.jar com.pulsevenue.simulator.SimulatorTest
}

cmd_smoke() {
  require_docker
  echo "=== 1. Health & Initial State ($BASE_URL) ==="
  local health_json state_json
  health_json="$(curl -fsS "$BASE_URL/api/v1/health")"
  echo "$health_json"
  assert_contains "$health_json" '"status":"UP"' "health status"
  assert_contains "$health_json" '"storage":"postgresql"' "health storage mode"

  state_json="$(curl -fsS "$BASE_URL/api/v1/state")"
  echo "$state_json"
  assert_contains "$state_json" '"wallets"' "state wallets"
  assert_contains "$state_json" '"zones"' "state zones"
  assert_contains "$state_json" '"recentLedger"' "state recentLedger"
  assert_contains "$state_json" '"totalAttendeesTracked"' "state totalAttendeesTracked"

  echo ""
  echo "=== 2. Generate Signed Rotating QR Token (POST /api/v1/qr/generate) ==="
  local qr_json
  qr_json="$(curl -fsS -X POST "$BASE_URL/api/v1/qr/generate" \
    -H "Content-Type: application/json" \
    -d '{"walletId":"w_attendee_01","ttlSeconds":300}')"
  echo "$qr_json"
  assert_contains "$qr_json" '"signature":"' "qr signature"

  local nonce issued_at expires_at balance_snapshot signature
  nonce="$(extract_json_string "$qr_json" "nonce")"
  issued_at="$(extract_json_number "$qr_json" "issuedAt")"
  expires_at="$(extract_json_number "$qr_json" "expiresAt")"
  balance_snapshot="$(extract_json_number "$qr_json" "balanceSnapshot")"
  signature="$(extract_json_string "$qr_json" "signature")"

  echo ""
  echo "=== 3. Verify QR Offline at Bartender POS (POST /api/v1/qr/verify-offline) ==="
  local verify_json
  verify_json="$(curl -fsS -X POST "$BASE_URL/api/v1/qr/verify-offline" \
    -H "Content-Type: application/json" \
    -d "{\"walletId\":\"w_attendee_01\",\"ownerName\":\"Alex Popescu (Attendee)\",\"balanceSnapshot\":${balance_snapshot},\"currency\":\"RON\",\"nonce\":\"${nonce}\",\"issuedAt\":${issued_at},\"expiresAt\":${expires_at},\"signature\":\"${signature}\",\"orderAmount\":25.00,\"localAlreadySpent\":0.00}")"
  echo "$verify_json"
  assert_contains "$verify_json" '"valid":true' "offline qr verification"

  echo ""
  echo "=== 4. Sync Offline Batch & Prove Idempotency (POST /api/v1/transactions/sync) ==="
  local ts idem_key sync_payload sync_first sync_retry
  ts="$(date +%s)"
  idem_key="tx_demo_${ts}_001"
  sync_payload="{\"posTerminalId\":\"POS_BAR_NORTH_01\",\"transactions\":[{\"idempotencyKey\":\"${idem_key}\",\"debitWalletId\":\"w_attendee_01\",\"creditWalletId\":\"w_bar_north\",\"amount\":25.00,\"createdOfflineAt\":${issued_at},\"qrToken\":${qr_json}}]}"
  echo "First upload (expect syncedCount: 1):"
  sync_first="$(curl -fsS -X POST "$BASE_URL/api/v1/transactions/sync" -H "Content-Type: application/json" -d "$sync_payload")"
  echo "$sync_first"
  assert_contains "$sync_first" '"syncedCount":1' "first batch sync"
  assert_contains "$sync_first" '"skippedDuplicates":0' "first batch sync duplicates"

  echo "Retry upload with same idempotencyKey (expect skippedDuplicates: 1):"
  sync_retry="$(curl -fsS -X POST "$BASE_URL/api/v1/transactions/sync" -H "Content-Type: application/json" -d "$sync_payload")"
  echo "$sync_retry"
  assert_contains "$sync_retry" '"syncedCount":0' "retry batch sync"
  assert_contains "$sync_retry" '"skippedDuplicates":1' "retry batch skippedDuplicates"

  echo ""
  echo "=== 5. Idempotent Wallet Top-Up from Treasury (POST /api/v1/wallets/topup) ==="
  local topup_key topup_payload topup_first topup_retry bal_first bal_retry
  topup_key="topup_demo_${ts}_001"
  topup_payload="{\"walletId\":\"w_attendee_01\",\"amount\":25.00,\"idempotencyKey\":\"${topup_key}\"}"
  topup_first="$(curl -fsS -X POST "$BASE_URL/api/v1/wallets/topup" -H "Content-Type: application/json" -d "$topup_payload")"
  echo "First top-up: $topup_first"
  assert_contains "$topup_first" '"walletId":"w_attendee_01"' "topup walletId"
  topup_retry="$(curl -fsS -X POST "$BASE_URL/api/v1/wallets/topup" -H "Content-Type: application/json" -d "$topup_payload")"
  echo "Retry top-up: $topup_retry"
  bal_first="$(extract_json_number "$topup_first" "balance")"
  bal_retry="$(extract_json_number "$topup_retry" "balance")"
  if [ "$bal_first" != "$bal_retry" ] || [ -z "$bal_first" ]; then
    echo "ASSERTION FAILED [topup idempotency]: balances differed ($bal_first vs $bal_retry)" >&2
    exit 1
  fi

  echo ""
  echo "=== 6. Native Uber H3 GPS Ingestion (POST /api/v1/telemetry/gps) ==="
  local gps_json
  gps_json="$(curl -fsS -X POST "$BASE_URL/api/v1/telemetry/gps" \
    -H "Content-Type: application/json" \
    -d '{"points":[{"lat":44.4268,"lng":26.1025}]}')"
  echo "$gps_json"
  assert_contains "$gps_json" '"unmappedPoints":1' "H3 native GPS check"

  echo ""
  echo "=== 7. Trigger H3 Crowd Bottleneck & Flash Discount (POST /api/v1/telemetry/simulate-tick) ==="
  local tick_json
  tick_json="$(curl -fsS -X POST "$BASE_URL/api/v1/telemetry/simulate-tick" \
    -H "Content-Type: application/json" \
    -d '{"zoneCounts":{"8a2a1072b51ffff":14000}}')"
  echo "$tick_json"
  assert_contains "$tick_json" '"status":"processed"' "simulate-tick status"
  assert_contains "$tick_json" '"activeDiscountsCount":1' "simulate-tick discount"

  echo ""
  echo "=== 8. Trigger 80,000-Agent Surge Wave via HTTP (POST /api/v1/simulator/run-wave) ==="
  local wave_json
  wave_json="$(curl -fsS -X POST "$BASE_URL/api/v1/simulator/run-wave" \
    -H "Content-Type: application/json" \
    -d '{"totalAgents":80000,"surgeZoneId":"Z_BAR_NORTH"}')"
  echo "$wave_json"
  assert_contains "$wave_json" '"totalAgentsSimulated":80000' "run-wave 80k agents"
  assert_contains "$wave_json" '"bottlenecksTriggered"' "run-wave bottlenecks"
  assert_contains "$wave_json" '"zones"' "run-wave zones"

  echo ""
  echo "=== 9. Run Standalone 80,000-Agent Simulator CLI inside Docker ==="
  cmd_sim

  echo ""
  echo "=== 10. Verify Real PostgreSQL 16 Ledger Persistence & Zero-Drift Reconciliation ==="
  local synced_row_count total_entries recon_row
  synced_row_count="$(docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -tAc \
    "SELECT COUNT(*) FROM ledger_entries WHERE idempotency_key = '${idem_key}';")"
  if [ "$synced_row_count" != "1" ]; then
    echo "ASSERTION FAILED [postgres ledger_entries]: expected 1 row for ${idem_key}, got '${synced_row_count}'" >&2
    exit 1
  fi

  total_entries="$(docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -tAc \
    "SELECT COUNT(*) FROM ledger_entries;")"
  if [ "${total_entries:-0}" -lt 2 ]; then
    echo "ASSERTION FAILED [postgres ledger_entries]: expected >= 2 rows, got '${total_entries}'" >&2
    exit 1
  fi

  recon_row="$(docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -tAc \
    "SELECT entry_count || '|' || net_drift || '|' || balance_drift || '|' || wallets_out_of_balance FROM v_ledger_reconciliation;")"
  echo "v_ledger_reconciliation (entries|net_drift|balance_drift|out_of_balance): $recon_row"
  assert_contains "$recon_row" "|0.00|0.00|0" "zero-drift ledger reconciliation"

  docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -c \
    "SELECT wallet_id, owner_name, balance, currency FROM wallets ORDER BY wallet_id;"
  docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -c \
    "SELECT * FROM v_ledger_reconciliation;"
  docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -c \
    "SELECT entry_id, idempotency_key, debit_wallet_id, credit_wallet_id, amount, pos_terminal_id FROM ledger_entries ORDER BY entry_id DESC LIMIT 5;"
  docker compose exec -T postgres psql -U pulsevenue -d pulsevenue -c \
    "SELECT zone_id, status, occupancy_ratio, active_discount_id FROM v_zone_occupancy ORDER BY zone_id;"
}

cmd_logs() {
  require_docker
  docker compose logs -f
}

cmd_down() {
  require_docker
  echo "=== Stopping & Resetting PulseVenue Demo Stack ==="
  docker compose down -v
}

case "${1:-up}" in
  up)    cmd_up ;;
  sim)   cmd_sim ;;
  smoke) cmd_smoke ;;
  logs)  cmd_logs ;;
  down)  cmd_down ;;
  *)
    echo "Usage: bash scripts/demo.sh [up|smoke|sim|logs|down]" >&2
    exit 1
    ;;
esac
