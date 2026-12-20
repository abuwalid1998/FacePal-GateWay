import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";

type Answer = { status?: number; body: unknown };
type Call = { url: URL; method: string; headers: Record<string, string>; body?: unknown };
let routes: Record<string, Answer | ((c: Call) => Answer)>;
let calls: Call[];

const payment = (over: Record<string, unknown> = {}) => ({
  id: "pay_C",
  status: "CREDITED",
  amount: "120.00",
  currency: "ILS",
  merchant_id: "mer_001",
  created_at: "2027-01-11T09:00:00Z",
  funding_source_type: "card_token",
  masked: false,
  recalls: [],
  refunds: [],
  allowed_actions: ["open_dispute"],
  ...over,
});

beforeEach(() => {
  calls = [];
  window.history.replaceState(null, "", "/transactions/pay_C");
  window.matchMedia = ((q: string) => ({ matches: false, media: q, addEventListener: () => {}, removeEventListener: () => {} })) as unknown as typeof window.matchMedia;
  routes = {
    "/api/me": { body: { user_id: "u_2001", roles: ["OPS"], modules: ["overview", "transactions"], csrf_token: "csrf-9", expires_at: "2027-01-01T00:00:00Z" } },
    "/api/payments": { body: { items: [], next_cursor: null } },
    "/api/payments/pay_C": { body: payment() },
    "/api/payments/pay_C/journey": { body: { items: [] } },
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

describe("open a dispute from the payment", () => {
  it("EX-08 the form needs a kind, a channel and a note, then opens the dispute once", async () => {
    routes["POST /api/actions"] = (c) => ({ status: 201, body: { id: "act_9", status: "EXECUTED", checkers: [], ...(c.body as object) } });
    render(<App />);
    const detail = await screen.findByRole("complementary");
    await userEvent.click(await within(detail).findByRole("button", { name: "Open a dispute" }));
    const form = within(detail).getByRole("form", { name: "Open a dispute" });
    await userEvent.click(within(form).getByRole("button", { name: "Open the dispute" }));
    expect(within(form).getByText("Choose what the customer reports and where they raised it.")).toBeInTheDocument();
    expect(calls.some((c) => c.method === "POST")).toBe(false);

    await userEvent.selectOptions(within(form).getByRole("combobox", { name: "What the customer reports" }), "unauthorised");
    await userEvent.selectOptions(within(form).getByRole("combobox", { name: "Where the customer raised it" }), "call_centre");
    await userEvent.type(within(form).getByRole("textbox", { name: /Card scheme case number/ }), "CB-77");
    await userEvent.type(within(form).getByRole("textbox", { name: "Case note for the history" }), "customer says the card was stolen");
    await userEvent.click(within(form).getByRole("button", { name: "Open the dispute" }));

    expect(await within(detail).findByText("Dispute opened. Work it from the Exceptions queue.")).toBeInTheDocument();
    const posts = calls.filter((c) => c.method === "POST" && c.url.pathname === "/api/actions");
    expect(posts).toHaveLength(1);
    expect(posts[0]!.body).toEqual({
      action: "open_dispute",
      target: "pay_C",
      params: { kind: "unauthorised", channel: "call_centre", scheme_reference: "CB-77" },
      reason: "customer says the card was stolen",
    });
    expect(posts[0]!.headers["X-CSRF-Token"]).toBe("csrf-9");
    expect(posts[0]!.headers["Idempotency-Key"]).toBeTruthy();
  });

  it("EX-08 an account payment asks for no card scheme case, and nothing is offered when the BFF does not allow it", async () => {
    routes["/api/payments/pay_C"] = { body: payment({ funding_source_type: "account" }) };
    const { unmount } = render(<App />);
    const detail = await screen.findByRole("complementary");
    await userEvent.click(await within(detail).findByRole("button", { name: "Open a dispute" }));
    expect(within(detail).queryByRole("textbox", { name: /Card scheme case number/ })).toBeNull();
    unmount();

    routes["/api/payments/pay_C"] = { body: payment({ allowed_actions: [] }) };
    render(<App />);
    const again = await screen.findByRole("complementary");
    await within(again).findByText("pay_C");
    expect(within(again).queryByRole("button", { name: "Open a dispute" })).toBeNull();
  });
});
