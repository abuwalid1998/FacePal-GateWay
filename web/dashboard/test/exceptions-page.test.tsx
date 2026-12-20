import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import type { ActionView, ExceptionItem } from "../src/exceptions";

type Answer = { status?: number; body: unknown };
type Call = { url: URL; method: string; headers: Record<string, string>; body?: unknown };
let routes: Record<string, Answer | ((c: Call) => Answer)>;
let calls: Call[];

const minutes = (n: number) => new Date(Date.now() + n * 60_000).toISOString();

const items = (): ExceptionItem[] => [
  {
    id: "ex_1",
    type: "EX-02",
    payment_id: "pay_A",
    status: "OPEN",
    due_at: minutes(-10),
    raised_at: minutes(-40),
    amount: "87.50",
    currency: "ILS",
    payment_status: "REJECTED",
    payment_reason_code: "AB05",
    history: [{ at: minutes(-40), after_status: "OPEN", reason: "AB05" }],
    allowed_actions: ["retry_technical_reject", "update_exception"],
  },
  {
    id: "ex_2",
    type: "EX-08",
    payment_id: "pay_B",
    owner: "u_1042",
    status: "IN_PROGRESS",
    due_at: minutes(180),
    amount: "1250.00",
    currency: "ILS",
    history: [],
    allowed_actions: ["request_recall", "request_refund", "update_exception"],
    dispute: { kind: "unauthorised", channel: "call_centre", scheme_reference: "CB-77" },
  },
];

const pending = (id: string, action: string, over: Partial<ActionView> = {}): ActionView => ({
  id,
  action,
  target: "pay_B",
  params: {},
  reason: "customer disputes",
  maker_id: "u_2001",
  maker_role: "OPS",
  status: "PENDING",
  checkers: ["SUP"],
  moves_money: true,
  created_at: minutes(-5),
  expires_at: minutes(60),
  may_decide: true,
  ...over,
});

