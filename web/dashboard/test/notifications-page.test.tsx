import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { POLL_MS, routesParams, validReference, type Notification, type Route, type RoutesPage } from "../src/notifications";

let calls: { path: string; method: string; body?: string; key?: string | null; csrf?: string | null }[];
let answers: Record<string, { status?: number; body: unknown }>;

const soon = (minutes: number) => new Date(Date.now() + minutes * 60_000).toISOString();

const items = (): Notification[] => [
  { id: "ntf_a", code: "fraud_alert.new", severity: "CRITICAL", for: "FRA", object_id: "fa_17", link: "/fraud", state: "OPEN", step: 0, created_at: soon(-2) },
  {
    id: "ntf_b",
    code: "exception.escalated",
    severity: "CRITICAL",
    for: "SUP",
    object_id: "exc_9",
    link: "/exceptions?type=EX-01",
    state: "OPEN",
    step: 1,
    created_at: soon(-1),
    ack_due_at: soon(4),
  },
  { id: "ntf_c", code: "action.pending", severity: "NORMAL", for: "SUP", object_id: "act_42", link: "/exceptions/approvals", state: "OPEN", step: 0, created_at: soon(-5) },
  {
    id: "ntf_d",
    code: "report.ready",
    severity: "NORMAL",
    for: "you",
    object_id: "run_7",
    link: "/reports/runs/run_7",
    state: "ACKNOWLEDGED",
    step: 0,
    created_at: soon(-30),
    acknowledged_at: soon(-20),
    acknowledged_by: "u_sup",
  },
];

beforeEach(() => {
  calls = [];
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": {
      body: { user_id: "u_sup", roles: ["SUP", "FRA"], modules: ["overview", "notifications"], csrf_token: "csrf-1", expires_at: "2027-01-01T00:00:00Z" },
    },
    "/api/stats": { body: { period: "today", totals: { count: 0 }, series: [] } },
    "/api/notifications/summary": { body: { open: 3, critical: 2, latest: "40" } },
    "/api/notifications": { body: { items: items(), open: 3, next_cursor: null } },
  };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({
      path: url.pathname + url.search,
      method: init?.method ?? "GET",
      body: init?.body as string | undefined,
      key: headers["Idempotency-Key"] ?? null,
      csrf: headers["X-CSRF-Token"] ?? null,
    });
    const a =
      url.pathname === "/api/actions"
        ? { body: { id: "act_r1", action: "change_notification_routes", status: "PENDING", checkers: ["ADM"] } }
        : url.pathname.endsWith("/acknowledge")
          ? { body: { ...items()[0], state: "ACKNOWLEDGED", acknowledged_by: "u_sup" } }
          : (answers[url.pathname] ?? { status: 404, body: { code: "NOT_FOUND" } });
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

describe("notification centre", () => {
  it("NT-01 the menu says how many notifications are open, asking often enough to show one within 5 seconds", async () => {
    window.history.replaceState(null, "", "/overview");
    render(<App />);
    const link = await screen.findByRole("link", { name: /Notification centre, 3 open, 2 critical/ });
    expect(link.getAttribute("href")).toBe("/notifications");
    expect(calls.some((c) => c.path === "/api/notifications/summary")).toBe(true);
    // The BFF reads its records every second and the cell every 2 seconds.
    expect(POLL_MS + 2000).toBeLessThanOrEqual(5000);
  });

  it("NT-01 the centre lists the user's notifications in words, for them or their role, and opens what each is about", async () => {
    window.history.replaceState(null, "", "/notifications");
    render(<App />);
    expect(await screen.findByRole("heading", { level: 1, name: "Notification centre" })).toBeTruthy();
    const list = await screen.findByRole("list", { name: "Notifications" });
    const rows = within(list).getAllByRole("listitem");
    expect(rows).toHaveLength(4);
    expect(rows[0]!.textContent).toContain("New fraud alert fa_17.");
    expect(rows[0]!.textContent).toContain("Critical");
    expect(rows[0]!.textContent).toContain("For FRA");
    expect(rows[2]!.textContent).toContain("Action act_42 waits for your approval.");
    expect(rows[3]!.textContent).toContain("For you");
    expect(rows[3]!.textContent).toContain("Acknowledged by u_sup");
    expect(within(rows[3]!).queryByRole("button", { name: /Acknowledge/ })).toBeNull();
    expect(calls.some((c) => c.path === "/api/notifications?state=open")).toBe(false);

    await userEvent.click(within(rows[0]!).getByRole("link", { name: "Open fa_17" }));
    expect(window.location.pathname).toBe("/fraud");
  });

  it("NT-01 acknowledging sends the CSRF token and a fresh Idempotency-Key, then reads the list again", async () => {
    window.history.replaceState(null, "", "/notifications");
    render(<App />);
    const list = await screen.findByRole("list", { name: "Notifications" });
    await userEvent.click(within(list).getByRole("button", { name: "Acknowledge fa_17" }));
    const ack = calls.filter((c) => c.method === "POST");
    expect(ack).toHaveLength(1);
    expect(ack[0]!.path).toBe("/api/notifications/ntf_a/acknowledge");
    expect(ack[0]!.csrf).toBe("csrf-1");
    expect(ack[0]!.key).toMatch(/^[0-9a-f-]{36}$/);
    expect(await screen.findByRole("status")).toBeTruthy();
    expect(calls.filter((c) => c.path === "/api/notifications").length).toBeGreaterThan(1);
  });

  it("NT-03 an escalation says it was escalated, at which step, and by when it must be acknowledged", async () => {
    window.history.replaceState(null, "", "/notifications");
    render(<App />);
    const list = await screen.findByRole("list", { name: "Notifications" });
    const row = within(list).getAllByRole("listitem")[1]!;
    expect(row.textContent).toContain("Exception exc_9 was escalated to you: nobody acknowledged it in time.");
    expect(row.textContent).toContain("Escalation step 1");
    expect(row.textContent).toMatch(/Acknowledge by/);
  });

  it("NT-01 the open view asks the BFF for open notifications only", async () => {
    window.history.replaceState(null, "", "/notifications?state=open");
    render(<App />);
    await screen.findByRole("list", { name: "Notifications" });
    expect(calls.some((c) => c.path === "/api/notifications?state=open")).toBe(true);
    expect(screen.getByRole("link", { name: "Open only" }).getAttribute("aria-current")).toBe("page");
  });
});

