/**
 * ISS-48 — Persistent offline transaction queue and receipt history.
 *
 * IndexedDB is the primary storage.
 * localStorage is used only when IndexedDB cannot be initialized.
 */

import {
    checkLocalPayment,
    moneyToCents,
    nowSeconds,
    parseQrToken,
} from "./offlineCrypto.js";

const DB_NAME = "pulsevenue-pos";
const DB_VERSION = 1;
const STORE_NAME = "queue";
const STATE_KEY = "transactions";

const STORAGE_KEY = "pulsevenue_pos_transactions_v2";
const STORAGE_MODE_KEY = "pulsevenue_pos_storage_mode";
const LEGACY_KEY = "pulsevenue_pending_txs";

const LEGACY_POS_ID = "POS_NORTH_01";

let storagePromise;

function readStorageMode() {
    try {
        return localStorage.getItem(STORAGE_MODE_KEY);
    } catch {
        return null;
    }
}

function rememberStorageMode(mode) {
    try {
        localStorage.setItem(STORAGE_MODE_KEY, mode);
    } catch {
        // IndexedDB may still be available.
    }
}

/**
 * Opens the IndexedDB database.
 */
function openDatabase() {
    return new Promise((resolve, reject) => {
        if (!globalThis.indexedDB) {
            reject(new Error("IndexedDB is unavailable."));
            return;
        }

        const request = indexedDB.open(DB_NAME, DB_VERSION);

        request.onupgradeneeded = () => {
            const db = request.result;

            if (!db.objectStoreNames.contains(STORE_NAME)) {
                db.createObjectStore(STORE_NAME);
            }
        };

        request.onsuccess = () => {
            const db = request.result;

            db.onversionchange = () => db.close();

            resolve(db);
        };

        request.onerror = () => {
            reject(
                request.error ||
                new Error("Could not open IndexedDB.")
            );
        };

        request.onblocked = () => {
            reject(new Error("IndexedDB is blocked by another tab."));
        };
    });
}

/**
 * Once a storage mode is selected, do not silently switch databases
 * after a write failure: doing so could hide existing payments.
 */
function getStorage() {
    if (!storagePromise) {
        storagePromise = (async () => {
            const mode = readStorageMode();

            if (mode === "localStorage") {
                return { mode };
            }

            try {
                const db = await openDatabase();

                rememberStorageMode("indexedDB");

                return {
                    mode: "indexedDB",
                    db,
                };
            } catch {
                if (mode === "indexedDB") {
                    throw new Error(
                        "Existing IndexedDB payment storage is unavailable."
                    );
                }

                // Confirm localStorage is writable before selecting it.
                localStorage.setItem(STORAGE_MODE_KEY, "localStorage");

                return { mode: "localStorage" };
            }
        })();

        storagePromise.catch(() => {
            storagePromise = undefined;
        });
    }

    return storagePromise;
}

/**
 * Migrates transactions saved by the Phase 1 POS.
 */
function readLegacyTransactions() {
    let raw;

    try {
        raw = localStorage.getItem(LEGACY_KEY);
    } catch {
        return [];
    }

    if (!raw) return [];

    const saved = JSON.parse(raw);

    if (!Array.isArray(saved)) {
        throw new Error("Legacy payment storage is invalid.");
    }

    return saved.map((tx) => {
        if (
            !tx ||
            typeof tx.idempotencyKey !== "string" ||
            !tx.idempotencyKey.trim() ||
            typeof tx.debitWalletId !== "string"
        ) {
            throw new Error("Invalid legacy transaction.");
        }

        if (moneyToCents(tx.amount) <= 0) {
            throw new Error("Invalid legacy transaction amount.");
        }

        return {
            ...tx,
            posTerminalId: tx.posTerminalId || LEGACY_POS_ID,
            tokenNonce: tx.qrToken?.nonce || tx.tokenNonce,
            status: tx.qrToken ? "PENDING_SYNC" : "REJECTED",
            verification:
                tx.status === "UNVERIFIED_OFFLINE"
                    ? "LEGACY_UNVERIFIED"
                    : "LEGACY",
            rejectedReason: tx.qrToken
                ? null
                : "Legacy payment is missing its original QR token.",
        };
    });
}

