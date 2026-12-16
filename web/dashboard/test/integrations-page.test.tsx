import { act, render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";

let status: { status?: number; body: unknown };
let calls: string[];

beforeEach(() => {
  calls = [];
  window.history.replaceState(null, "", "/");
  status = {
    body: {
      reported: true,
      items: [
        { service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 12, latency_ms_p95: 80, last_success_at: "2027-01-13T08:00:00Z" },
        { service: "connector", state: "DOWN", state_reason: "NO_HEARTBEAT", error_rate: "1.0000", answers: 4, since: "2027-01-13T07:58:00Z" },
        { service: "iburaq", state: "OPERATIONAL", error_rate: "0.0125", answers: 80, unknown_count: 0, latency_ms_p95: 2400 },
      ],
    },
  };
  vi.stubGlobal("fetch", async (input: string) => {
    const url = new URL(input, "https://dashboard.test");
    calls.push(url.pathname);
    const routes: Record<string, { status?: number; body: unknown }> = {
      "/api/me": { body: { user_id: "u_7", roles: ["ENG"], modules: ["overview", "integrations"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } },
      "/api/stats": { body: { period: "today", totals: { count: 0 }, series: [] } },
      "/api/integrations/status": status,
    };
    const a = routes[url.pathname] ?? { status: 404, body: { code: "NOT_FOUND" } };
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("integrations", () => {
  it("IN-01 the status page shows each connection with state, last success, latency and error rate", async () => {
    window.history.replaceState(null, "", "/integrations");
    render(<App />);
    const connector = (await screen.findByRole("heading", { name: "Bank connector" })).closest("li")!;
    expect(connector).toHaveTextContent("Down");
    expect(connector).toHaveTextContent("no heartbeat in the last minute");
    expect(connector).toHaveTextContent("Failed100.00% of 4");
    const iburaq = screen.getByRole("heading", { name: "iBURAQ instant payments" }).closest("li")!;
    expect(iburaq).toHaveTextContent("Rejected1.25% of 80");
    expect(iburaq).toHaveTextContent("2400 ms");
    expect(within(screen.getByRole("main")).getAllByRole("heading", { level: 2 }).map((h) => h.textContent)).toEqual([
      "FacePal Gateway",
      "iBURAQ instant payments",
      "Bank connector",
      "Not monitored yet",
      "Planned maintenance",
    ]);
    expect(screen.getByRole("heading", { name: "Not monitored yet" }).closest("section")).toHaveTextContent("iDplus digital identity");
  });

  it("IN-01 the health strip names what is down on every page and refreshes every 30 seconds", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    window.history.replaceState(null, "", "/overview");
    render(<App />);
    const strip = await screen.findByRole("complementary", { name: "Connection health" });
    expect(within(strip).getByRole("status")).toHaveTextContent("Bank connector: Down, no heartbeat in the last minute");
    status.body = { reported: true, items: [{ service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 1 }] };
    const before = calls.filter((c) => c === "/api/integrations/status").length;
    await act(async () => vi.advanceTimersByTime(30_000));
    expect(calls.filter((c) => c === "/api/integrations/status").length).toBe(before + 1);
    expect(await within(strip).findByText("All measured connections are operational.")).toBeInTheDocument();
  });

  it("IN-01 when the gateway did not report, the page says why only the gateway is shown", async () => {
    status.body = { reported: false, items: [{ service: "gateway", state: "DOWN", state_reason: "NO_ANSWER", error_rate: "1.0000", answers: 3 }] };
    window.history.replaceState(null, "", "/integrations");
    render(<App />);
    expect(await screen.findByText(/The gateway did not answer, so iBURAQ and the bank connector cannot be shown/)).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "FacePal Gateway" }).closest("li")).toHaveTextContent("Down");
  });
});
