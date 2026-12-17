import { useCallback, useEffect, useRef, useState } from "react";
import { QRCodeSVG } from "qrcode.react";
import { pulseVenueClient } from "../api/pulseVenueClient";

export default function AttendeeWallet() {
  const [state, setState] = useState(null);
  const [selectedWalletId, setSelectedWalletId] = useState("");
  const [token, setToken] = useState(null);
  const [secondsLeft, setSecondsLeft] = useState(0);
  const [amount, setAmount] = useState("50");
  const [autoRotate, setAutoRotate] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [connectionError, setConnectionError] = useState("");
  const [message, setMessage] = useState("");
  const pendingTopUp = useRef(null);

  const wallets = (state?.wallets || []).filter(
    wallet => wallet.role === "ATTENDEE"
  );

  const wallet =
    wallets.find(w => w.walletId === selectedWalletId) ||
    wallets[0];

  const walletId = wallet?.walletId;

  // Retrieve current backend data
  const loadState = useCallback(async () => {
    try {
      const data = await pulseVenueClient.getState();
      setState(data);
      setConnectionError("");
    } catch (err) {
      setConnectionError(err.message);
    }
  }, []);

  useEffect(() => {
    loadState();

    const interval = setInterval(loadState, 5000);

    return () => clearInterval(interval);
  }, [loadState]);

  // Generate signed payment token
  const generateToken = useCallback(async () => {
    if (!walletId) return;

    setLoading(true);
    setError("");

    try {
      const data = await pulseVenueClient.generateQr(walletId, 60);

      setToken(data);
      setSecondsLeft(
        Math.max(0, data.expiresAt - Math.floor(Date.now() / 1000))
      );
    } catch (err) {
      setError(err.message);
      setAutoRotate(false);
    } finally {
      setLoading(false);
    }
  }, [walletId]);

  // QR countdown
  useEffect(() => {
    if (!token) return;

    const interval = setInterval(() => {
      const remaining =
        token.expiresAt - Math.floor(Date.now() / 1000);

      setSecondsLeft(Math.max(0, remaining));
    }, 1000);

    return () => clearInterval(interval);
  }, [token]);

  // Automatically renew QR before expiration
  useEffect(() => {
    if (
      autoRotate &&
      token &&
      secondsLeft <= 5 &&
      !loading &&
      !connectionError
    ) {
      generateToken();
    }
  }, [
    autoRotate,
    token,
    secondsLeft,
    loading,
    connectionError,
    generateToken
  ]);

  // Add funds to selected wallet
  async function topUp(event) {
    event.preventDefault();

    const value = Number(amount);

    if (!walletId || !Number.isFinite(value) ||
        value < 0.01 || value > 10000) {
      setError("Enter a valid amount between 0.01 and 10000 RON.");
      return;
    }

    setLoading(true);
    setError("");
    setMessage("");

    const previous = pendingTopUp.current;

    const key =
      previous?.walletId === walletId && previous.amount === value
        ? previous.key
        : crypto.randomUUID();

    pendingTopUp.current = {
      walletId,
      amount: value,
      key
    };

    try {
      await pulseVenueClient.topUp(walletId, value, key);

      pendingTopUp.current = null;

      setToken(null);
      setSecondsLeft(0);

      await loadState();

      setMessage(`Successfully added ${value.toFixed(2)} RON.`);
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function copyToken() {
    try {
      await navigator.clipboard.writeText(JSON.stringify(token));
      setMessage("Payment token copied.");
    } catch {
      setError("Could not copy payment token.");
    }
  }

  const transactions = (state?.recentLedger || []).filter(
    transaction =>
      transaction.debitWalletId === walletId ||
      transaction.creditWalletId === walletId
  );

  return (
    <section className="card wallet-card">
      <h2>Attendee Wallet</h2>

      {connectionError && (
        <p role="alert">
          Connection unavailable: {connectionError}
        </p>
      )}

      <label htmlFor="wallet-selector">Select wallet</label>

      <select
        id="wallet-selector"
        value={walletId || ""}
        disabled={loading}
        onChange={event => {
          setSelectedWalletId(event.target.value);
          setToken(null);
          setSecondsLeft(0);
          setMessage("");
        }}
      >
        {wallets.map(w => (
          <option key={w.walletId} value={w.walletId}>
            {w.ownerName}
          </option>
        ))}
      </select>

      <h3>Available balance</h3>

      <p className="type-kpi">
        {wallet
          ? `${wallet.balance.toFixed(2)} ${wallet.currency}`
          : "Loading..."}
      </p>

      <form onSubmit={topUp}>
        <label htmlFor="topup-amount">Top-up amount (RON)</label>

        <input
          id="topup-amount"
          type="number"
          min="0.01"
          max="10000"
          step="0.01"
          required
          value={amount}
          onChange={event => setAmount(event.target.value)}
        />

        <button
          className="wallet-generate-button"
          disabled={loading || !walletId || !!connectionError}
        >
          Top Up Wallet
        </button>
      </form>

      <h3>Payment QR</h3>

      {token && token.walletId === walletId && secondsLeft > 0 && (
        <div className="wallet-qr">
          <div className="wallet-qr-image">
            <QRCodeSVG
              value={JSON.stringify(token)}
              size={256}
              marginSize={4}
              level="M"
              title="PulseVenue payment QR code"
            />
          </div>

          <p>Expires in {secondsLeft} seconds</p>

          <progress
            value={secondsLeft}
            max={60}
            aria-label="QR expiration countdown"
          />

          <button type="button" onClick={copyToken}>
            Copy Token JSON
          </button>
        </div>
      )}

      <button
        type="button"
        className="wallet-generate-button"
        onClick={generateToken}
        disabled={loading || !walletId || !!connectionError}
      >
        {loading ? "Processing..." : "Generate Payment QR"}
      </button>

      <label className="wallet-auto-rotate">
        <input
          type="checkbox"
          checked={autoRotate}
          onChange={event => setAutoRotate(event.target.checked)}
        />
        Automatically renew QR
      </label>

      <h3>Live Flash Discounts</h3>

      {state?.activeDiscounts?.length > 0 ? (
        state.activeDiscounts.filter(d => d.active).map(discount => (
          <div className="wallet-discount" key={discount.discountId}>
            <strong>{discount.discountPercent}% OFF</strong>
            <p>{discount.promoMessage}</p>
          </div>
        ))
      ) : (
        <p>No active discounts.</p>
      )}

      <h3>Recent Transactions</h3>

      {transactions.length > 0 ? (
        transactions.map(transaction => (
          <div className="wallet-transaction" key={transaction.entryId}>
            <span>{transaction.creditWalletId === walletId
              ? "Incoming transfer"
              : "Payment"}</span>

            <strong>
              {transaction.creditWalletId === walletId ? "+" : "-"}
              {transaction.amount.toFixed(2)} RON
            </strong>
          </div>
        ))
      ) : (
        <p>No recent transactions.</p>
      )}

      {error && <p role="alert">{error}</p>}
      {message && <p role="status">{message}</p>}
    </section>
  );
}