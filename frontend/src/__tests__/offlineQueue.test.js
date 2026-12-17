import { describe, expect, it } from "vitest";
import {
  applySyncResult,
  dismissRejectedTransaction,
  enqueueTransaction,
  getStorageMode,
  getTransactions,
  interpretSyncResult,
  retryRejectedTransaction,
  toSyncTransaction,
} from "../utils/offlineQueue.js";
import { nowSeconds } from "../utils/offlineCrypto.js";
import { signTestQrToken } from "./testHelpers.js";

describe("offlineQueue — IndexedDB Persistence, Batch Sync & Legacy Migration (FE-06..FE-09)", () => {
  it("FE-06: persists queued offline payments in IndexedDB and guards against duplicate keys & nonce reuse", async () => {
    const now = nowSeconds();
    const token1 = await signTestQrToken({
      nonce: "q_nonce_01",
      issuedAt: now - 5,
      expiresAt: now + 300,
    });

    const mode = await getStorageMode();
    expect(mode).toBe("indexedDB");

    const rows = await enqueueTransaction({
      idempotencyKey: "pos_tx_001",
      posTerminalId: "POS_NORTH_01",
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 25.0,
      qrToken: token1,
      verification: "LOCAL_HMAC",
    });

    expect(rows).toHaveLength(1);
    expect(rows[0].status).toBe("PENDING_SYNC");
    expect(rows[0].tokenNonce).toBe("q_nonce_01");

    const reloaded = await getTransactions();
    expect(reloaded).toHaveLength(1);
    expect(toSyncTransaction(reloaded[0])).toEqual({
      idempotencyKey: "pos_tx_001",
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 25.0,
      qrToken: token1,
      createdOfflineAt: reloaded[0].createdOfflineAt,
    });

    // Duplicate idempotencyKey rejected
    const token2 = await signTestQrToken({
      nonce: "q_nonce_02",
      issuedAt: now - 5,
      expiresAt: now + 300,
    });
    await expect(
      enqueueTransaction({
        idempotencyKey: "pos_tx_001",
        posTerminalId: "POS_NORTH_01",
        debitWalletId: "w_attendee_01",
        creditWalletId: "w_bar_north",
        amount: 10.0,
        qrToken: token2,
      })
    ).rejects.toThrow(/Duplicate transaction identifier/i);

    // Same QR nonce replay rejected
    await expect(
      enqueueTransaction({
        idempotencyKey: "pos_tx_002",
        posTerminalId: "POS_NORTH_01",
        debitWalletId: "w_attendee_01",
        creditWalletId: "w_bar_north",
        amount: 10.0,
        qrToken: token1,
      })
    ).rejects.toThrow(/already been used locally/i);
  });

  it("FE-07: applies partial-rejection sync responses cleanly without losing rejected transactions", async () => {
    const now = nowSeconds();
    const tokenOk = await signTestQrToken({
      nonce: "sync_ok_n1",
      issuedAt: now - 5,
      expiresAt: now + 300,
    });
    const tokenBad = await signTestQrToken({
      nonce: "sync_bad_n2",
      issuedAt: now - 5,
      expiresAt: now + 300,
    });

    await enqueueTransaction({
      idempotencyKey: "batch_tx_ok",
      posTerminalId: "POS_NORTH_01",
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 20.0,
      qrToken: tokenOk,
    });
    const sent = await enqueueTransaction({
      idempotencyKey: "batch_tx_overdraft",
      posTerminalId: "POS_NORTH_01",
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_north",
      amount: 35.0,
      qrToken: tokenBad,
    });

    const backendResult = {
      posTerminalId: "POS_NORTH_01",
      syncedCount: 1,
      skippedDuplicates: 0,
      rejectedReasons: [
        "batch_tx_overdraft: Insufficient funds in wallet w_attendee_01",
      ],
    };

    const updated = await applySyncResult(sent, backendResult);
    const settledTx = updated.find((t) => t.idempotencyKey === "batch_tx_ok");
    const rejectedTx = updated.find(
      (t) => t.idempotencyKey === "batch_tx_overdraft"
    );

    expect(settledTx.status).toBe("SYNCED");
    expect(settledTx.confirmedAt).toBeGreaterThan(0);
    expect(rejectedTx.status).toBe("REJECTED");
    expect(rejectedTx.rejectedReason).toBe(
      "Insufficient funds in wallet w_attendee_01"
    );

    // Mismatched totals from server must throw before mutating local storage
    expect(() =>
      interpretSyncResult(sent, {
        posTerminalId: "POS_NORTH_01",
        syncedCount: 5,
        skippedDuplicates: 0,
        rejectedReasons: [],
      })
    ).toThrow(/totals do not match/i);
  });

  it("FE-08: retries rejected payment preserving original idempotencyKey and dismisses keeping audit nonce", async () => {
    const now = nowSeconds();
    const token = await signTestQrToken({
      nonce: "retry_nonce_1",
      issuedAt: now - 5,
      expiresAt: now + 300,
    });

    const sent = await enqueueTransaction({
      idempotencyKey: "tx_retry_01",
      posTerminalId: "POS_SOUTH_01",
      debitWalletId: "w_attendee_01",
      creditWalletId: "w_bar_south",
      amount: 30.0,
      qrToken: token,
    });

    await applySyncResult(sent, {
      posTerminalId: "POS_SOUTH_01",
      syncedCount: 0,
      skippedDuplicates: 0,
      rejectedReasons: ["tx_retry_01: Temporary settlement rejection"],
    });

    const afterRetry = await retryRejectedTransaction("tx_retry_01");
    expect(afterRetry[0].status).toBe("PENDING_SYNC");
    expect(afterRetry[0].idempotencyKey).toBe("tx_retry_01");

    // Reject again, then dismiss
    await applySyncResult(afterRetry, {
      posTerminalId: "POS_SOUTH_01",
      syncedCount: 0,
      skippedDuplicates: 0,
      rejectedReasons: ["tx_retry_01: Permanent rejection"],
    });

    const afterDismiss = await dismissRejectedTransaction("tx_retry_01");
    expect(afterDismiss[0].status).toBe("DISMISSED");
    expect(afterDismiss[0].tokenNonce).toBe("retry_nonce_1");
  });

  it("FE-09: migrates legacy Phase 1 localStorage payments (pulsevenue_pending_txs) on initial open", async () => {
    const now = nowSeconds();
    const token = await signTestQrToken({
      nonce: "legacy_n01",
      issuedAt: now - 10,
      expiresAt: now + 300,
    });

    localStorage.setItem(
      "pulsevenue_pending_txs",
      JSON.stringify([
        {
          idempotencyKey: "legacy_with_qr",
          debitWalletId: "w_attendee_01",
          creditWalletId: "w_bar_north",
          amount: 15.0,
          qrToken: token,
          createdOfflineAt: now - 5,
        },
        {
          idempotencyKey: "legacy_without_qr",
          debitWalletId: "w_attendee_01",
          creditWalletId: "w_bar_north",
          amount: 10.0,
          createdOfflineAt: now - 5,
        },
      ])
    );

    const migrated = await getTransactions();
    expect(migrated).toHaveLength(2);
    expect(migrated[0].status).toBe("PENDING_SYNC");
    expect(migrated[1].status).toBe("REJECTED");
    expect(migrated[1].rejectedReason).toMatch(/missing its original QR token/i);
    expect(localStorage.getItem("pulsevenue_pending_txs")).toBeNull();
  });
});
