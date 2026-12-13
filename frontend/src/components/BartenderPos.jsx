import {
    useCallback,
    useEffect,
    useRef,
    useState,
} from "react";

import { QRCodeSVG } from "qrcode.react";

import {
    Html5Qrcode,
    Html5QrcodeSupportedFormats,
} from "html5-qrcode";

import {
    checkLocalPayment,
    formatMoney,
    nowSeconds,
    parseAmountCents,
    parseQrToken,
    verifyQrTokenOffline,
} from "../utils/offlineCrypto.js";

import {
    applySyncResult,
    dismissRejectedTransaction,
    enqueueTransaction,
    getStorageMode,
    getTransactions,
    retryRejectedTransaction,
    toSyncTransaction,
    withSyncLock,
} from "../utils/offlineQueue.js";

// ISS-48 — POS terminals and credit wallets.
// IDs match InMemoryStore.java and database/seed.sql.

const BAR_TERMINALS = [
    {
        id: "POS_NORTH_01",
        walletId: "w_bar_north",
        zoneId: "Z_BAR_NORTH",
        name: "North Main Bar",
    },
    {
        id: "POS_SOUTH_01",
        walletId: "w_bar_south",
        zoneId: "Z_BAR_SOUTH",
        name: "South Chill Bar",
    },
    {
        id: "POS_VIP_01",
        walletId: "w_bar_vip",
        zoneId: "Z_BAR_VIP",
        name: "VIP Lounge Bar",
    },
];

// Demo menu prices in integer cents.

const QUICK_PRODUCTS = [
    { name: "Water", price: 1000 },
    { name: "Beer", price: 2000 },
    { name: "Cocktail", price: 3500 },
    { name: "Food", price: 3000 },
];

const KEYPAD = [
    "1", "2", "3",
    "4", "5", "6",
    "7", "8", "9",
    ".", "0", "⌫",
];

const PROMO_CACHE_KEY = "pulsevenue_pos_promotions";
const PROMO_REFRESH_MS = 15000;
const SYNC_BATCH_SIZE = 100;

const SHELL_CACHE_NAME = "pulsevenue-shell-v1";

let cameraSequence = 0;

// ---------------------------------------------------------
// Promotion cache
// ---------------------------------------------------------

function validPromotion(promo) {
    return (
        promo &&
        promo.active === true &&
        typeof promo.targetZoneId === "string" &&
        Number.isInteger(promo.discountPercent) &&
        promo.discountPercent > 0 &&
        promo.discountPercent < 100
    );
}

function readPromotionCache() {
    try {
        const saved = JSON.parse(
            localStorage.getItem(PROMO_CACHE_KEY) || "null"
        );

        if (
            saved &&
            Array.isArray(saved.discounts) &&
            Number.isFinite(saved.fetchedAt)
        ) {
            return {
                discounts: saved.discounts.filter(validPromotion),
                fetchedAt: saved.fetchedAt,
            };
        }
    } catch {
        // Promotion cache is optional.
    }

    return null;
}

function savePromotionCache(snapshot) {
    try {
        localStorage.setItem(
            PROMO_CACHE_KEY,
            JSON.stringify(snapshot)
        );
    } catch {
        // The current in-memory promotion remains available.
    }
}

function formatTimestamp(seconds) {
    if (!Number.isFinite(seconds)) return "Unknown time";

    return new Date(seconds * 1000).toLocaleString("en-GB");
}

function terminalName(tx) {
    return BAR_TERMINALS.find(
        (bar) => bar.walletId === tx.creditWalletId
    )?.name || tx.creditWalletId;
}

// ---------------------------------------------------------
// Camera scanner
// ---------------------------------------------------------

function cameraErrorMessage(error) {
    const description = String(error?.message || error);

    if (/NotAllowed|Permission|denied/i.test(description)) {
        return (
            "Camera permission denied. Allow camera access " +
            "or use manual JSON input."
        );
    }

    if (/NotFound|DevicesNotFound|no camera/i.test(description)) {
        return (
            "No camera was found. Use manual JSON input " +
            "or load a demo token while online."
        );
    }

    if (/NotReadable|in use|TrackStart/i.test(description)) {
        return "Camera unavailable. Close other camera applications.";
    }

    return "Could not start camera. Use one of the fallback options.";
}

