const DEMO_SECRET = "pulsevenue-offline-signing-secret-2026";
export const GOLDEN_TIMESTAMP = 1762250000;

export async function signTestQrToken(overrides = {}) {
  const base = {
    walletId: "w_attendee_01",
    ownerName: "Alex Popescu (Attendee)",
    balanceSnapshot: 180.0,
    currency: "RON",
    nonce: "abcd1234",
    issuedAt: GOLDEN_TIMESTAMP,
    expiresAt: GOLDEN_TIMESTAMP + 300,
    ...overrides,
  };
  const payload = [
    base.walletId,
    base.balanceSnapshot.toFixed(2),
    base.currency,
    base.nonce,
    base.issuedAt,
    base.expiresAt,
  ].join("|");

  const key = await globalThis.crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(DEMO_SECRET),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const digest = await globalThis.crypto.subtle.sign(
    "HMAC",
    key,
    new TextEncoder().encode(payload)
  );
  const signature = Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  return { ...base, signature };
}
