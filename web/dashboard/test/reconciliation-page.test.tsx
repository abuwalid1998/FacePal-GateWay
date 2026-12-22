import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";

let calls: string[];
let runsAnswer: { status?: number; body: unknown };

const runs = {
  items: [
    { id: "rcr_3", business_date: "2026-12-11", rail: "card", status: "MATCHED", matched: 40, breaks: 0 },
    { id: "rcr_2", business_date: "2026-12-10", status: "BREAKS", matched: 11, breaks: 2 },
    { id: "rcr_1", business_date: "2026-12-09", status: "FAILED", matched: 0, breaks: 0 },
  ],
  next_cursor: null,
};
const breaks: Record<string, unknown> = {
  rcr_2: {
    items: [
      { id: "rcb_1", run_id: "rcr_2", payment_id: "pay_01", end_to_end_id: "FPL20261210A", kind: "missing_in_iburaq", exception_id: "ex_01" },
      { id: "rcb_2", run_id: "rcr_2", end_to_end_id: "FPL20261210B", kind: "missing_in_facepal" },
    ],
  },
  rcr_3: { items: [] },
};

beforeEach(() => {
  calls = [];
  runsAnswer = { body: runs };
  window.history.replaceState(null, "", "/");
  vi.stubGlobal("fetch", async (input: string) => {
    const url = new URL(input, "https://dashboard.test");
    calls.push(url.pathname + url.search);
    const routes: Record<string, { status?: number; body: unknown }> = {
      "/api/me": { body: { user_id: "u_7", roles: ["OPS"], modules: ["overview", "exceptions"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } },
      "/api/stats": { body: { period: "today", totals: { count: 0 }, series: [] } },
      "/api/integrations/status": { body: { reported: true, items: [] } },
      "/api/reconciliation/runs": runsAnswer,
      "/api/reconciliation/breaks": { body: breaks[url.searchParams.get("run_id") ?? ""] ?? { items: [] } },
    };
    const a = routes[url.pathname] ?? { status: 404, body: { code: "NOT_FOUND" } };
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

describe("reconciliation", () => {
  it("RS-01 lists the runs with words for each status and opens the newest run with breaks", async () => {
    window.history.replaceState(null, "", "/exceptions/reconciliation");
    render(<App />);
    const table = (await screen.findByRole("link", { name: "2026-12-11" })).closest("table")!;
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows.map((r) => r.textContent)).toEqual(["2026-12-11Card (acquirers)✓ Matched400", "2026-12-10Account (iBURAQ)! Breaks found112", "2026-12-09Account (iBURAQ)× Stopped, will retry00"]);
    const detail = (await screen.findByRole("heading", { name: /Breaks on/ })).closest("section")!;
    expect(detail).toHaveTextContent("2026-12-10");
    expect(await within(detail).findByText("Missing from the iBURAQ file")).toBeInTheDocument();
    expect(within(detail).getByRole("link", { name: "pay_01" })).toHaveAttribute("href", "/transactions/pay_01");
    expect(within(detail).getByRole("link", { name: "ex_01" })).toHaveAttribute("href", "/exceptions/ex_01");
    expect(detail).toHaveTextContent("Not at FacePal");
    expect(calls).toContain("/api/reconciliation/breaks?run_id=rcr_2&limit=200");
  });

  it("RS-01 choosing another run shows its breaks, or says everything matched", async () => {
    window.history.replaceState(null, "", "/exceptions/reconciliation");
    render(<App />);
    await userEvent.click(await screen.findByRole("link", { name: "2026-12-11" }));
    expect(window.location.search).toBe("?run=rcr_3");
    expect(await screen.findByText("Every record matched. Nothing to work.")).toBeInTheDocument();
  });

  it("RS-01 a role the policy refuses sees not permitted", async () => {
    runsAnswer = { status: 403, body: { code: "NOT_PERMITTED" } };
    window.history.replaceState(null, "", "/exceptions/reconciliation");
    render(<App />);
    expect(await screen.findByRole("alert")).toHaveTextContent("Not permitted");
  });
});
