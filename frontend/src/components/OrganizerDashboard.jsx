import { useCallback, useEffect, useState } from "react";
import { pulseVenueClient } from "../api/pulseVenueClient";

export default function OrganizerDashboard() {
  const [state, setState] = useState(null);
  const [agentCount, setAgentCount] = useState(80000);
  const [surgeZone, setSurgeZone] = useState("");
  const [zoneCounts, setZoneCounts] = useState({});
  const [report, setReport] = useState(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [connectionError, setConnectionError] = useState("");

  const zones = state?.zones || [];
  const discounts = (state?.activeDiscounts || []).filter(
    discount => discount.active
  );
  const ledger = state?.recentLedger || [];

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

  async function runSimulation() {
    setLoading(true);
    setError("");

    try {
      const data = await pulseVenueClient.runWave(
        agentCount,
        surgeZone || null
      );

      setReport(data.report);
      setZoneCounts({});

      await loadState();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  async function updateTelemetry() {
    setLoading(true);
    setError("");

    try {
      await pulseVenueClient.simulateTick(zoneCounts);

      setZoneCounts({});

      await loadState();
    } catch (err) {
      setError(err.message);
    } finally {
      setLoading(false);
    }
  }

  const bottlenecks = zones.filter(
    zone => zone.status === "BOTTLENECK"
  ).length;

  const statusIcons = {
    NORMAL: "✓",
    ELEVATED: "!",
    BOTTLENECK: "⚠"
  };

  return (
    <section className="card organizer-dashboard">
      <h2>Organizer Dashboard</h2>

      <p>Live venue occupancy and crowd management.</p>

      {connectionError && (
        <p role="alert">
          Connection unavailable: {connectionError}
        </p>
      )}

      <div className="organizer-kpis">
        <div>
          <span>Tracked attendees</span>
          <strong>
            {(state?.totalAttendeesTracked || 0).toLocaleString()}
          </strong>
        </div>

        <div>
          <span>Bottlenecks</span>
          <strong>{bottlenecks}</strong>
        </div>

        <div>
          <span>Active discounts</span>
          <strong>{discounts.length}</strong>
        </div>
      </div>

      <h3>80,000-Agent Crowd Simulator</h3>

      <div className="organizer-simulation-controls">
        <label htmlFor="agent-count">
          Number of attendees
        </label>

        <select
          id="agent-count"
          value={agentCount}
          disabled={loading}
          onChange={event => setAgentCount(Number(event.target.value))}
        >
          <option value={8000}>8,000 attendees</option>
          <option value={80000}>80,000 attendees</option>
        </select>

        <label htmlFor="surge-zone">
          Surge zone
        </label>

        <select
          id="surge-zone"
          value={surgeZone}
          disabled={loading}
          onChange={event => setSurgeZone(event.target.value)}
        >
          <option value="">None — distributed crowd</option>

          {zones.map(zone => (
            <option key={zone.zoneId} value={zone.zoneId}>
              {zone.name}
            </option>
          ))}
        </select>

        <button
          className="wallet-generate-button"
          onClick={runSimulation}
          disabled={loading || !state || !!connectionError}
        >
          {loading
            ? "Processing..."
            : `Run ${agentCount.toLocaleString()}-Agent Wave`}
        </button>
      </div>

      {report && (
        <div className="organizer-report">
          <h3>Simulation Report</h3>

          <p>Wave: {report.tickNumber}</p>

          <p>
            Simulated attendees:{" "}
            {report.totalAgentsSimulated.toLocaleString()}
          </p>

          <p>Execution time: {report.elapsedMillis} ms</p>

          <p>
            Bottlenecks triggered:{" "}
            {report.bottlenecksTriggered.length}
          </p>

          <p>Active discounts: {report.activeDiscountsCount}</p>

          <p>
            Synced transactions:{" "}
            {report.sampleBatchTransactionsSynced}
          </p>
        </div>
      )}

      <h3>Live H3 Zones</h3>

      <div className="organizer-grid">
        {zones.map(zone => (
          <div
            key={zone.zoneId}
            className={`organizer-zone organizer-zone--${zone.status.toLowerCase()}`}
          >
            <h3>{zone.name}</h3>

            <code className="h3-index">{zone.h3Index}</code>

            <p className="type-kpi">
              {(zone.occupancyRatio * 100).toFixed(1)}%
            </p>

            <p>
              {zone.currentCount.toLocaleString()} /{" "}
              {zone.capacity.toLocaleString()} attendees
            </p>

            <span className={`venue-status venue-status--${zone.status.toLowerCase()}`}>
              {statusIcons[zone.status]} {zone.status}
            </span>

            <progress
              value={Math.min(zone.currentCount, zone.capacity)}
              max={zone.capacity}
              aria-label={`${zone.name} occupancy`}
            />

            <label htmlFor={`count-${zone.zoneId}`}>
              Simulated headcount
            </label>

            <input
              id={`count-${zone.zoneId}`}
              type="number"
              min="0"
              step="1"
              value={zoneCounts[zone.zoneId] ?? zone.currentCount}
              disabled={loading}
              onChange={event => {
                const count = Number(event.target.value);

                if (Number.isInteger(count) && count >= 0) {
                  setZoneCounts(previous => ({
                    ...previous,
                    [zone.zoneId]: count
                  }));
                }
              }}
            />
          </div>
        ))}
      </div>

      <button
        className="wallet-generate-button"
        onClick={updateTelemetry}
        disabled={
          loading ||
          !!connectionError ||
          Object.keys(zoneCounts).length === 0
        }
      >
        Update Crowd Telemetry
      </button>

      <h3>Live Flash Discounts</h3>

      {discounts.length > 0 ? (
        discounts.map(discount => (
          <div
            key={discount.discountId}
            className="wallet-discount"
          >
            <strong>{discount.discountPercent}% OFF</strong>
            <p>{discount.promoMessage}</p>
          </div>
        ))
      ) : (
        <p>No active flash discounts.</p>
      )}

      <h3>Recent Ledger Transactions</h3>

      {ledger.length > 0 ? (
        ledger.slice(0, 10).map(transaction => (
          <div
            key={transaction.entryId}
            className="wallet-transaction"
          >
            <span>
              {transaction.debitWalletId} →{" "}
              {transaction.creditWalletId}
            </span>

            <strong>
              {transaction.amount.toFixed(2)} RON
            </strong>
          </div>
        ))
      ) : (
        <p>No recent transactions.</p>
      )}

      {error && <p role="alert">{error}</p>}
    </section>
  );
}