function removeLegacyStorage() {
    try {
        localStorage.removeItem(LEGACY_KEY);
    } catch {
        // The migrated database remains the source of truth.
    }
}

function validateStoredRows(rows) {
    if (!Array.isArray(rows)) {
        throw new Error("Payment storage is invalid.");
    }

    const keys = new Set();

    for (const tx of rows) {
        if (
            !tx ||
            typeof tx.idempotencyKey !== "string" ||
            !tx.idempotencyKey.trim() ||
            keys.has(tx.idempotencyKey) ||
            typeof tx.debitWalletId !== "string" ||
            ![
                "PENDING_SYNC",
                "REJECTED",
                "SYNCED",
                "DISMISSED",
            ].includes(tx.status)
        ) {
            throw new Error("Invalid transaction in payment storage.");
        }

        if (moneyToCents(tx.amount) <= 0) {
            throw new Error("Invalid stored transaction amount.");
        }

        keys.add(tx.idempotencyKey);
    }

    return rows;
}

/**
 * Executes an atomic read-modify-write operation in IndexedDB.
 * Replay and balance checks can therefore be repeated immediately
 * before accepting a payment.
 */
function updateIndexedDB(db, change) {
    return new Promise((resolve, reject) => {
        const transaction = db.transaction(
            STORE_NAME,
            "readwrite"
        );

        const store = transaction.objectStore(STORE_NAME);
        const request = store.get(STATE_KEY);

        let nextRows;
        let failure;

        request.onsuccess = () => {
            try {
                const currentRows = validateStoredRows(
                    request.result === undefined
                        ? readLegacyTransactions()
                        : request.result
                );

                nextRows = validateStoredRows(
                    change(currentRows)
                );

                store.put(nextRows, STATE_KEY);
            } catch (error) {
                failure = error;
                transaction.abort();
            }
        };

        transaction.oncomplete = () => {
            removeLegacyStorage();
            resolve(nextRows);
        };

        transaction.onabort = () => {
            reject(
                failure ||
                transaction.error ||
                new Error("Local payment storage operation failed.")
            );
        };
    });
}

function updateLocalStorage(change) {
    const operation = () => {
        const raw = localStorage.getItem(STORAGE_KEY);

        const currentRows = validateStoredRows(
            raw === null
                ? readLegacyTransactions()
                : JSON.parse(raw)
        );

        const nextRows = validateStoredRows(
            change(currentRows)
        );

        localStorage.setItem(
            STORAGE_KEY,
            JSON.stringify(nextRows)
        );

        removeLegacyStorage();

        return nextRows;
    };

    // Serialize localStorage writes across tabs where supported.
    if (globalThis.navigator?.locks) {
        return navigator.locks.request(
            "pulsevenue-pos-storage",
            operation
        );
    }

    return operation();
}

async function updateQueue(change) {
    const storage = await getStorage();

    if (storage.mode === "indexedDB") {
        return updateIndexedDB(storage.db, change);
    }

    return updateLocalStorage(change);
}

export async function getTransactions() {
    return updateQueue((rows) => rows);
}

export async function getStorageMode() {
    const storage = await getStorage();
    return storage.mode;
}

/**
 * Records the payment only after rechecking the latest local state.
 * The caller must have already verified its signature.
 */
export async function enqueueTransaction(payment) {
    const token = parseQrToken(payment.qrToken);

    return updateQueue((rows) => {
        if (
            rows.some(
                (tx) => tx.idempotencyKey === payment.idempotencyKey
            )
        ) {
            throw new Error("Duplicate transaction identifier.");
        }

        if (
            payment.debitWalletId !== token.walletId ||
            payment.debitWalletId === payment.creditWalletId
        ) {
            throw new Error("Invalid transaction wallets.");
        }

        const acceptedAt = nowSeconds();

        checkLocalPayment(
            token,
            moneyToCents(payment.amount),
            rows,
            acceptedAt
        );

        return [
            ...rows,
            {
                ...payment,
                qrToken: token,
                tokenNonce: token.nonce,
                createdOfflineAt: acceptedAt,
                status: "PENDING_SYNC",
                rejectedReason: null,
            },
        ];
    });
}

/**
 * Backend OfflineTransaction contract.
 * Local metadata must not change the submitted payment.
 */
