/**
 * ISS-48 — Local cryptographic QR verification.
 * ADR-001: HMAC-SHA256 with a dot-decimal canonical payload.
 *
 * The shared key below is the backend's public development default.
 * DEMO ONLY: a production POS must verify asymmetric signatures
 * without possessing the server's private signing key.
 */

const DEMO_HMAC_KEY = "pulsevenue-offline-signing-secret-2026";

const MAX_MONEY_CENTS = 999999999999;
const CLOCK_SKEW_SECONDS = 60;

let verificationKeyPromise;

export function nowSeconds() {
    return Math.floor(Date.now() / 1000);
}

/**
 * Converts a monetary number into integer cents.
 */
export function moneyToCents(value) {
    if (
        typeof value !== "number" ||
        !Number.isFinite(value) ||
        value < 0 ||
        Number(value.toFixed(2)) !== value
    ) {
        throw new Error("Invalid monetary value.");
    }

    const cents = Math.round(value * 100);

    if (
        !Number.isSafeInteger(cents) ||
        cents > MAX_MONEY_CENTS
    ) {
        throw new Error("Amount exceeds the supported limit.");
    }

    return cents;
}

/**
 * Parses the editable POS amount.
 * Returns null for invalid input.
 */
export function parseAmountCents(value) {
    const normalized = String(value).trim().replace(",", ".");

    if (!/^\d{1,10}(\.\d{0,2})?$/.test(normalized)) {
        return null;
    }

    try {
        return moneyToCents(Number(normalized));
    } catch {
        return null;
    }
}

export function formatMoney(cents) {
    return (cents / 100).toFixed(2);
}

function validIdentifier(value) {
    return (
        typeof value === "string" &&
        value.length > 0 &&
        value.length <= 64 &&
        value.trim() === value &&
        !value.includes("|")
    );
}

/**
 * Validates the QR token received from camera, manual input
 * or the backend demo endpoint.
 */
export function parseQrToken(input) {
    let token;

    try {
        token = typeof input === "string"
            ? JSON.parse(input)
            : input;
    } catch {
        throw new Error("QR token must contain valid JSON.");
    }

    if (
        !token ||
        typeof token !== "object" ||
        Array.isArray(token) ||
        !validIdentifier(token.walletId) ||
        !validIdentifier(token.nonce) ||
        token.currency !== "RON" ||
        !Number.isSafeInteger(token.issuedAt) ||
        !Number.isSafeInteger(token.expiresAt) ||
        token.issuedAt <= 0 ||
        token.issuedAt >= token.expiresAt ||
        typeof token.signature !== "string" ||
        !/^[0-9a-f]{64}$/.test(token.signature)
    ) {
        throw new Error("QR token has missing or invalid fields.");
    }

    moneyToCents(token.balanceSnapshot);

    return {
        walletId: token.walletId,
        ownerName: typeof token.ownerName === "string"
            ? token.ownerName
            : "",
        balanceSnapshot: token.balanceSnapshot,
        currency: token.currency,
        nonce: token.nonce,
        issuedAt: token.issuedAt,
        expiresAt: token.expiresAt,
        signature: token.signature,
    };
}

/**
 * Must match PulseVenueService.canonicalPayload() exactly.
 */
export function canonicalPayload(token) {
    return [
        token.walletId,
        token.balanceSnapshot.toFixed(2),
        token.currency,
        token.nonce,
        token.issuedAt,
        token.expiresAt,
    ].join("|");
}

function hexToBytes(hex) {
    return Uint8Array.from(
        hex.match(/.{2}/g),
        (byte) => Number.parseInt(byte, 16)
    );
}

async function getVerificationKey() {
    if (!globalThis.crypto?.subtle) {
        throw new Error(
            "WebCrypto is unavailable. Use HTTPS or localhost."
        );
    }

    if (!verificationKeyPromise) {
        verificationKeyPromise = globalThis.crypto.subtle.importKey(
            "raw",
            new TextEncoder().encode(DEMO_HMAC_KEY),
            {
                name: "HMAC",
                hash: "SHA-256",
            },
            false,
            ["verify"]
        );

        verificationKeyPromise.catch(() => {
            verificationKeyPromise = undefined;
        });
    }

    return verificationKeyPromise;
}

/**
 * Real local HMAC verification using the browser's WebCrypto API.
 * No HTTP requests are made.
 */
export async function verifyLocalSignature(input) {
    const token = parseQrToken(input);
    const key = await getVerificationKey();

    return globalThis.crypto.subtle.verify(
        "HMAC",
        key,
        hexToBytes(token.signature),
        new TextEncoder().encode(canonicalPayload(token))
    );
}

/**
 * Checks expiry, replay protection and remaining snapshot balance.
 *
 * Pending and rejected payments reserve local funds.
 * Confirmed payments are also counted if settlement confirmation
 * may have occurred after the QR snapshot was issued.
 *
 * Dismissed payments no longer reserve funds, but their nonces
 * remain recorded to prevent local replay.
 */
export function checkLocalPayment(
    input,
    orderCents,
    transactions,
    timestamp = nowSeconds()
) {
    const token = parseQrToken(input);

    if (
        !Number.isSafeInteger(orderCents) ||
        orderCents <= 0 ||
        orderCents > MAX_MONEY_CENTS
    ) {
        throw new Error("Enter a valid positive order amount.");
    }

    // ADR-001: the exact expiration boundary is still valid.
    if (timestamp > token.expiresAt) {
        throw new Error("Token expired. Generate a new one.");
    }

    if (token.issuedAt > timestamp + CLOCK_SKEW_SECONDS) {
        throw new Error("Token issuance time is in the future.");
    }

    const walletTransactions = transactions.filter(
        (tx) => tx.debitWalletId === token.walletId
    );

    const alreadyUsed = walletTransactions.some(
        (tx) =>
            (tx.qrToken?.nonce || tx.tokenNonce) === token.nonce
    );

    if (alreadyUsed) {
        throw new Error("This QR token has already been used locally.");
    }

    const localSpentCents = walletTransactions
        .filter((tx) =>
            tx.status === "PENDING_SYNC" ||
            tx.status === "REJECTED" ||
            (
                tx.status === "SYNCED" &&
                tx.confirmedAt >= token.issuedAt
            )
        )
        .reduce(
            (total, tx) => total + moneyToCents(tx.amount),
            0
        );

    const availableCents = Math.max(
        0,
        moneyToCents(token.balanceSnapshot) - localSpentCents
    );

    if (orderCents > availableCents) {
        throw new Error(
            `Insufficient balance. ` +
            `Available: ${formatMoney(availableCents)} RON.`
        );
    }

    return {
        localSpentCents,
        remainingCents: availableCents - orderCents,
    };
}

/**
 * Complete local QR verification.
 */
export async function verifyQrTokenOffline(
    input,
    orderCents,
    transactions,
    timestamp = nowSeconds()
) {
    const token = parseQrToken(input);

    if (!(await verifyLocalSignature(token))) {
        throw new Error("Invalid HMAC signature.");
    }

    return checkLocalPayment(
        token,
        orderCents,
        transactions,
        timestamp
    );
}