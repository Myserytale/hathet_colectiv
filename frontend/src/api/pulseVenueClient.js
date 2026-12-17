async function request(endpoint, body) {
  const response = await fetch(`/api/v1${endpoint}`, {
    method: body === undefined ? "GET" : "POST",
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(60000),
  });

  const data = await response.json();

  if (!response.ok) {
    throw new Error(data.error || `HTTP ${response.status}`);
  }

  return data;
}

export const pulseVenueClient = {
  getState: () => request("/state"),

  generateQr: (walletId, ttlSeconds = 60) =>
    request("/qr/generate", { walletId, ttlSeconds }),

  topUp: (walletId, amount, idempotencyKey) =>
    request("/wallets/topup", { walletId, amount, idempotencyKey }),

  simulateTick: (zoneCounts) =>
    request("/telemetry/simulate-tick", { zoneCounts }),

  runWave: (totalAgents, surgeZoneId) =>
    request("/simulator/run-wave", { totalAgents, surgeZoneId }),
};