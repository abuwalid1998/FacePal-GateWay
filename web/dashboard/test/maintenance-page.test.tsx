import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { isoToLocal, localToIso } from "../src/format";
import type { MaintenancePage } from "../src/administration";

let calls: { path: string; method: string; body?: string; key?: string | null }[];
let answers: Record<string, { status?: number; body: unknown }>;
let actionStatus: { status: string; checkers: string[] };

const soon = (hours: number) => new Date(Date.now() + hours * 3_600_000).toISOString();

function windows(over: Partial<MaintenancePage> = {}): MaintenancePage {
  return {
    items: [
      { id: "mw_a1", service: "connector", starts_at: soon(-1), ends_at: soon(1), state: "ACTIVE" },
      { id: "mw_b2", service: "iburaq", starts_at: soon(24), ends_at: soon(26), state: "SCHEDULED" },
      { id: "mw_c3", service: "gateway", starts_at: soon(-50), ends_at: soon(-48), cancelled_at: soon(-49), state: "CANCELLED" },
    ],
    allowed_actions: ["schedule_maintenance", "cancel_maintenance"],
    ...over,
  };
}

beforeEach(() => {
  calls = [];
  actionStatus = { status: "PENDING", checkers: ["ENG"] };
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": { body: { user_id: "u_eng", roles: ["ENG"], modules: ["overview", "integrations"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } },
    "/api/stats": { body: { period: "today", totals: { count: 0 }, series: [] } },
    "/api/integrations/status": {
      body: {
        reported: true,
        items: [
          { service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 12 },
          { service: "connector", state: "DOWN", state_reason: "NO_HEARTBEAT", error_rate: "1.0000", answers: 4, maintenance: { id: "mw_a1", ends_at: soon(1) } },
          { service: "iburaq", state: "OPERATIONAL", error_rate: "0.0000", answers: 80 },
        ],
      },
    },
    "/api/integrations/maintenance": { body: windows() },
  };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({ path: url.pathname + url.search, method: init?.method ?? "GET", body: init?.body as string | undefined, key: headers["Idempotency-Key"] ?? null });
    const a = url.pathname === "/api/actions" ? { body: { id: "act_1", action: "x", ...actionStatus } } : (answers[url.pathname] ?? { status: 404, body: { code: "NOT_FOUND" } });
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

const posted = () => calls.filter((c) => c.method === "POST").map((c) => ({ ...JSON.parse(c.body!), key: c.key }));

describe("maintenance windows", () => {
  it("IN-08 inside a declared window the service shows maintenance beside what was measured, and no alert is raised", async () => {
    window.history.replaceState(null, "", "/overview");
    render(<App />);
    expect(await screen.findByText("All measured connections are operational.")).toBeInTheDocument();

    window.history.pushState(null, "", "/integrations");
    window.dispatchEvent(new PopStateEvent("popstate"));
    const connector = (await screen.findByRole("heading", { name: "Bank connector" })).closest("li")!;
    expect(connector).toHaveTextContent("Down");
    expect(within(connector).getByText(/In a maintenance window until/)).toBeInTheDocument();
  });

  it("IN-08 the windows with their state in words; an engineer plans one for a second engineer to approve, and ends one at once", async () => {
    window.history.replaceState(null, "", "/integrations");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Maintenance windows" });
    const [active, scheduled, cancelled] = within(table).getAllByRole("row").slice(1);
    expect(active).toHaveTextContent("Bank connector");
    expect(active).toHaveTextContent("In progress");
    expect(scheduled).toHaveTextContent("Planned");
    expect(cancelled).toHaveTextContent("Ended early");
    expect(within(cancelled!).queryByRole("button")).toBeNull();

    await userEvent.click(screen.getByRole("button", { name: "Plan a window" }));
    const form = screen.getByRole("form", { name: "Plan a window" });
    await userEvent.selectOptions(within(form).getByLabelText("Service"), "iburaq");
    fireEvent.change(within(form).getByLabelText("Starts"), { target: { value: isoToLocal(soon(5)) } });
    fireEvent.change(within(form).getByLabelText("Ends"), { target: { value: isoToLocal(soon(100)) } });
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "switch upgrade");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(within(form).getByText("A window ends after it starts, in the future, at most 72 hours later.")).toBeInTheDocument();
    expect(posted()).toEqual([]);

    const ends = isoToLocal(soon(7));
    fireEvent.change(within(form).getByLabelText("Ends"), { target: { value: ends } });
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    const [p] = posted();
    expect(p).toMatchObject({ action: "schedule_maintenance", target: "iburaq", params: { starts_at: localToIso(isoToLocal(soon(5))), ends_at: localToIso(ends) } });
    expect(await screen.findByText("Sent for approval. A ENG must approve it before it runs.")).toBeInTheDocument();

    actionStatus = { status: "DONE", checkers: [] };
    await userEvent.click(within(active!).getByRole("button", { name: "End the Bank connector window" }));
    const end = screen.getByRole("form", { name: "End the Bank connector window" });
    await userEvent.type(within(end).getByLabelText("Reason (kept in the audit log)"), "done early");
    await userEvent.click(within(end).getByRole("button", { name: "Propose" }));
    expect(posted()[1]).toMatchObject({ action: "cancel_maintenance", target: "mw_a1", params: {} });
    expect(await screen.findByText("The window has ended. Alerts for this service are raised again.")).toBeInTheDocument();
  });

  it("IN-08 a reader without the engineers' permission sees the windows and no buttons", async () => {
    answers["/api/integrations/maintenance"] = { body: windows({ allowed_actions: [] }) };
    window.history.replaceState(null, "", "/integrations");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Maintenance windows" });
    expect(within(table).queryAllByRole("button")).toEqual([]);
    expect(screen.queryByRole("button", { name: "Plan a window" })).toBeNull();
  });
});
