import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { ratePercent, shiftMonth, validMonth, validQuery, type ActivityLine, type MerchantDetail, type MerchantList } from "../src/merchants";
import { formatAmount } from "../src/money";
import { LOCALES } from "../src/i18n";

let calls: { path: string; method: string; body?: string; key?: string | null }[];
let answers: Record<string, { status?: number; body: unknown }>;
let actionStatus: { status: string; checkers: string[] };

const line = (merchant_id: string, over: Partial<ActivityLine> = {}): ActivityLine => ({
  merchant_id,
  currency: "ILS",
  payments: 40,
  payment_value: "12000.00",
  refunds: 1,
  refund_value: "150.00",
  fees: "96.00",
  net: "11754.00",
  refund_rate: "0.0250",
  risk_level: "medium",
  ...over,
});

function list(over: Partial<MerchantList> = {}): MerchantList {
  return {
    month: "2026-12",
    generated_at: "2026-12-16T03:30:00Z",
    activity_available: true,
    items: [
      {
        id: "mer_001",
        name: "Bakery Al-Quds",
        masked_account: "…4321",
        category_code: "5462",
        fee_plan: "standard",
        status: "ACTIVE",
        onboarded_at: "2026-01-05T08:00:00Z",
        terminals: 3,
        activity: [
          line("mer_001", { refunds: 3, refund_rate: "0.0750", risk_level: "high", disputes: 2, dispute_rate: "0.0500" }),
          line("mer_001", {
            currency: "USD",
            payments: 2,
            payment_value: "80.00",
            refunds: 0,
            refund_value: "0.00",
            fees: "0.64",
            net: "79.36",
            refund_rate: "0.0000",
            risk_level: "low",
            disputes: 0,
            dispute_rate: "0.0000",
          }),
        ],
        risk_level: "high",
      },
      { id: "mer_002", name: "Pharmacy Nablus", masked_account: "…9876", category_code: "5912", fee_plan: "standard", status: "SUSPENDED", terminals: 1 },
    ],
    totals: [
      { currency: "ILS", payments: 40, payment_value: "12000.00", refunds: 3, refund_value: "150.00", fees: "96.00", net: "11754.00", disputes: 2 },
      { currency: "USD", payments: 2, payment_value: "80.00", refunds: 0, refund_value: "0.00", fees: "0.64", net: "79.36" },
    ],
    next_cursor: null,
    ...over,
  };
}

function detail(over: Partial<MerchantDetail> = {}): MerchantDetail {
  return {
    ...list().items[0]!,
    month: "2026-12",
    generated_at: "2026-12-16T03:30:00Z",
    activity_available: true,
    suspensions: [
      {
        id: "sus_0",
        merchant_id: "mer_001",
        reason: "refund spike",
        created_at: "2026-10-01T08:00:00Z",
        created_by: "u_3",
        approved_by: "u_4",
        lifted_at: "2026-10-03T08:00:00Z",
        lifted_by: "u_4",
      },
    ],
    payment_counts: { CREDITED: 38, DECLINED: 2, CANCELLED: 1 },
    recent_refunds: [{ refund_id: "ref_1", payment_id: "pay_9", amount: "50.00", currency: "ILS", status: "REFUNDED", created_at: "2026-12-10T08:00:00Z" }],
    fraud_alerts: [{ id: "fa_7", type: "RISK_HIGH", priority: "P2", status: "NEW", payment_id: "pay_9", created_at: "2026-12-10T08:00:00Z", merchant_id: "mer_001" }],
    allowed_actions: ["suspend_merchant"],
    ...over,
  };
}