beforeEach(() => {
  calls = [];
  window.history.replaceState(null, "", "/");
  window.matchMedia = ((q: string) => ({ matches: false, media: q, addEventListener: () => {}, removeEventListener: () => {} })) as unknown as typeof window.matchMedia;
  routes = {
    "/api/me": { body: { user_id: "u_1042", roles: ["SUP"], modules: ["overview", "exceptions"], csrf_token: "csrf-1", expires_at: "2027-01-01T00:00:00Z" } },
    "/api/stats": { body: { period: "today", totals: { count: 0 }, series: [] } },
    "/api/exceptions": { body: { items: items(), next_cursor: null } },
  };
  vi.stubGlobal("fetch", async (input: string, init: RequestInit = {}) => {
    const call: Call = {
      url: new URL(input, "https://dashboard.test"),
      method: init.method ?? "GET",
      headers: (init.headers ?? {}) as Record<string, string>,
      body: init.body ? JSON.parse(String(init.body)) : undefined,
    };
    calls.push(call);
    const r = routes[`${call.method} ${call.url.pathname}`] ?? routes[call.url.pathname];
    const a = typeof r === "function" ? r(call) : (r ?? { status: 404, body: { code: "NOT_FOUND" } });
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

const go = (path: string) => window.history.replaceState(null, "", path);
const posts = (path: string) => calls.filter((c) => c.method === "POST" && c.url.pathname === path);

describe("exceptions queue", () => {
  it("RS-02 the queue asks for open exceptions and marks those past their service level", async () => {
    go("/exceptions");
    render(<App />);
    const row = (await screen.findByRole("link", { name: /Technical reject/ })).closest("tr")!;
    expect(calls.find((c) => c.url.pathname === "/api/exceptions")?.url.searchParams.get("status")).toBe("OPEN,IN_PROGRESS,AWAITING_APPROVAL");
    const overdue = within(row).getByText(/overdue by 10 min/);
    expect(overdue).toHaveClass("overdue");
    const later = within(screen.getByRole("link", { name: /Customer dispute/ }).closest("tr")!).getByText(/due in 2 h 5\d min|due in 3 h 0 min/);
    expect(later).not.toHaveClass("overdue");
    expect(screen.getByText(/1 past their service level/)).toBeInTheDocument();
    expect(within(row).getByText("87.50 ILS", { normalizer: (s) => s.replace(/\s/g, " ") })).toBeInTheDocument();
  });

  it("RS-02 a type filter goes in the URL and to the BFF", async () => {
    go("/exceptions");
    render(<App />);
    await userEvent.selectOptions(await screen.findByRole("combobox", { name: "Type" }), "EX-08");
    await waitFor(() => expect(window.location.search).toBe("?type=EX-08"));
    await waitFor(() => expect(calls.at(-1)?.url.searchParams.get("type")).toBe("EX-08"));
  });

  it("RS-03 RS-08 the detail offers only the fixes the BFF allowed, and shows the history", async () => {
    go("/exceptions/ex_1");
    render(<App />);
    const detail = await screen.findByRole("complementary");
    await within(detail).findByRole("heading", { name: /EX-02 Technical reject/ });
    const buttons = within(detail)
      .getAllByRole("button")
      .map((b) => b.textContent);
    expect(buttons).toEqual(["Send the payment again", "Assign to me", "Start work", "Mark resolved"]);
    expect(within(detail).queryByRole("button", { name: "Write off" })).toBeNull();
    expect(within(detail).getByRole("list")).toHaveTextContent("Open");
  });

  it("RS-08 a fix needs a reason; it is sent once with the CSRF token and an Idempotency-Key", async () => {
    routes["POST /api/actions"] = (c) => ({ status: 201, body: { ...pending("act_1", "request_recall"), params: (c.body as { params: object }).params } });
    go("/exceptions/ex_2");
    render(<App />);
    const detail = await screen.findByRole("complementary");
    await userEvent.click(await within(detail).findByRole("button", { name: "Request a recall" }));
    await userEvent.click(within(detail).getByRole("button", { name: "Send" }));
    expect(within(detail).getByText("Give a reason before sending.")).toBeInTheDocument();
    expect(posts("/api/actions")).toHaveLength(0);

    await userEvent.selectOptions(within(detail).getByRole("combobox", { name: "Recall reason" }), "DUPL");
    await userEvent.type(within(detail).getByRole("textbox", { name: /Reason/ }), "paid twice at the till");
    await userEvent.click(within(detail).getByRole("button", { name: "Send" }));
    await waitFor(() => expect(posts("/api/actions")).toHaveLength(1));
    const sent = posts("/api/actions")[0]!;
    expect(sent.headers["X-CSRF-Token"]).toBe("csrf-1");
    expect(sent.headers["Idempotency-Key"]).toMatch(/^[0-9a-f-]{36}$/);
    expect(sent.body).toEqual({ action: "request_recall", target: "pay_B", params: { reason_code: "DUPL" }, reason: "paid twice at the till" });
    expect(await within(detail).findByRole("status")).toHaveTextContent("Sent for approval. A SUP must approve it");
  });
});

describe("approvals inbox", () => {
  it("EX-08 a dispute shows what the customer reported, and is resolved only with an outcome", async () => {
    routes["POST /api/actions"] = (c) => ({ status: 201, body: { ...pending("act_2", "update_exception"), status: "EXECUTED", params: (c.body as { params: object }).params } });
    go("/exceptions/ex_2");
    render(<App />);
    const detail = await screen.findByRole("complementary");
    expect(await within(detail).findByText("Not authorised by the customer, call centre")).toBeInTheDocument();
    expect(within(detail).getByText("CB-77")).toBeInTheDocument();
    await userEvent.click(within(detail).getByRole("button", { name: "Mark resolved" }));
    await userEvent.type(within(detail).getByRole("textbox", { name: /Reason/ }), "merchant refunded the customer");
    await userEvent.click(within(detail).getByRole("button", { name: "Send" }));
    expect(within(detail).getByText("Choose how the dispute ended.")).toBeInTheDocument();
    expect(posts("/api/actions")).toHaveLength(0);
    await userEvent.selectOptions(within(detail).getByRole("combobox", { name: "Outcome" }), "refunded");
    await userEvent.click(within(detail).getByRole("button", { name: "Send" }));
    await within(detail).findByText("Done. The change is in the history.");
    expect(posts("/api/actions")[0]!.body).toMatchObject({ action: "update_exception", target: "ex_2", params: { status: "RESOLVED", outcome: "refunded" } });
  });

  it("RS-05 shows what the reader may decide, approves one kind at a time in bulk", async () => {
    routes["/api/actions"] = {
      body: [
        pending("act_1", "request_recall"),
        pending("act_2", "request_recall", { target: "pay_C" }),
        pending("act_3", "request_refund", { params: { amount: "20.00", currency: "ILS" } }),
        pending("act_4", "write_off_exception", { may_decide: false }),
        pending("act_5", "request_refund", { maker_id: "u_1042", may_decide: false }),
      ],
    };
    routes["POST /api/actions/approve-bulk"] = (c) => ({ body: (c.body as { ids: string[] }).ids.map((id) => ({ id, status: "DONE" })) });
    go("/exceptions/approvals");
    render(<App />);
    const decide = (await screen.findByRole("heading", { name: "For you to decide" })).closest("section")!;
    await within(decide).findAllByRole("checkbox");
    expect(calls.find((c) => c.url.pathname === "/api/actions")?.url.searchParams.get("status")).toBe("PENDING");
    const boxes = within(decide).getAllByRole("checkbox");
    expect(boxes).toHaveLength(3);
    expect(decide).not.toHaveTextContent("Write-off");

    await userEvent.click(boxes[0]!);
    expect(within(decide).getByRole("checkbox", { name: /Select Refund/ })).toBeDisabled();
    await userEvent.click(within(decide).getByRole("checkbox", { name: "Select Recall for pay_C" }));
    await userEvent.click(within(decide).getByRole("button", { name: "Approve selected (2)" }));
    await waitFor(() => expect(posts("/api/actions/approve-bulk")).toHaveLength(1));
    expect(posts("/api/actions/approve-bulk")[0]!.body).toEqual({ ids: ["act_1", "act_2"] });
    expect(await screen.findByText("2 approved.")).toBeInTheDocument();

    const mine = screen.getByRole("heading", { name: "Your requests waiting" }).closest("section")!;
    expect(mine).toHaveTextContent("Refund");
    expect(within(mine).getByRole("button", { name: "Withdraw" })).toBeInTheDocument();
  });

  it("RS-05 rejecting asks for a note for the maker", async () => {
    routes["/api/actions"] = { body: [pending("act_1", "request_recall")] };
    routes["POST /api/actions/act_1/reject"] = { body: { ...pending("act_1", "request_recall"), status: "REJECTED" } };
    go("/exceptions/approvals");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Reject" }));
    await userEvent.click(screen.getByRole("button", { name: "Reject" }));
    expect(screen.getByText("Write a note for the maker.")).toBeInTheDocument();
    expect(posts("/api/actions/act_1/reject")).toHaveLength(0);
    await userEvent.type(screen.getByRole("textbox", { name: "Why reject it?" }), "wrong payment");
    await userEvent.click(screen.getByRole("button", { name: "Reject" }));
    await waitFor(() => expect(posts("/api/actions/act_1/reject")[0]?.body).toEqual({ note: "wrong payment" }));
  });
});

describe("overview", () => {
  it("RS-02 the overview lists the exceptions nearest their service level when the roles open Exceptions", async () => {
    go("/overview");
    render(<App />);
    const panel = (await screen.findByRole("heading", { name: "Needs attention" })).closest("section")!;
    expect(await within(panel).findByText(/1 already past it/)).toBeInTheDocument();
    expect(within(panel).getByRole("link", { name: /EX-02 Technical reject/ })).toHaveAttribute("href", "/exceptions/ex_1");
    expect(calls.find((c) => c.url.pathname === "/api/exceptions")?.url.searchParams.get("limit")).toBe("5");
  });

  it("the overview shows no exceptions panel to roles without the module", async () => {
    routes["/api/me"] = { body: { user_id: "u_9", roles: ["AUD"], modules: ["overview"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } };
    go("/overview");
    render(<App />);
    await screen.findByRole("heading", { name: "Payments over time" });
    expect(screen.queryByRole("heading", { name: "Needs attention" })).toBeNull();
    expect(calls.some((c) => c.url.pathname === "/api/exceptions")).toBe(false);
  });
});
