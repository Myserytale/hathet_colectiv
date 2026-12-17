import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import App from "../App.jsx";
import AttendeeWallet from "../components/AttendeeWallet.jsx";
import BartenderPos from "../components/BartenderPos.jsx";
import OrganizerDashboard from "../components/OrganizerDashboard.jsx";
import { nowSeconds } from "../utils/offlineCrypto.js";
import { signTestQrToken } from "./testHelpers.js";

describe("PulseVenue React Components & Full User Flows (FE-10..FE-14)", () => {
  const originalFetch = globalThis.fetch;

  beforeEach(() => {
    globalThis.fetch = vi.fn();
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("FE-10: AttendeeWallet generates signed QR token, displays balance/countdown, and expires cleanly", async () => {
    vi.useFakeTimers();
    const baseMs = 1762250000 * 1000;
    vi.setSystemTime(baseMs);

    const token = await signTestQrToken({
      issuedAt: 1762250000,
      expiresAt: 1762250005, // 5-second TTL
      balanceSnapshot: 180.0,
    });

    globalThis.fetch.mockResolvedValueOnce({
      ok: true,
      status: 200,
      json: async () => token,
    });

    render(<AttendeeWallet />);
    fireEvent.click(
      screen.getByRole("button", { name: /Generate Payment Token/i })
    );

    await act(async () => {
      await Promise.resolve();
    });

    expect(screen.getByText("Alex Popescu (Attendee)")).toBeInTheDocument();
    expect(screen.getByText("180.00 RON")).toBeInTheDocument();
    expect(screen.getByText(/Expires in 5 seconds/i)).toBeInTheDocument();
    expect(screen.getByTitle(/PulseVenue payment QR code/i)).toBeInTheDocument();

    // Advance clock past TTL -> QR must transition to expired state
    await act(async () => {
      vi.advanceTimersByTime(6000);
    });

    expect(screen.getByText("Token expired")).toBeInTheDocument();
    expect(
      screen.getByText(/QR code expired\. Generate a new payment token\./i)
    ).toBeInTheDocument();
  });

  it("FE-11: AttendeeWallet surfaces an accessible alert when token generation fails", async () => {
    globalThis.fetch.mockResolvedValueOnce({
      ok: false,
      status: 500,
      json: async () => ({ error: "Server unavailable" }),
    });

    render(<AttendeeWallet />);
    fireEvent.click(
      screen.getByRole("button", { name: /Generate Payment Token/i })
    );

    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(/Failed to generate payment token/i);
  });

  it("FE-12: BartenderPos verifies signed QR offline, queues in IndexedDB, and syncs batch on reconnect", async () => {
    const now = nowSeconds();
    const validToken = await signTestQrToken({
      nonce: "pos_flow_n1",
      issuedAt: now - 5,
      expiresAt: now + 300,
      balanceSnapshot: 180.0,
    });

    let syncedPayloads = [];
    globalThis.fetch.mockImplementation(async (url, options = {}) => {
      if (String(url).includes("/api/v1/state")) {
        return {
          ok: true,
          status: 200,
          json: async () => ({ activeDiscounts: [] }),
        };
      }
      if (String(url).includes("/api/v1/transactions/sync")) {
        const body = JSON.parse(options.body);
        syncedPayloads.push(body);
        return {
          ok: true,
          status: 200,
          json: async () => ({
            posTerminalId: body.posTerminalId,
            syncedCount: body.transactions.length,
            skippedDuplicates: 0,
            rejectedReasons: [],
          }),
        };
      }
      throw new Error(`Unexpected fetch URL: ${url}`);
    });

    render(<BartenderPos />);

    // Wait for IndexedDB storage initialization
    await waitFor(() => {
      expect(screen.getByText(/Local storage: indexedDB/i)).toBeInTheDocument();
    });

    // 1. Enable offline outage simulation
    const outageToggle = screen.getByRole("checkbox", {
      name: /Simulate Network Outage/i,
    });
    fireEvent.click(outageToggle);
    expect(screen.getByText("OFFLINE POS MODE")).toBeInTheDocument();

    // 2. Select Beer (+20.00 RON) and paste signed QR token JSON
    fireEvent.click(screen.getByRole("button", { name: /Beer/i }));
    fireEvent.change(screen.getByLabelText(/QR token data \(JSON\)/i), {
      target: { value: JSON.stringify(validToken) },
    });

    expect(screen.getByText("QR token loaded")).toBeInTheDocument();

    // 3. Record offline payment (local WebCrypto HMAC verification, zero network requests)
    const recordBtn = screen.getByRole("button", {
      name: /Record Transaction · 20\.00 RON/i,
    });
    await waitFor(() => expect(recordBtn).not.toBeDisabled());
    fireEvent.click(recordBtn);

    await waitFor(() => {
      expect(
        screen.getByText(/Payment verified locally and saved for sync\./i)
      ).toBeInTheDocument();
    });
    expect(
      screen.getByRole("heading", { name: /Pending Transactions \(1\)/i })
    ).toBeInTheDocument();

    // 4. Restore connectivity & synchronize pending batch to cloud ledger
    fireEvent.click(outageToggle);
    const syncBannerBtn = await screen.findByRole("button", {
      name: /Sync Pending Transactions/i,
    });
    fireEvent.click(syncBannerBtn);

    await waitFor(() => {
      expect(screen.getByText("Confirmed in ledger")).toBeInTheDocument();
    });
    expect(syncedPayloads).toHaveLength(1);
    expect(syncedPayloads[0].posTerminalId).toBe("POS_NORTH_01");
    expect(syncedPayloads[0].transactions[0].amount).toBe(20);
    expect(syncedPayloads[0].transactions[0].qrToken.nonce).toBe("pos_flow_n1");
  });

  it("FE-13: OrganizerDashboard renders H3 zone occupancy, triggers BOTTLENECK + 20% Flash Discount, and resets", async () => {
    globalThis.fetch
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => ({
          status: "processed",
          activeDiscountsCount: 1,
          discounts: [
            {
              discountId: "FD_Z_BAR_NORTH_Z_BAR_SOUTH",
              congestedZoneId: "Z_BAR_NORTH",
              targetZoneId: "Z_BAR_SOUTH",
              discountPercent: 20,
              promoMessage:
                "Crowd alert at North Main Bar (93% full)! Head to South Chill Bar for 20% OFF!",
              active: true,
            },
          ],
        }),
      })
      .mockResolvedValueOnce({
        ok: true,
        status: 200,
        json: async () => ({
          status: "processed",
          activeDiscountsCount: 0,
          discounts: [],
        }),
      });

    render(<OrganizerDashboard />);

    expect(screen.getByText("Main Stage Arena")).toBeInTheDocument();
    expect(screen.getByText("North Main Bar")).toBeInTheDocument();
    expect(screen.getByText("ELEVATED")).toBeInTheDocument();

    // Push North Main Bar slider to 14,000 / 15,000 (93.3% >= 85% BOTTLENECK)
    const slider = screen.getByLabelText(/North Main Bar — Simulated Attendance/i);
    fireEvent.change(slider, { target: { value: "14000" } });

    fireEvent.click(
      screen.getByRole("button", { name: /Simulate Crowd Congestion/i })
    );

    await waitFor(() => {
      expect(screen.getByText(/Flash Discount: 20% OFF/i)).toBeInTheDocument();
    });
    expect(screen.getByText("BOTTLENECK")).toBeInTheDocument();
    expect(
      screen.getByText(/Head to South Chill Bar for 20% OFF!/i)
    ).toBeInTheDocument();

    // Reset simulation clears bottleneck & active discounts
    fireEvent.click(screen.getByRole("button", { name: /Reset Simulation/i }));
    await waitFor(() => {
      expect(
        screen.queryByText(/Flash Discount: 20% OFF/i)
      ).not.toBeInTheDocument();
    });
  });

  it("FE-14: App 3-tab navigation switches cleanly across Attendee, Offline POS, and Organizer views", async () => {
    globalThis.fetch.mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ activeDiscounts: [] }),
    });

    render(<App />);
    expect(
      screen.getByRole("heading", { name: /Attendee Wallet/i })
    ).toBeInTheDocument();

    fireEvent.click(
      screen.getByRole("button", { name: /2\. Bartender Tablet POS/i })
    );
    expect(
      await screen.findByRole("heading", { name: /Bartender Tablet POS/i })
    ).toBeInTheDocument();

    fireEvent.click(
      screen.getByRole("button", { name: /3\. Organizer H3 Grid/i })
    );
    expect(
      await screen.findByRole("heading", { name: /Organizer Dashboard/i })
    ).toBeInTheDocument();
  });
});