function CameraScanner({ onToken }) {
    const hostRef = useRef(null);

    const [status, setStatus] = useState(
        "Requesting camera permission..."
    );

    const [error, setError] = useState("");

    useEffect(() => {
        if (
            !window.isSecureContext ||
            !navigator.mediaDevices?.getUserMedia
        ) {
            setError(
                "Camera access requires HTTPS or localhost " +
                "and a supported browser."
            );

            setStatus("");
            return;
        }

        const node = document.createElement("div");

        node.id = `pos-camera-reader-${++cameraSequence}`;

        hostRef.current.appendChild(node);

        let disposed = false;
        let delivered = false;
        let started = false;
        let scanner;

        const startup = (async () => {
            try {
                scanner = new Html5Qrcode(node.id, {
                    formatsToSupport: [
                        Html5QrcodeSupportedFormats.QR_CODE,
                    ],
                    verbose: false,
                });

                await scanner.start(
                    { facingMode: "environment" },
                    {
                        fps: 10,
                        qrbox: (width, height) => {
                            const size = Math.floor(
                                Math.min(width, height) * 0.7
                            );

                            return {
                                width: size,
                                height: size,
                            };
                        },
                    },
                    (decodedText) => {
                        if (disposed || delivered) return;

                        try {
                            const token = parseQrToken(decodedText);

                            delivered = true;
                            onToken(token);
                        } catch {
                            setError(
                                "This QR code is not a valid " +
                                "PulseVenue payment token."
                            );
                        }
                    },
                    () => {
                        // Normal scanning frames may contain no QR.
                    }
                );

                started = true;

                if (!disposed) {
                    setStatus("Point the camera at the attendee QR.");
                }
            } catch (err) {
                if (!disposed) {
                    setError(cameraErrorMessage(err));
                    setStatus("");
                }
            }
        })();

        return () => {
            disposed = true;

            // Wait for a pending permission request to finish,
            // then release the camera even if the POS was unmounted.
            void startup.then(async () => {
                try {
                    if (started && scanner) {
                        await scanner.stop();
                    }
                } catch {
                    // Release any remaining tracks below.
                } finally {
                    node.querySelectorAll("video").forEach((video) => {
                        video.srcObject?.getTracks?.().forEach(
                            (track) => track.stop()
                        );
                    });

                    try {
                        scanner?.clear();
                    } catch {
                        // The scanner element may already be detached.
                    }

                    node.remove();
                }
            });
        };
    }, [onToken]);

    return (
        <div className="pos-camera">
            <div
                ref={hostRef}
                className="pos-camera-view"
                aria-label="Live QR camera scanner"
            />

            {status && (
                <p className="pos-token-hint" role="status">
                    {status}
                </p>
            )}

            {error && (
                <p className="pos-camera-error" role="alert">
                    {error}
                </p>
            )}
        </div>
    );
}

// ---------------------------------------------------------
// PWA stretch goal — prepare the production shell
// ---------------------------------------------------------

async function prepareOfflineShell() {
    if (!import.meta.env.PROD) {
        throw new Error(
            "Offline shell preparation requires a production build."
        );
    }

    if (
        !window.isSecureContext ||
        !navigator.serviceWorker ||
        !window.caches
    ) {
        throw new Error(
            "Service Workers require HTTPS or localhost."
        );
    }

    const response = await fetch("/", {
        cache: "reload",
    });

    if (
        !response.ok ||
        !response.headers.get("content-type")?.includes("text/html")
    ) {
        throw new Error("Could not retrieve the application shell.");
    }

    const html = await response.clone().text();

    const documentSnapshot = new DOMParser().parseFromString(
        html,
        "text/html"
    );

    const resources = new Set();

    function addResource(value) {
        if (!value) return;

        const url = new URL(value, window.location.origin);

        if (
            url.origin === window.location.origin &&
            (
                url.pathname.startsWith("/assets/") ||
                url.pathname.startsWith("/pulsevenue-logo-")
            )
        ) {
            resources.add(url.href);
        }
    }

    documentSnapshot.querySelectorAll("script[src]").forEach(
        (element) => addResource(element.getAttribute("src"))
    );

    documentSnapshot.querySelectorAll(
        'link[rel="stylesheet"], link[rel="modulepreload"]'
    ).forEach(
        (element) => addResource(element.getAttribute("href"))
    );

    performance.getEntriesByType("resource").forEach(
        (entry) => addResource(entry.name)
    );

    addResource(
        document.querySelector(".app-logo img")?.src
    );

    if (resources.size === 0) {
        throw new Error("No production assets were found.");
    }

    const cache = await caches.open(SHELL_CACHE_NAME);

    await cache.addAll(
        Array.from(resources).map(
            (url) => new Request(url, { cache: "reload" })
        )
    );

    await cache.put("/", response);

    await navigator.serviceWorker.register("/sw.js", {
        scope: "/",
    });

    await navigator.serviceWorker.ready;
}

// ---------------------------------------------------------
// Main POS component
// ---------------------------------------------------------