beforeEach(() => {
  calls = [];
  actionStatus = { status: "PENDING", checkers: ["FRM"] };
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": {
      body: { user_id: "u_7", roles: ["FRA"], modules: ["transactions", "fraud_centre", "merchants"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" },
    },
    "/api/merchants": { body: list() },
    "/api/merchants/mer_001": { body: detail() },
    "/api/merchants/mer_001/payments": {
      body: {
        items: [{ request_id: "prq_1", payment_id: "pay_1", terminal_id: "term_1", amount: "250.00", currency: "ILS", status: "CREDITED", created_at: "2026-12-12T08:00:00Z" }],
        next_cursor: null,
      },
    },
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
const gets = (prefix: string) => calls.filter((c) => c.method === "GET" && c.path.startsWith(prefix)).map((c) => c.path);

describe("merchants", () => {
  it("ME-01 the list: each merchant with the month's figures by currency, risk in words, and the totals of the statement", async () => {
    window.history.replaceState(null, "", "/merchants");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Merchants and their figures for December 2026" });
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent("Bakery Al-Quds");
    expect(rows[0]).toHaveTextContent("12,000.00 ILS");
    expect(rows[0]).toHaveTextContent("80.00 USD");
    expect(rows[0]).toHaveTextContent("7.50%");
    expect(within(rows[0]!).getByText("High risk")).toBeInTheDocument();
    expect(within(rows[0]!).getByRole("link", { name: "Bakery Al-Quds" })).toHaveAttribute("href", "/merchants/mer_001?month=2026-12");
    expect(rows[1]).toHaveTextContent("Suspended");
    expect(rows[1]).toHaveTextContent("No payments this month");

    const totals = screen.getByRole("table", { name: "December 2026 totals by currency, as on the merchant statement" });
    expect(within(totals).getByRole("row", { name: /ILS/ })).toHaveTextContent("4012,000.00 ILS3150.00 ILS96.00 ILS11,754.00 ILS2");
    expect(within(totals).getByRole("row", { name: /USD/ })).toHaveTextContent("79.36 USD");
    expect(screen.getByText(/Figures as of/)).toBeInTheDocument();
    expect(screen.getByText(/bands are provisional/)).toBeInTheDocument();
    expect(gets("/api/merchants")).toEqual(["/api/merchants?limit=50"]);
    expect(document.body.textContent).not.toMatch(/IBAN|PS[0-9]{2}[A-Z]{4}/);
  });

  it("ME-01 the month and the filters are in the URL and go to the BFF", async () => {
    window.history.replaceState(null, "", "/merchants?month=2026-11");
    render(<App />);
    await screen.findByRole("table", { name: /Merchants and their figures/ });
    expect(gets("/api/merchants")).toEqual(["/api/merchants?month=2026-11&limit=50"]);

    await userEvent.selectOptions(screen.getByLabelText("Status"), "SUSPENDED");
    await userEvent.type(screen.getByLabelText("Name or ID"), "x");
    await userEvent.click(screen.getByRole("button", { name: "Show" }));
    expect(screen.getByText("Type 2 to 80 characters, or leave it empty.")).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText("Name or ID"), "y");
    fireEvent.change(screen.getByLabelText("Billing month"), { target: { value: "2026-10" } });
    await userEvent.click(screen.getByRole("button", { name: "Show" }));
    expect(window.location.search).toBe("?month=2026-10&status=SUSPENDED&q=xy");
    await screen.findByRole("table", { name: /Merchants and their figures/ });
    expect(gets("/api/merchants").at(-1)).toBe("/api/merchants?month=2026-10&status=SUSPENDED&q=xy&limit=50");

    await userEvent.click(screen.getByRole("button", { name: "Next month" }));
    expect(window.location.search).toBe("?month=2026-11&status=SUSPENDED&q=xy");
  });

  it("ME-01 without the lakehouse the merchants are still listed and the page says the figures are missing", async () => {
    answers["/api/merchants"] = {
      body: list({ activity_available: false, generated_at: undefined, totals: [], items: list().items.map((m) => ({ ...m, activity: undefined, risk_level: undefined })) }),
    };
    window.history.replaceState(null, "", "/merchants");
    render(<App />);
    expect(await screen.findByText("This month's figures are not available right now. The merchants are listed without them.")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Bakery Al-Quds" })).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: /totals by currency/ })).toBeNull();
  });

  it("ME-02 the detail: account masked, category, fee plan, the month, counts linked to the payments, refunds, suspensions and alerts", async () => {
    window.history.replaceState(null, "", "/merchants/mer_001?month=2026-12");
    render(<App />);
    expect(await screen.findByRole("heading", { name: "Bakery Al-Quds mer_001" })).toBeInTheDocument();
    expect(gets("/api/merchants/mer_001")).toEqual(["/api/merchants/mer_001?month=2026-12"]);
    expect(screen.getByText("…4321")).toBeInTheDocument();
    expect(screen.getByText("5462")).toBeInTheDocument();
    expect(screen.getByText("standard")).toBeInTheDocument();

    const counts = screen.getByRole("table", { name: "Payment requests in the last 30 days" });
    expect(within(counts).getByRole("link", { name: "Show 38" })).toHaveAttribute("href", "/merchants/mer_001/payments?status=CREDITED");
    expect(
      within(counts)
        .getAllByRole("row")
        .slice(1)
        .map((r) => r.textContent),
    ).toEqual(["CREDITEDShow 38", "DECLINEDShow 2", "CANCELLEDShow 1"]);

    const refunds = screen.getByRole("table", { name: "Latest refunds" });
    expect(within(refunds).getByRole("link", { name: "pay_9" })).toHaveAttribute("href", "/transactions/pay_9");
    expect(screen.getByRole("table", { name: "Suspensions" })).toHaveTextContent("refund spike");
    const alerts = screen.getByRole("table", { name: "Your bank's fraud alerts on this merchant" });
    expect(within(alerts).getByRole("link", { name: "fa_7" })).toHaveAttribute("href", "/fraud/alerts/fa_7");
    expect(alerts).toHaveTextContent("High risk score");
    expect(alerts).toHaveTextContent("New");
    expect(screen.queryByRole("button", { name: "Reinstate merchant" })).toBeNull();

    await userEvent.click(within(counts).getByRole("link", { name: "Show 38" }));
    const pays = await screen.findByRole("table", { name: "Payment requests of Bakery Al-Quds" });
    expect(gets("/api/merchants/mer_001/payments")).toEqual(["/api/merchants/mer_001/payments?status=CREDITED&limit=50"]);
    expect(within(pays).getByRole("link", { name: "pay_1" })).toHaveAttribute("href", "/transactions/pay_1");
    expect(screen.getByLabelText("Status")).toHaveValue("CREDITED");
  });

  it("ME-02 the month's figures name the disputes opened on the merchant and their rate", async () => {
    window.history.replaceState(null, "", "/merchants/mer_001?month=2026-12");
    render(<App />);
    const figures = await screen.findByRole("table", { name: "Figures for December 2026" });
    const head = within(figures).getAllByRole("columnheader").map((h) => h.textContent);
    expect(head).toContain("Disputes");
    expect(head).toContain("Dispute rate");
    const [, ils, usd] = within(figures).getAllByRole("row");
    expect(within(ils!).getByRole("cell", { name: "2" })).toBeInTheDocument();
    expect(ils).toHaveTextContent("5.00%");
    expect(usd).toHaveTextContent("0.00%");
  });

  it("ME-02 an unknown merchant says so", async () => {
    window.history.replaceState(null, "", "/merchants/mer_404");
    render(<App />);
    expect(await screen.findByText("No merchant with this ID at your bank.")).toBeInTheDocument();
  });

  it("ME-03 suspending takes a reason and a fresh key, and goes to a fraud manager", async () => {
    window.history.replaceState(null, "", "/merchants/mer_001");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Suspend merchant" }));
    expect(screen.getByText(/waiting payment requests are cancelled/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(posted()).toEqual([]);
    await userEvent.type(screen.getByLabelText(/Reason \(kept/), "refund spike again");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(await screen.findByText(/Sent for approval/)).toBeInTheDocument();
    expect(posted()).toEqual([{ action: "suspend_merchant", target: "mer_001", params: {}, reason: "refund spike again", key: expect.stringMatching(/^[0-9a-f-]{36}$/) }]);
  });

  it("ME-03 reinstating names the suspension in force", async () => {
    const sus = { id: "sus_1", merchant_id: "mer_001", reason: "refund spike", created_at: "2026-12-14T08:00:00Z", created_by: "u_3", approved_by: "u_4" };
    answers["/api/merchants/mer_001"] = { body: detail({ status: "SUSPENDED", suspension: sus, suspensions: [sus], allowed_actions: ["reinstate_merchant"] }) };
    actionStatus = { status: "DONE", checkers: [] };
    window.history.replaceState(null, "", "/merchants/mer_001");
    render(<App />);
    expect(await screen.findByText(/Suspended since/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Suspend merchant" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "Reinstate merchant" }));
    await userEvent.type(screen.getByLabelText(/Reason \(kept/), "cleared by the bank");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(await screen.findByText("Reinstated. The merchant's payments are accepted again.")).toBeInTheDocument();
    expect(posted()).toEqual([
      { action: "reinstate_merchant", target: "mer_001", params: { suspension_id: "sus_1" }, reason: "cleared by the bank", key: expect.stringMatching(/^[0-9a-f-]{36}$/) },
    ]);
  });

  it("ME-03 without allowed actions there are no buttons", async () => {
    answers["/api/merchants/mer_001"] = { body: detail({ allowed_actions: [], fraud_alerts: undefined }) };
    window.history.replaceState(null, "", "/merchants/mer_001");
    render(<App />);
    await screen.findByRole("heading", { name: "Bakery Al-Quds mer_001" });
    expect(screen.queryByRole("button", { name: /Suspend|Reinstate/ })).toBeNull();
    expect(screen.queryByRole("table", { name: /fraud alerts/ })).toBeNull();
  });
});

describe("merchant helpers", () => {
  it("ME-01 the refund rate is shown as a percentage without floats", () => {
    expect(ratePercent("0.0250")).toBe("2.50%");
    expect(ratePercent("0.0000")).toBe("0.00%");
    expect(ratePercent("1.0000")).toBe("100.00%");
    expect(ratePercent("0.12345")).toBe("–");
  });

  it("ME-01 months move by whole months and are checked", () => {
    expect(shiftMonth("2026-12", 1)).toBe("2027-01");
    expect(shiftMonth("2026-01", -1)).toBe("2025-12");
    expect(validMonth("2026-13")).toBe(false);
    expect(validMonth("2026-09")).toBe(true);
    expect(validQuery("")).toBe(true);
    expect(validQuery("a")).toBe(false);
    expect(validQuery("ab")).toBe(true);
  });

  it("ME-01 a negative net is formatted from its string", () => {
    expect(formatAmount("-1234.50", "ILS", LOCALES.en)).toBe("-1,234.50 ILS");
  });
});
