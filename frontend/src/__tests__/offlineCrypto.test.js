import { describe, expect, it } from "vitest";
import {
  canonicalPayload,
  checkLocalPayment,
  formatMoney,
  moneyToCents,
  parseAmountCents,
  parseQrToken,
  verifyLocalSignature,
  verifyQrTokenOffline,
} from "../utils/offlineCrypto.js";
import { GOLDEN_TIMESTAMP, signTestQrToken } from "./testHelpers.js";

describe("offlineCrypto — ADR-001 WebCrypto & Local Payment Rules (FE-01..FE-05)", () => {
  it("FE-01: formats ADR-001 dot-decimal canonical payload and verifies the Java golden HMAC vector", async () => {
    const goldenToken = {
      walletId: "w_attendee_01",
      ownerName: "Alex Popescu (Attendee)",
      balanceSnapshot: 180.0,
      currency: "RON",
      nonce: "abcd1234",
      issuedAt: GOLDEN_TIMESTAMP,
      expiresAt: GOLDEN_TIMESTAMP + 300,
      signature: "5d5129e9524c700f85adf09cd669b35aaae6da5d621c55f405bede5d0fb50119",
    };

    expect(canonicalPayload(goldenToken)).toBe(
      "w_attendee_01|180.00|RON|abcd1234|1762250000|1762250300"
    );
    await expect(verifyLocalSignature(goldenToken)).resolves.toBe(true);

    const payment = await verifyQrTokenOffline(
      goldenToken,
      2550,
      [],
      GOLDEN_TIMESTAMP + 15
    );
    expect(payment).toEqual({
      localSpentCents: 0,
      remainingCents: 15450,
    });
  });

  it("FE-02: rejects tampered balanceSnapshot, tampered expiresAt, and malformed QR JSON", async () => {
    const valid = await signTestQrToken();
    const tamperedBalance = { ...valid, balanceSnapshot: 9999.0 };
    const tamperedExpiry = { ...valid, expiresAt: valid.expiresAt + 3600 };

    await expect(verifyLocalSignature(tamperedBalance)).resolves.toBe(false);
    await expect(
      verifyQrTokenOffline(tamperedBalance, 1000, [], GOLDEN_TIMESTAMP + 5)
    ).rejects.toThrow(/Invalid HMAC signature/i);

    await expect(
      verifyQrTokenOffline(tamperedExpiry, 1000, [], GOLDEN_TIMESTAMP + 5)
    ).rejects.toThrow(/Invalid HMAC signature/i);

    expect(() => parseQrToken("{not-valid-json")).toThrow(/valid JSON/i);
    expect(() =>
      parseQrToken({ ...valid, walletId: "bad|pipe" })
    ).toThrow(/missing or invalid fields/i);
  });

  it("FE-03: enforces exact expiration boundary (== valid, +1s expired) and future clock-skew check", async () => {
    const token = await signTestQrToken({
      issuedAt: GOLDEN_TIMESTAMP,
      expiresAt: GOLDEN_TIMESTAMP + 60,
    });

    const onBoundary = await verifyQrTokenOffline(
      token,
      1000,
      [],
      GOLDEN_TIMESTAMP + 60
    );
    expect(onBoundary.remainingCents).toBe(17000);

    await expect(
      verifyQrTokenOffline(token, 1000, [], GOLDEN_TIMESTAMP + 61)
    ).rejects.toThrow(/Token expired/i);

    await expect(
      verifyQrTokenOffline(token, 1000, [], GOLDEN_TIMESTAMP - 61)
    ).rejects.toThrow(/future/i);
  });

  it("FE-04: blocks local nonce replay across PENDING_SYNC, SYNCED, and DISMISSED transactions", async () => {
    const token = await signTestQrToken({ nonce: "replay99" });

    for (const status of ["PENDING_SYNC", "SYNCED", "DISMISSED"]) {
      const history = [
        {
          idempotencyKey: `tx_${status}`,
          debitWalletId: "w_attendee_01",
          amount: 10.0,
          status,
          tokenNonce: "replay99",
          confirmedAt: GOLDEN_TIMESTAMP + 10,
        },
      ];
      expect(() =>
        checkLocalPayment(token, 1000, history, GOLDEN_TIMESTAMP + 20)
      ).toThrow(/already been used locally/i);
    }
  });

  it("FE-05: reserves PENDING_SYNC and REJECTED local spends against snapshot and parses comma/dot amounts", async () => {
    const token = await signTestQrToken({
      nonce: "fresh_nonce",
      balanceSnapshot: 100.0,
    });

    const localHistory = [
      {
        idempotencyKey: "tx_p1",
        debitWalletId: "w_attendee_01",
        amount: 45.0,
        status: "PENDING_SYNC",
        tokenNonce: "older_1",
      },
      {
        idempotencyKey: "tx_r1",
        debitWalletId: "w_attendee_01",
        amount: 30.0,
        status: "REJECTED",
        tokenNonce: "older_2",
      },
      {
        idempotencyKey: "tx_d1",
        debitWalletId: "w_attendee_01",
        amount: 20.0,
        status: "DISMISSED",
        tokenNonce: "older_3",
      },
    ];

    // 100.00 - (45.00 pending + 30.00 rejected) = 25.00 available (dismissed no longer reserves funds)
    expect(() =>
      checkLocalPayment(token, 2501, localHistory, GOLDEN_TIMESTAMP + 10)
    ).toThrow(/Insufficient balance\. Available: 25\.00 RON/i);

    const exact = checkLocalPayment(
      token,
      2500,
      localHistory,
      GOLDEN_TIMESTAMP + 10
    );
    expect(exact).toEqual({
      localSpentCents: 7500,
      remainingCents: 0,
    });

    expect(parseAmountCents("25,50")).toBe(2550);
    expect(parseAmountCents("25.50")).toBe(2550);
    expect(parseAmountCents("12.345")).toBeNull();
    expect(moneyToCents(19.99)).toBe(1999);
    expect(formatMoney(1999)).toBe("19.99");
  });
});