export default function BartenderPos() {
    const [network, setNetwork] = useState(() => ({
        browserOnline: navigator.onLine,
        simulateOffline: false,
        backendDown: false,
    }));

    const networkRef = useRef(network);
    const requestsRef = useRef(new Set());

    const offline =
        !network.browserOnline ||
        network.simulateOffline ||
        network.backendDown;

    const [terminalId, setTerminalId] = useState(
        BAR_TERMINALS[0].id
    );

    const [amount, setAmount] = useState("0");
    const [qrText, setQrText] = useState("");

    const [cameraOpen, setCameraOpen] = useState(false);

    const [loading, setLoading] = useState(false);
    const busyRef = useRef(false);

    const [feedback, setFeedback] = useState(null);

    const [transactions, setTransactions] = useState([]);
    const [queueReady, setQueueReady] = useState(false);
    const [storageMode, setStorageMode] = useState("");
    const [storageError, setStorageError] = useState("");

    const [promoSnapshot, setPromoSnapshot] = useState(
        readPromotionCache
    );

    const [promoFresh, setPromoFresh] = useState(false);
    const [promoError, setPromoError] = useState("");

    const selectedBar = BAR_TERMINALS.find(
        (bar) => bar.id === terminalId
    );

    const activePromotion = (
        promoSnapshot?.discounts || []
    )
        .filter(
            (promo) => promo.targetZoneId === selectedBar.zoneId
        )
        .reduce(
            (best, promo) =>
                !best ||
                promo.discountPercent > best.discountPercent
                    ? promo
                    : best,
            null
        );

    const discountPercent =
        activePromotion?.discountPercent || 0;

    const subtotalCents = parseAmountCents(amount) ?? 0;

    const discountCents = Math.round(
        subtotalCents * discountPercent / 100
    );

    const totalCents = subtotalCents - discountCents;

    const pending = transactions.filter(
        (tx) => tx.status === "PENDING_SYNC"
    );

    const rejected = transactions.filter(
        (tx) => tx.status === "REJECTED"
    );

    const history = transactions
        .filter(
            (tx) =>
                tx.status === "SYNCED" ||
                tx.status === "DISMISSED"
        )
        .sort(
            (a, b) =>
                (b.confirmedAt || b.dismissedAt || 0) -
                (a.confirmedAt || a.dismissedAt || 0)
        );

    const totalSyncedCents = history
        .filter((tx) => tx.status === "SYNCED")
        .reduce(
            (total, tx) => total + Math.round(tx.amount * 100),
            0
        );

    // -----------------------------------------------------
    // Connectivity and guarded API access
    // -----------------------------------------------------

    const updateNetwork = useCallback((patch) => {
        const next = {
            ...networkRef.current,
            ...patch,
        };

        networkRef.current = next;
        setNetwork(next);

        if (
            !next.browserOnline ||
            next.simulateOffline ||
            next.backendDown
        ) {
            requestsRef.current.forEach(
                (controller) => controller.abort()
            );
        }
    }, []);

    function isOfflineNow() {
        const current = networkRef.current;

        return (
            !navigator.onLine ||
            !current.browserOnline ||
            current.simulateOffline ||
            current.backendDown
        );
    }

    useEffect(() => {
        const requests = requestsRef.current;
        function handleOnline() {
            updateNetwork({
                browserOnline: true,
                backendDown: false,
            });
        }

        function handleOffline() {
            updateNetwork({
                browserOnline: false,
            });
        }

        window.addEventListener("online", handleOnline);
        window.addEventListener("offline", handleOffline);

        return () => {
            window.removeEventListener("online", handleOnline);
            window.removeEventListener("offline", handleOffline);

            requests.forEach(
                (controller) => controller.abort()
            );
        };
    }, [updateNetwork]);

    const apiRequest = useCallback(
        async (path, body, externalSignal) => {
            const current = networkRef.current;

            if (
                !navigator.onLine ||
                !current.browserOnline ||
                current.simulateOffline ||
                current.backendDown
            ) {
                throw new Error(
                    "Network requests are disabled in offline mode."
                );
            }

            const controller = new AbortController();

            requestsRef.current.add(controller);

            const abort = () => controller.abort();

            if (externalSignal?.aborted) {
                controller.abort();
            } else {
                externalSignal?.addEventListener(
                    "abort",
                    abort,
                    { once: true }
                );
            }

            let timedOut = false;

            const timeout = setTimeout(() => {
                timedOut = true;
                controller.abort();
            }, 15000);

            try {
                const response = await fetch(path, {
                    method: body === undefined ? "GET" : "POST",
                    cache: "no-store",
                    signal: controller.signal,
                    ...(body === undefined
                        ? {}
                        : {
                            headers: {
                                "Content-Type": "application/json",
                            },
                            body: JSON.stringify(body),
                        }),
                });

                if ([502, 503, 504].includes(response.status)) {
                    updateNetwork({ backendDown: true });

                    throw new Error(
                        "Backend unavailable. Offline POS mode enabled."
                    );
                }

                const data = await response.json();

                if (!response.ok) {
                    throw new Error(
                        data.error ||
                        `Request failed (${response.status}).`
                    );
                }

                return data;
            } catch (error) {
                if (
                    timedOut ||
                    (
                        error instanceof TypeError &&
                        !controller.signal.aborted
                    )
                ) {
                    updateNetwork({ backendDown: true });

                    throw new Error(
                        "Backend connection lost. Offline mode enabled."
                    );
                }

                if (error.name === "AbortError") {
                    throw new Error(
                        "Request cancelled. Local payments are preserved."
                    );
                }

                throw error;
            } finally {
                clearTimeout(timeout);

                externalSignal?.removeEventListener("abort", abort);

                requestsRef.current.delete(controller);
            }
        },
        [updateNetwork]
    );

    // -----------------------------------------------------
    // Local storage initialization
    // -----------------------------------------------------

    useEffect(() => {
        let cancelled = false;

        async function initializeQueue() {
            try {
                const rows = await getTransactions();
                const mode = await getStorageMode();

                if (!cancelled) {
                    setTransactions(rows);
                    setStorageMode(mode);
                    setQueueReady(true);
                    setStorageError("");
                }
            } catch (error) {
                if (!cancelled) {
                    setQueueReady(false);

                    setStorageError(
                        error.message ||
                        "Local payment storage is unavailable."
                    );
                }
            }
        }

        initializeQueue();

        function handleFocus() {
            if (!busyRef.current) {
                initializeQueue();
            }
        }

        window.addEventListener("focus", handleFocus);

        return () => {
            cancelled = true;
            window.removeEventListener("focus", handleFocus);
        };
    }, []);

    // -----------------------------------------------------
    // Live and cached flash promotions
    // -----------------------------------------------------

    useEffect(() => {
        setPromoFresh(false);

        if (offline) return;

        let disposed = false;
        let refreshing = false;

        const controller = new AbortController();

        async function refreshPromotions() {
            if (
                disposed ||
                refreshing ||
                busyRef.current
            ) {
                return;
            }

            refreshing = true;

            try {
                const data = await apiRequest(
                    "/api/v1/state",
                    undefined,
                    controller.signal
                );

                if (!Array.isArray(data.activeDiscounts)) {
                    throw new Error(
                        "Invalid promotion response."
                    );
                }

                if (disposed) return;

                const snapshot = {
                    discounts: data.activeDiscounts.filter(
                        validPromotion
                    ),
                    fetchedAt: nowSeconds(),
                };

                savePromotionCache(snapshot);

                setPromoSnapshot(snapshot);
                setPromoFresh(true);
                setPromoError("");
            } catch (error) {
                if (!disposed) {
                    setPromoFresh(false);

                    setPromoError(
                        error.message ||
                        "Could not refresh promotions."
                    );
                }
            } finally {
                refreshing = false;
            }
        }

        refreshPromotions();

        const interval = setInterval(
            refreshPromotions,
            PROMO_REFRESH_MS
        );

        return () => {
            disposed = true;
            clearInterval(interval);
            controller.abort();
        };
    }, [offline, apiRequest]);

    // -----------------------------------------------------
    // UI helpers
    // -----------------------------------------------------

    function notify(text, kind = "success") {
        setFeedback({ text, kind });
    }

    async function runAction(action) {
        if (busyRef.current) return;

        busyRef.current = true;
        setLoading(true);
        setFeedback(null);

        try {
            await action();
        } catch (error) {
            notify(
                error.message || "The operation failed.",
                "error"
            );
        } finally {
            busyRef.current = false;
            setLoading(false);
        }
    }

    function handleAmountChange(value) {
        const normalized = value.replace(",", ".");

        if (
            normalized === "" ||
            parseAmountCents(normalized) !== null
        ) {
            setAmount(normalized);
        }
    }

    function pressKey(key) {
        setAmount((previous) => {
            if (key === "⌫") {
                return previous.slice(0, -1) || "0";
            }

            if (key === ".") {
                return previous.includes(".")
                    ? previous
                    : `${previous || "0"}.`;
            }

            const next =
                previous === "0" || previous === ""
                    ? key
                    : previous + key;

            return parseAmountCents(next) === null
                ? previous
                : next;
        });
    }

    function addProduct(price) {
        setAmount((previous) => {
            const current = parseAmountCents(previous) ?? 0;

            const next = formatMoney(current + price);

            return parseAmountCents(next) === null
                ? previous
                : next;
        });
    }

    const handleCameraToken = useCallback((token) => {
        setQrText(JSON.stringify(token, null, 2));
        setCameraOpen(false);

        setFeedback({
            kind: "success",
            text: "QR code scanned. Payment verification is pending.",
        });
    }, []);

    let previewToken = null;

    try {
        if (qrText.trim()) {
            previewToken = parseQrToken(qrText);
        }
    } catch {
        // Manual input may still be edited.
    }

    // -----------------------------------------------------
    // Demo token
    // -----------------------------------------------------

    function loadDemoToken() {
        return runAction(async () => {
            const token = await apiRequest(
                "/api/v1/qr/generate",
                {
                    walletId: "w_attendee_01",
                    ttlSeconds: 60,
                }
            );

            setQrText(
                JSON.stringify(parseQrToken(token), null, 2)
            );

            setCameraOpen(false);

            notify("Demo token loaded. It expires after 60 seconds.");
        });
    }

    // -----------------------------------------------------
    // Payment verification and acceptance
    // -----------------------------------------------------

    function recordTransaction(event) {
        event.preventDefault();

        return runAction(async () => {
            if (!queueReady) {
                throw new Error(
                    "Local payment storage is not ready."
                );
            }

            const enteredCents = parseAmountCents(amount);

            if (
                enteredCents === null ||
                enteredCents <= 0 ||
                totalCents <= 0
            ) {
                throw new Error("Enter a valid positive amount.");
            }

            const token = parseQrToken(qrText);

            if (token.walletId === selectedBar.walletId) {
                throw new Error(
                    "Debit and credit wallets must differ."
                );
            }

            const currentRows = await getTransactions();

            const offlinePayment = isOfflineNow();

            if (!offlinePayment && !promoFresh) {
                throw new Error(
                    "Waiting for current promotion information."
                );
            }

            let verification;

            if (offlinePayment) {
                // All signature, expiry, nonce and balance
                // checks are local. No fetch calls.
                await verifyQrTokenOffline(
                    token,
                    totalCents,
                    currentRows
                );

                verification = "LOCAL_HMAC";
            } else {
                const check = checkLocalPayment(
                    token,
                    totalCents,
                    currentRows
                );

                const result = await apiRequest(
                    "/api/v1/qr/verify-offline",
                    {
                        ...token,
                        orderAmount: totalCents / 100,
                        localAlreadySpent:
                            check.localSpentCents / 100,
                    }
                );

                if (result.valid !== true) {
                    throw new Error(
                        result.reason || "Token rejected by backend."
                    );
                }

                verification = "BACKEND";
            }

            if (!globalThis.crypto?.randomUUID) {
                throw new Error(
                    "Secure transaction IDs require HTTPS or localhost."
                );
            }

            const updated = await enqueueTransaction({
                idempotencyKey: crypto.randomUUID(),
                posTerminalId: selectedBar.id,
                debitWalletId: token.walletId,
                creditWalletId: selectedBar.walletId,
                amount: totalCents / 100,
                subtotal: enteredCents / 100,
                discountPercent,
                discountAmount: discountCents / 100,
                discountId: activePromotion?.discountId || null,
                promotionFetchedAt:
                    promoSnapshot?.fetchedAt || null,
                qrToken: token,
                verification,
            });

            // Show success only after durable storage completes.
            setTransactions(updated);

            setAmount("0");
            setQrText("");
            setCameraOpen(false);

            notify(
                offlinePayment
                    ? "Payment verified locally and saved for sync."
                    : "Payment verified by backend and saved for sync."
            );
        });
    }

    // -----------------------------------------------------
    // Resilient batch synchronization
    // -----------------------------------------------------

    function syncBatch() {
        return runAction(() =>
            withSyncLock(async () => {
                if (isOfflineNow()) {
                    throw new Error(
                        "Synchronization requires a connection."
                    );
                }

                const currentRows = await getTransactions();

                const waiting = currentRows.filter(
                    (tx) => tx.status === "PENDING_SYNC"
                );

                if (waiting.length === 0) {
                    setTransactions(currentRows);
                    notify("No pending payments to synchronize.");
                    return;
                }

                // Payments retain the terminal selected at acceptance.
                // Different terminals must use separate API batches.
                const groups = new Map();

                for (const tx of waiting) {
                    const group = groups.get(tx.posTerminalId) || [];

                    group.push(tx);
                    groups.set(tx.posTerminalId, group);
                }

                let syncedCount = 0;
                let duplicateCount = 0;
                let rejectedCount = 0;

                for (const [posTerminalId, group] of groups) {
                    for (
                        let index = 0;
                        index < group.length;
                        index += SYNC_BATCH_SIZE
                    ) {
                        const batch = group.slice(
                            index,
                            index + SYNC_BATCH_SIZE
                        );

                        const result = await apiRequest(
                            "/api/v1/transactions/sync",
                            {
                                posTerminalId,
                                transactions: batch.map(
                                    toSyncTransaction
                                ),
                            }
                        );

                        const updated = await applySyncResult(
                            batch,
                            result
                        );

                        setTransactions(updated);

                        syncedCount += result.syncedCount;
                        duplicateCount += result.skippedDuplicates;
                        rejectedCount += result.rejectedReasons.length;
                    }
                }

                notify(
                    `Sync complete: ${syncedCount} synced, ` +
                    `${duplicateCount} duplicates skipped, ` +
                    `${rejectedCount} rejected.`,
                    rejectedCount > 0 ? "warning" : "success"
                );
            })
        );
    }

    function retryPayment(key) {
        return runAction(async () => {
            const updated = await retryRejectedTransaction(key);

            setTransactions(updated);

            notify(
                "Payment queued for retry with its original " +
                "transaction identifier."
            );
        });
    }

    function dismissPayment(key) {
        const confirmed = window.confirm(
            "Dismiss this rejected payment? It will remain in " +
            "local history and will not be synchronized again."
        );

        if (!confirmed) return;

        return runAction(async () => {
            const updated = await dismissRejectedTransaction(key);

            setTransactions(updated);

            notify("Rejected payment dismissed.");
        });
    }

    function prepareShell() {
        return runAction(async () => {
            if (isOfflineNow()) {
                throw new Error(
                    "Prepare the offline shell while online."
                );
            }

            await prepareOfflineShell();

            notify(
                "Offline application shell prepared. " +
                "The POS can be reopened after an offline refresh."
            );
        });
    }

    // -----------------------------------------------------
    // Render
    // -----------------------------------------------------

    return (
        <section className="card pos-card">
            <header className="pos-header">
                <div>
                    <h2>Bartender Tablet POS</h2>
                    <p>PulseVenue</p>
                </div>

                <div className="pos-network-controls">
                    <div className="pos-connection-status" role="status">
                        <span
                            className={
                                offline
                                    ? "status-indicator status-indicator--offline"
                                    : "status-indicator status-indicator--normal"
                            }
                            aria-hidden="true"
                        />

                        {offline ? "Offline" : "Online"}
                    </div>

                    <label className="pos-mode">
                        <input
                            type="checkbox"
                            checked={network.simulateOffline}
                            disabled={loading}
                            onChange={(event) =>
                                updateNetwork({
                                    simulateOffline: event.target.checked,
                                })
                            }
                        />

                        Simulate Network Outage
                    </label>
                </div>
            </header>

            {offline && (
                <div className="pos-offline-banner" role="status">
                    <strong>OFFLINE POS MODE</strong>

                    <span>
                        {network.simulateOffline
                            ? "Network outage simulation is active."
                            : network.backendDown
                                ? "The backend connection is unavailable."
                                : "The device has no network connection."}
                    </span>

                    <small>
                        QR payments are verified locally and saved
                        for later synchronization.
                    </small>

                    {network.backendDown &&
                        network.browserOnline &&
                        !network.simulateOffline && (
                            <button
                                type="button"
                                className="pos-secondary-button"
                                disabled={loading}
                                onClick={() =>
                                    updateNetwork({
                                        backendDown: false,
                                    })
                                }
                            >
                                Retry Connection
                            </button>
                        )}
                </div>
            )}

            <p className="pos-security-note">
                Demo security: local HMAC verification uses the
                development signing configuration.
            </p>

            {storageError && (
                <p
                    className="pos-feedback"
                    data-kind="error"
                    role="alert"
                >
                    {storageError}
                </p>
            )}

            {feedback && (
                <div
                    className="pos-feedback"
                    data-kind={feedback.kind}
                    role={
                        feedback.kind === "error"
                            ? "alert"
                            : "status"
                    }
                    aria-live="polite"
                >
                    {feedback.text}
                </div>
            )}

            <div className="pos-terminal-panel">
                <label htmlFor="pos-terminal">
                    Active Bar Terminal
                </label>

                <select
                    id="pos-terminal"
                    value={terminalId}
                    disabled={loading}
                    onChange={(event) =>
                        setTerminalId(event.target.value)
                    }
                >
                    {BAR_TERMINALS.map((bar) => (
                        <option key={bar.id} value={bar.id}>
                            {bar.name} — {bar.id}
                        </option>
                    ))}
                </select>
            </div>

            {activePromotion ? (
                <div className="pos-promo-banner" role="status">
                    <strong>
                        Flash Discount −{discountPercent}%
                    </strong>

                    <span>
                        {offline || !promoFresh
                            ? "Last known promotion at "
                            : "Active promotion at "}
                        {selectedBar.name}
                    </span>

                    <small>
                        {activePromotion.promoMessage ||
                            "Discount automatically applied to the order."}
                    </small>

                    {(offline || !promoFresh) && (
                        <small>
                            Cached at{" "}
                            {formatTimestamp(promoSnapshot.fetchedAt)}.
                            Current availability cannot be confirmed.
                        </small>
                    )}
                </div>
            ) : (
                <p className="pos-promo-status">
                    {offline
                        ? promoSnapshot
                            ? "No promotion in the last known state."
                            : "No cached promotion data available."
                        : promoFresh
                            ? "No active promotion at this bar."
                            : "Checking active promotions..."}
                </p>
            )}

            {promoError && !offline && (
                <p className="pos-token-hint" role="status">
                    {promoError}
                </p>
            )}

            <form
                className="pos-layout pos-checkout"
                onSubmit={recordTransaction}
            >
                <div className="pos-panel">
                    <h3>New Transaction</h3>

                    <span className="pos-field-label">
                        Quick Products
                    </span>

                    <div className="pos-products">
                        {QUICK_PRODUCTS.map((product) => (
                            <button
                                key={product.name}
                                type="button"
                                className="pos-product-button"
                                disabled={loading}
                                onClick={() =>
                                    addProduct(product.price)
                                }
                            >
                                <strong>{product.name}</strong>

                                <span>
                                    +{formatMoney(product.price)} RON
                                </span>
                            </button>
                        ))}
                    </div>

                    <label htmlFor="pos-amount">
                        Order amount (RON)
                    </label>

                    <input
                        id="pos-amount"
                        type="text"
                        inputMode="decimal"
                        value={amount}
                        disabled={loading}
                        onChange={(event) =>
                            handleAmountChange(event.target.value)
                        }
                    />

                    <div className="pos-keypad-header">
                        <span className="pos-field-label">
                            Numeric Keypad
                        </span>

                        <button
                            type="button"
                            className="pos-keypad-clear"
                            disabled={loading}
                            onClick={() => setAmount("0")}
                        >
                            Clear
                        </button>
                    </div>

                    <div
                        className="pos-keypad"
                        role="group"
                        aria-label="Order amount numeric keypad"
                    >
                        {KEYPAD.map((key) => (
                            <button
                                key={key}
                                type="button"
                                className="pos-keypad-button"
                                disabled={loading}
                                aria-label={
                                    key === "⌫"
                                        ? "Backspace"
                                        : key === "."
                                            ? "Decimal point"
                                            : key
                                }
                                onClick={() => pressKey(key)}
                            >
                                {key}
                            </button>
                        ))}
                    </div>

                    <div className="pos-order-summary">
                        <div>
                            <span>Subtotal</span>

                            <strong>
                                {formatMoney(subtotalCents)} RON
                            </strong>
                        </div>

                        <div className="pos-discount-row">
                            <span>
                                Flash discount ({discountPercent}%)
                            </span>

                            <strong>
                                −{formatMoney(discountCents)} RON
                            </strong>
                        </div>

                        <div className="pos-order-total">
                            <span>Total to pay</span>

                            <strong>
                                {formatMoney(totalCents)} RON
                            </strong>
                        </div>
                    </div>
                </div>

                <div className="pos-panel">
                    <h3>Attendee QR Payment</h3>

                    <div className="pos-token-section">
                        {cameraOpen ? (
                            <CameraScanner
                                onToken={handleCameraToken}
                            />
                        ) : (
                            <div className="pos-qr-preview">
                                {previewToken ? (
                                    <>
                                        <div className="pos-qr-image">
                                            <QRCodeSVG
                                                value={JSON.stringify(
                                                    previewToken
                                                )}
                                                size={180}
                                                level="M"
                                                marginSize={4}
                                                bgColor="#FFFFFF"
                                                fgColor="#101820"
                                                title="Payment token preview"
                                            />
                                        </div>

                                        <p className="pos-token-status">
                                            QR token loaded
                                        </p>

                                        <small>
                                            Wallet: {previewToken.walletId}
                                        </small>

                                        <small>
                                            Snapshot:{" "}
                                            {previewToken.balanceSnapshot
                                                .toFixed(2)} RON
                                        </small>

                                        <small>
                                            Token not yet verified
                                        </small>
                                    </>
                                ) : (
                                    <>
                                        <svg
                                            className="pos-scan-icon"
                                            width="64"
                                            height="64"
                                            viewBox="0 0 24 24"
                                            fill="none"
                                            stroke="currentColor"
                                            strokeWidth="1.8"
                                            strokeLinecap="round"
                                            strokeLinejoin="round"
                                            aria-hidden="true"
                                        >
                                            <path d="M4 8V6a2 2 0 0 1 2-2h2" />
                                            <path d="M16 4h2a2 2 0 0 1 2 2v2" />
                                            <path d="M20 16v2a2 2 0 0 1-2 2h-2" />
                                            <path d="M8 20H6a2 2 0 0 1-2-2v-2" />
                                            <path d="M9 12h6" />
                                        </svg>

                                        <p className="pos-token-status">
                                            No QR token loaded
                                        </p>

                                        <small>
                                            Scan an attendee QR code
                                            or use a fallback option.
                                        </small>
                                    </>
                                )}
                            </div>
                        )}

                        <button
                            type="button"
                            className="pos-secondary-button"
                            disabled={loading}
                            onClick={() =>
                                setCameraOpen((open) => !open)
                            }
                        >
                            {cameraOpen
                                ? "Stop Camera"
                                : "Open Camera"}
                        </button>

                        <button
                            type="button"
                            className="pos-secondary-button"
                            onClick={loadDemoToken}
                            disabled={
                                offline ||
                                loading ||
                                cameraOpen
                            }
                        >
                            Load Demo Token
                        </button>

                        {offline && (
                            <p className="pos-token-hint">
                                Scan an existing attendee token or
                                paste its JSON data. Demo token
                                generation requires a connection.
                            </p>
                        )}

                        <details className="pos-manual-input">
                            <summary>
                                Manual JSON Token Input
                            </summary>

                            <label htmlFor="pos-token">
                                QR token data (JSON)
                            </label>

                            <textarea
                                id="pos-token"
                                rows={5}
                                value={qrText}
                                disabled={loading || cameraOpen}
                                placeholder="Paste QR token here"
                                onChange={(event) =>
                                    setQrText(event.target.value)
                                }
                            />
                        </details>

                        {qrText && (
                            <button
                                type="button"
                                className="pos-secondary-button"
                                disabled={loading || cameraOpen}
                                onClick={() => setQrText("")}
                            >
                                Clear Token
                            </button>
                        )}
                    </div>
                </div>

                    <button
                    type="submit"
                    className="pos-primary-button pos-record-button"
                    disabled={
                        loading ||
                        cameraOpen ||
                        !queueReady ||
                        totalCents <= 0 ||
                        !previewToken ||
                        (!offline && !promoFresh)
                    }
                >
                    {loading
                        ? "Processing..."
                        : `Record Transaction · ${formatMoney(totalCents)} RON`}
                </button>

                {feedback?.kind === "error" && (
                    <div
                        className="pos-feedback pos-checkout-feedback"
                        data-kind="error"
                    >
                        {feedback.text}
                    </div>
                )}
            </form>

            {!offline && pending.length > 0 && (
                <div
                    className="pos-reconnect-banner"
                    role="status"
                >
                    <strong>Connection available</strong>

                    <span>
                        {pending.length} pending payment(s)
                        ready for synchronization.
                    </span>

                    <button
                        type="button"
                        className="pos-primary-button"
                        disabled={loading || !queueReady}
                        onClick={syncBatch}
                    >
                        Sync Pending Transactions
                    </button>
                </div>
            )}

            <div className="pos-layout pos-ledger-layout">
                <section className="pos-panel">
                    <h3>
                        Pending Transactions ({pending.length})
                    </h3>

                    {!queueReady ? (
                        <p>
                            {storageError
                                ? "Payment storage unavailable."
                                : "Loading local payment storage..."}
                        </p>
                    ) : pending.length === 0 ? (
                        <p>No pending transactions.</p>
                    ) : (
                        <ul className="pos-transaction-list">
                            {pending.map((tx) => (
                                <li key={tx.idempotencyKey}>
                                    <strong>
                                        {tx.amount.toFixed(2)} RON
                                    </strong>

                                    <span>{terminalName(tx)}</span>

                                    <small>
                                        {tx.debitWalletId}
                                    </small>

                                    <small>
                                        {formatTimestamp(
                                            tx.createdOfflineAt
                                        )}
                                    </small>

                                    <span className="pos-status-pending">
                                        Pending sync
                                    </span>

                                    {tx.verification ===
                                        "LEGACY_UNVERIFIED" && (
                                            <small>
                                                Legacy payment:
                                                awaiting server verification.
                                            </small>
                                        )}

                                    {tx.rejectedReason && (
                                        <small>
                                            Previous rejection:{" "}
                                            {tx.rejectedReason}
                                        </small>
                                    )}
                                </li>
                            ))}
                        </ul>
                    )}

                    {pending.length > 0 && (
                        <button
                            type="button"
                            className="pos-primary-button"
                            disabled={
                                offline ||
                                loading ||
                                !queueReady
                            }
                            onClick={syncBatch}
                        >
                            Sync Batch to Cloud Ledger
                        </button>
                    )}
                </section>

                <section className="pos-panel">
                    <h3>
                        Rejected Transactions ({rejected.length})
                    </h3>

                    {rejected.length === 0 ? (
                        <p>No rejected transactions.</p>
                    ) : (
                        <ul className="pos-transaction-list">
                            {rejected.map((tx) => (
                                <li
                                    key={tx.idempotencyKey}
                                    className="pos-rejected-transaction"
                                >
                                    <strong>
                                        {tx.amount.toFixed(2)} RON
                                    </strong>

                                    <span>{terminalName(tx)}</span>

                                    <small>{tx.debitWalletId}</small>

                                    <span className="pos-status-rejected">
                                        Rejected
                                    </span>

                                    <small>
                                        {tx.rejectedReason}
                                    </small>

                                    <div className="pos-transaction-actions">
                                        <button
                                            type="button"
                                            className="pos-secondary-button"
                                            disabled={
                                                loading ||
                                                !tx.qrToken
                                            }
                                            onClick={() =>
                                                retryPayment(
                                                    tx.idempotencyKey
                                                )
                                            }
                                        >
                                            Retry
                                        </button>

                                        <button
                                            type="button"
                                            className="pos-secondary-button"
                                            disabled={loading}
                                            onClick={() =>
                                                dismissPayment(
                                                    tx.idempotencyKey
                                                )
                                            }
                                        >
                                            Dismiss
                                        </button>
                                    </div>
                                </li>
                            ))}
                        </ul>
                    )}
                </section>
            </div>

            <section className="pos-panel pos-history">
                <h3>Transaction History</h3>

                <div className="pos-history-summary">
                    <span>Total confirmed payments</span>

                    <strong>
                        {formatMoney(totalSyncedCents)} RON
                    </strong>
                </div>

                {history.length === 0 ? (
                    <p>No completed transactions yet.</p>
                ) : (
                    <ul className="pos-transaction-list">
                        {history.map((tx) => (
                            <li key={tx.idempotencyKey}>
                                <div className="pos-receipt-header">
                                    <strong>
                                        {tx.amount.toFixed(2)} RON
                                    </strong>

                                    <span
                                        className={
                                            tx.status === "SYNCED"
                                                ? "pos-status-synced"
                                                : "pos-status-dismissed"
                                        }
                                    >
                                        {tx.status === "SYNCED"
                                            ? "Confirmed in ledger"
                                            : "Dismissed"}
                                    </span>
                                </div>

                                <span>{terminalName(tx)}</span>

                                <small>{tx.debitWalletId}</small>

                                <small>
                                    {formatTimestamp(
                                        tx.confirmedAt ||
                                        tx.dismissedAt
                                    )}
                                </small>

                                {tx.discountPercent > 0 && (
                                    <small>
                                        Flash discount applied:{" "}
                                        {tx.discountPercent}%
                                    </small>
                                )}

                                {tx.rejectedReason && (
                                    <small>
                                        {tx.rejectedReason}
                                    </small>
                                )}
                            </li>
                        ))}
                    </ul>
                )}
            </section>

            <footer className="pos-footer">
                <small>
                    Local storage: {storageMode || "initializing"}
                </small>

                {import.meta.env.PROD && (
                    <button
                        type="button"
                        className="pos-secondary-button"
                        disabled={offline || loading}
                        onClick={prepareShell}
                    >
                        Prepare Offline Refresh
                    </button>
                )}
            </footer>
        </section>
    );
}