const routesPage = (): RoutesPage => ({
  current: {
    version: 2,
    routes: [{ recipient: "ENG_ON_CALL", min_severity: "CRITICAL", channels: ["SMS"], reference: "eng-rota", language: "ar" }],
    action_id: "act_r0",
    created_at: "2026-12-10T08:00:00Z",
  },
  history: [],
  recipients: ["ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE", "HEAD_OF_RISK", "IBURAQ_OPERATIONS", "FINANCE", "CIO", "ENG_ON_CALL"],
  allowed_actions: ["change_notification_routes"],
});

describe("notification routes", () => {
  beforeEach(() => {
    answers["/api/me"] = {
      body: { user_id: "u_adm", roles: ["ADM"], modules: ["overview", "administration", "notifications"], csrf_token: "csrf-2", expires_at: "2027-01-01T00:00:00Z" },
    };
    answers["/api/admin/settings"] = { body: { current: null, history: [], allowed_actions: [] } };
    answers["/api/admin/notification-routes"] = { body: routesPage() };
  });

  it("NT-02 the routes in force are listed, and a change is proposed as a whole table for a second administrator", async () => {
    window.history.replaceState(null, "", "/administration/settings");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Notification routes" });
    expect(table.textContent).toContain("Engineer on call");
    expect(table.textContent).toContain("SMS");
    expect(table.textContent).toContain("eng-rota");

    await userEvent.click(screen.getByRole("button", { name: "Change the routes" }));
    const form = screen.getByRole("form", { name: "Change the routes" });
    await userEvent.click(within(form).getByRole("button", { name: "Add a route" }));
    const second = within(form).getByRole("group", { name: "Route 2" });
    await userEvent.selectOptions(within(second).getByLabelText("Who"), "OPS");
    await userEvent.selectOptions(within(second).getByLabelText("From severity"), "HIGH");
    await userEvent.click(within(second).getByLabelText("Email"));
    await userEvent.type(within(second).getByLabelText("The bank's list or rota"), "rana@bank.example");
    await userEvent.type(within(form).getByLabelText(/Reason/), "new ops list");
    await userEvent.click(within(form).getByRole("button", { name: "Propose the routes" }));
    expect(within(second).getByText(/list or rota name/)).toBeTruthy();
    expect(calls.filter((c) => c.method === "POST")).toHaveLength(0);

    // Quiet hours take both ends (ADR-0070).
    await userEvent.type(within(second).getByLabelText("Quiet from"), "22:00");
    expect(within(second).getByText("Give both times, not the same, or neither.")).toBeTruthy();
    await userEvent.type(within(second).getByLabelText("Quiet until"), "07:00");
    expect(within(second).queryByText("Give both times, not the same, or neither.")).toBeNull();
    const ref = within(second).getByLabelText("The bank's list or rota");
    await userEvent.clear(ref);
    await userEvent.type(ref, "ops-list");
    await userEvent.click(within(form).getByRole("button", { name: "Propose the routes" }));
    const posted = calls.filter((c) => c.method === "POST");
    expect(posted).toHaveLength(1);
    expect(JSON.parse(posted[0]!.body!)).toEqual({
      action: "change_notification_routes",
      target: "routes",
      reason: "new ops list",
      params: {
        routes: [
          { recipient: "ENG_ON_CALL", min_severity: "CRITICAL", channels: ["SMS"], reference: "eng-rota", language: "ar" },
          { recipient: "OPS", min_severity: "HIGH", channels: ["EMAIL"], reference: "ops-list", language: "en", quiet_from: "22:00", quiet_to: "07:00" },
        ],
      },
    });
    expect(await screen.findByText(/Sent for approval. A ADM must approve/)).toBeTruthy();
  });

  it("NT-02 a reader the policy gives no change sees the routes without a button", async () => {
    answers["/api/admin/notification-routes"] = { body: { ...routesPage(), allowed_actions: [] } };
    window.history.replaceState(null, "", "/administration/settings");
    render(<App />);
    await screen.findByRole("table", { name: "Notification routes" });
    expect(screen.queryByRole("button", { name: "Change the routes" })).toBeNull();
  });

  it("NT-02 a route names the bank's list or rota, never an address or a number, and each route once", () => {
    expect(validReference("eng-rota")).toBe(true);
    expect(validReference("ops.list_2")).toBe(true);
    expect(validReference("rana@bank.example")).toBe(false);
    expect(validReference("+970599123456")).toBe(false);
    expect(validReference("0599123456")).toBe(false);
    expect(validReference("")).toBe(false);
    const r: Route = { recipient: "OPS", min_severity: "HIGH", channels: ["SMS", "EMAIL"], reference: "ops", language: "en" };
    expect(routesParams([r])).toEqual({ routes: [{ ...r, channels: ["EMAIL", "SMS"] }] });
    expect(routesParams([r, { ...r, channels: ["EMAIL", "SMS"] }])).toBeNull();
    expect(routesParams([{ ...r, channels: [] }])).toBeNull();
    expect(routesParams([])).toBeNull();
  });
});
