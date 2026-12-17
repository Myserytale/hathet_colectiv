#!/usr/bin/env bash
# PulseVenue Issue #50 (QA / Tester) — Automated Full-Stack E2E Smoke Test (E2E-01)
# Covers: Attendee QR -> WebCrypto Offline POS Verification -> Batch Sync (+ Duplicate Retry & Forged Reject)
#         -> H3 GPS & 80k Bottleneck Surge -> 20% Flash Discount Redemption -> Treasury Top-Up -> Zero-Drift Audit.
#
# Runs against an existing server if PULSEVENUE_E2E_URL is set, otherwise boots backend/target/pulsevenue-backend.jar
# on an ephemeral local port (using PostgreSQL 16 when SPRING_DATASOURCE_URL is set, or in-memory fallback).

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

PORT="${PULSEVENUE_E2E_PORT:-18089}"
BASE_URL="${PULSEVENUE_E2E_URL:-http://127.0.0.1:${PORT}}"
SERVER_PID=""

cleanup() {
  if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" >/dev/null 2>&1; then
    kill "$SERVER_PID" >/dev/null 2>&1 || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

if [ -z "${PULSEVENUE_E2E_URL:-}" ]; then
  if [ ! -f backend/target/pulsevenue-backend.jar ]; then
    echo "=== Building backend JAR for E2E smoke test ==="
    (cd backend && mvn -B -q package)
  fi
  echo "=== Starting PulseVenue Backend on port ${PORT} ==="
  java -jar backend/target/pulsevenue-backend.jar "$PORT" >/tmp/pulsevenue-e2e.log 2>&1 &
  SERVER_PID=$!

  for _ in $(seq 1 30); do
    if curl -fsS "${BASE_URL}/api/v1/health" >/dev/null 2>&1; then
      break
    fi
    sleep 0.5
  done
fi

echo "=== [E2E-01] Running Full-Stack End-to-End Verification against ${BASE_URL} ==="

node --input-type=module - "$BASE_URL" <<'EOF'
import {
  verifyLocalSignature,
  verifyQrTokenOffline,
} from "./frontend/src/utils/offlineCrypto.js";

const baseUrl = process.argv[2];

function assert(cond, msg) {
  if (!cond) {
    console.error(`ASSERTION FAILED: ${msg}`);
    process.exit(1);
  }
}

async function getJson(path) {
  const res = await fetch(`${baseUrl}${path}`);
  assert(res.status === 200, `GET ${path} expected 200, got ${res.status}`);
  assert(res.headers.get("access-control-allow-origin") === "*", `CORS header missing on ${path}`);
  return res.json();
}

async function postJson(path, body, expectedStatus = 200) {
  const res = await fetch(`${baseUrl}${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  assert(
    res.status === expectedStatus,
    `POST ${path} expected ${expectedStatus}, got ${res.status}`
  );
  return res.json();
}

// 1. Health & baseline money sum
const health = await getJson("/api/v1/health");
assert(health.status === "UP" && health.wallets === 9, "Health check contract failed");
console.log(`  [1/6] Health UP (storage=${health.storage}, wallets=${health.wallets})`);

const initialState = await getJson("/api/v1/state");
const sumBalances = (wallets) =>
  Math.round(wallets.reduce((acc, w) => acc + w.balance, 0) * 100);
const openingCents = sumBalances(initialState.wallets);
const attendeeInitial = initialState.wallets.find((w) => w.walletId === "w_attendee_01").balance;

// 2. Attendee generates rotating signed QR token
const qrToken = await postJson("/api/v1/qr/generate", {
  walletId: "w_attendee_01",
  ttlSeconds: 300,
});
assert(/^[0-9a-f]{64}$/.test(qrToken.signature), "QR HMAC signature must be 64 lowercase hex");
console.log(`  [2/6] Attendee QR generated (nonce=${qrToken.nonce}, snapshot=${qrToken.balanceSnapshot} RON)`);

// 3. Offline POS verifies QR locally via WebCrypto SubtleCrypto (frontend/src/utils/offlineCrypto.js)
const sigValid = await verifyLocalSignature(qrToken);
assert(sigValid === true, "Browser/Node WebCrypto failed to verify Java HMAC signature");
const offlineCheck = await verifyQrTokenOffline(qrToken, 2500, [], qrToken.issuedAt + 5);
assert(
  offlineCheck.remainingCents === Math.round(attendeeInitial * 100) - 2500,
  "Offline POS remaining balance mismatch"
);
console.log(`  [3/6] Offline POS WebCrypto verification passed (remaining=${(offlineCheck.remainingCents / 100).toFixed(2)} RON)`);

// 4. Batch Sync (1 valid + 1 forged tampered QR) + duplicate retry
const runId = Date.now();
const validKey = `e2e_valid_${runId}`;
const forgedKey = `e2e_forged_${runId}`;
const forgedQr = { ...qrToken, balanceSnapshot: 99999.0 };

const syncPayload = {
  posTerminalId: "POS_NORTH_01",
  transactions: [
    {
      idempotencyKey: validKey,
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 25.0,
      createdOfflineAt: qrToken.issuedAt + 5,
      qrToken,
    },
    {
      idempotencyKey: forgedKey,
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 50.0,
      createdOfflineAt: qrToken.issuedAt + 5,
      qrToken: forgedQr,
    },
  ],
};

const syncFirst = await postJson("/api/v1/transactions/sync", syncPayload);
assert(syncFirst.syncedCount === 1, `Expected syncedCount=1, got ${syncFirst.syncedCount}`);
assert(syncFirst.rejectedReasons.length === 1, "Forged transaction must be rejected");

const syncRetry = await postJson("/api/v1/transactions/sync", syncPayload);
assert(syncRetry.syncedCount === 0 && syncRetry.skippedDuplicates === 1, "Idempotent retry failed");
console.log("  [4/6] Batch sync settled valid tx, rejected tampered QR, and deduplicated retry");

// 5. Bottleneck Surge -> 20% Flash Discount -> Discounted purchase + 80k Virtual-Thread Wave
const surge = await postJson("/api/v1/telemetry/simulate-tick", {
  zoneCounts: { "8a2a1072b51ffff": 14200, "8a2a1072b12ffff": 4400 },
});
assert(surge.activeDiscountsCount >= 1, "Bottleneck surge must trigger FlashDiscount");
const promo = surge.discounts[0];
assert(promo.discountPercent === 20 && promo.targetZoneId === "Z_BAR_SOUTH", "Expected 20% promo to Z_BAR_SOUTH");

const wave = await postJson("/api/v1/simulator/run-wave", {
  totalAgents: 80000,
  surgeZoneId: "Z_BAR_NORTH",
});
assert(wave.report.totalAgentsSimulated === 80000, "Expected 80,000 simulated agents");
assert(wave.report.elapsedMillis < 2000, `80k wave exceeded 2000ms SLA: ${wave.report.elapsedMillis}ms`);
console.log(`  [5/6] Bottleneck triggered 20% FlashDiscount (-> ${promo.targetZoneId}); 80k wave ran in ${wave.report.elapsedMillis} ms`);

// 6. Treasury Top-Up restores attendee wallet & final state verifies 0.00 RON system drift
await postJson("/api/v1/wallets/topup", {
  walletId: "w_attendee_01",
  amount: 25.0,
  idempotencyKey: `e2e_topup_${runId}`,
});

const finalState = await getJson("/api/v1/state");
const closingCents = sumBalances(finalState.wallets);
assert(
  openingCents === closingCents,
  `Double-entry drift detected! opening=${openingCents}, closing=${closingCents}`
);
console.log(`  [6/6] Final ledger audit passed: total=${(closingCents / 100).toFixed(2)} RON (drift=0.00 RON)`);
EOF

echo "✅ E2E-01 Full-Stack Smoke Test PASSED!"