export function toSyncTransaction(tx) {
    return {
        idempotencyKey: tx.idempotencyKey,
        debitWalletId: tx.debitWalletId,
        creditWalletId: tx.creditWalletId,
        amount: tx.amount,
        qrToken: tx.qrToken,
        createdOfflineAt: tx.createdOfflineAt,
    };
}

/**
 * Validates the aggregate backend response before changing storage.
 *
 * Non-rejected transactions are confirmed by the backend, either
 * as newly settled payments or as previously settled duplicates.
 */
export function interpretSyncResult(sent, result) {
    if (
        !Array.isArray(sent) ||
        sent.length === 0 ||
        !result ||
        result.posTerminalId !== sent[0].posTerminalId ||
        !sent.every(
            (tx) => tx.posTerminalId === result.posTerminalId
        ) ||
        !Number.isInteger(result.syncedCount) ||
        result.syncedCount < 0 ||
        !Number.isInteger(result.skippedDuplicates) ||
        result.skippedDuplicates < 0 ||
        !Array.isArray(result.rejectedReasons)
    ) {
        throw new Error("Unexpected synchronization response.");
    }

    const rejected = new Map();

    for (const reason of result.rejectedReasons) {
        if (typeof reason !== "string") {
            throw new Error("Invalid rejection reason.");
        }

        const matches = sent.filter(
            (tx) => reason.startsWith(`${tx.idempotencyKey}: `)
        );

        if (matches.length !== 1) {
            throw new Error(
                "Cannot match a rejection to its transaction."
            );
        }

        const key = matches[0].idempotencyKey;

        if (rejected.has(key)) {
            throw new Error("Duplicate rejection in sync response.");
        }

        rejected.set(
            key,
            reason.slice(key.length + 2)
        );
    }

    if (
        result.syncedCount +
        result.skippedDuplicates +
        rejected.size !== sent.length
    ) {
        throw new Error(
            "Synchronization totals do not match the submitted batch."
        );
    }

    return rejected;
}

/**
 * Processes partial success without removing rejected payments.
 */
export async function applySyncResult(sent, result) {
    const rejected = interpretSyncResult(sent, result);

    const sentKeys = new Set(
        sent.map((tx) => tx.idempotencyKey)
    );

    const confirmedAt = nowSeconds();

    return updateQueue((rows) =>
        rows.map((tx) => {
            if (
                !sentKeys.has(tx.idempotencyKey) ||
                tx.status !== "PENDING_SYNC"
            ) {
                return tx;
            }

            if (rejected.has(tx.idempotencyKey)) {
                return {
                    ...tx,
                    status: "REJECTED",
                    rejectedReason: rejected.get(tx.idempotencyKey),
                };
            }

            return {
                ...tx,
                status: "SYNCED",
                confirmedAt,
                rejectedReason: null,
            };
        })
    );
}

/**
 * A retry keeps the original payment and idempotency key.
 */
export async function retryRejectedTransaction(key) {
    return updateQueue((rows) =>
        rows.map((tx) => {
            if (
                tx.idempotencyKey !== key ||
                tx.status !== "REJECTED"
            ) {
                return tx;
            }

            if (!tx.qrToken) {
                throw new Error(
                    "Cannot retry without the original signed QR token."
                );
            }

            return {
                ...tx,
                status: "PENDING_SYNC",
            };
        })
    );
}

/**
 * Dismisses a rejected payment but keeps its audit trail and nonce.
 */
export async function dismissRejectedTransaction(key) {
    return updateQueue((rows) =>
        rows.map((tx) =>
            tx.idempotencyKey === key &&
            tx.status === "REJECTED"
                ? {
                    ...tx,
                    status: "DISMISSED",
                    dismissedAt: nowSeconds(),
                }
                : tx
        )
    );
}

/**
 * Avoids overlapping sync operations across tabs where supported.
 */
export async function withSyncLock(operation) {
    if (globalThis.navigator?.locks) {
        return navigator.locks.request(
            "pulsevenue-pos-sync",
            { ifAvailable: true },
            (lock) => {
                if (!lock) {
                    throw new Error(
                        "Another POS tab is synchronizing payments."
                    );
                }

                return operation();
            }
        );
    }

    return operation();
}