import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { JourneyReplay } from "../src/components/JourneyReplay";
import { I18nContext, i18n } from "../src/i18n";
import type { JourneyEvent } from "../src/journey";
import { columnsKey, savedKey } from "../src/pages/Transactions";

type Answer = { status?: number; body: unknown };
let routes: Record<string, Answer | ((url: URL) => Answer)>;
let calls: URL[];

const me = (modules: string[]) => ({
  user_id: "u_1042",
  display_name: "Rana Haddad",
  roles: ["OPS"],
  modules,
  csrf_token: "csrf",
  expires_at: "2027-01-01T00:00:00Z",
});

const at = (ms: number) => new Date(Date.parse("2027-01-13T08:00:00Z") + ms).toISOString();
const journey: JourneyEvent[] = [
  { id: "1", type: "approval.signed", occurred_at: at(0), station: "gateway", status: "CREATED" },
  { id: "2", type: "risk.scored", occurred_at: at(0), station: "gateway", status: "AUTHORISED" },
  { id: "3", type: "payment.submitted_to_bank", occurred_at: at(800), station: "bank", status: "SUBMITTED" },
  { id: "4", type: "bank.accepted", occurred_at: at(800), station: "bank", status: "SENT" },
  { id: "5", type: "iburaq.sent", occurred_at: at(800), station: "iburaq", status: "SENT" },
  { id: "6", type: "iburaq.accepted", occurred_at: at(4200), station: "merchant", status: "CREDITED" },
  { id: "7", type: "merchant.credited", occurred_at: at(4200), station: "settled", status: "CREDITED" },
];

function mockMatchMedia(reduced: boolean) {
  window.matchMedia = ((q: string) => ({
    matches: reduced && q.includes("reduce"),
    media: q,
    addEventListener: () => {},
    removeEventListener: () => {},
  })) as unknown as typeof window.matchMedia;
}

beforeEach(() => {
  calls = [];
  window.localStorage.clear();
  window.history.replaceState(null, "", "/");
  mockMatchMedia(false);
  routes = {
    "/api/me": { body: me(["overview", "transactions", "live_monitor", "exceptions", "notifications"]) },
    "/api/stats": {
      body: {
        period: "today",
        totals: { count: 3, approved: 2, declined: 1, value: "11.05", currency: "ILS" },
        series: [
          { bucket: "2027-01-15T07:00:00Z", count: 0, value: "0.00" },
          { bucket: "2027-01-15T08:00:00Z", count: 2, value: "11.05" },
        ],
      },
    },
    "/api/payments": {
      body: {
        items: [
          { id: "pay_A", status: "CREDITED", amount: "87.50", currency: "ILS", merchant_id: "mer_001", created_at: "2027-01-13T08:00:00Z" },
          { id: "pay_B", status: "DECLINED", amount: "1250.00", currency: "ILS", merchant_id: "mer_002", created_at: "2027-01-13T07:00:00Z" },
        ],
        next_cursor: null,
        masked: true,
      },
    },
    "/api/payments/pay_A": {
      body: { id: "pay_A", status: "CREDITED", amount: "87.50", currency: "ILS", merchant_id: "mer_001", created_at: at(0), station: "settled", masked: false },
    },
    "/api/payments/pay_A/journey": { body: { items: journey, next_cursor: null } },
  };
  vi.stubGlobal("fetch", async (input: string) => {
    const url = new URL(input, "https://dashboard.test");
    calls.push(url);
    const r = routes[url.pathname];
    const a = typeof r === "function" ? r(url) : (r ?? { status: 404, body: { code: "NOT_FOUND" } });
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

const go = (path: string) => window.history.replaceState(null, "", path);

describe("shell", () => {
  it("Dashboard map: the menu shows only the modules the roles open, in BRD order and groups", async () => {
    go("/overview");
    render(<App />);
    const menu = await screen.findByRole("navigation", { name: "Dashboard menu" });
    const links = within(menu).getAllByRole("link").map((a) => a.textContent);
    expect(links).toEqual(["Overview", "Live monitor", "Transactions", "Exceptions", "Notification centre"]);
    expect(within(menu).getAllByRole("heading").map((h) => h.textContent)).toEqual(["Watch", "Investigate", "Act", "For you"]);
    expect(within(menu).getByRole("link", { name: "Overview" })).toHaveAttribute("aria-current", "page");
  });

  it("CM-03 a deep link to a module the roles do not open says Not permitted", async () => {
    go("/fraud");
    render(<App />);
    expect(await screen.findByRole("alert")).toHaveTextContent("Not permitted");
    // The shell's notification count (NT-01) is not the module's read.
    expect(calls.map((c) => c.pathname).filter((p) => p !== "/api/notifications/summary")).toEqual(["/api/me"]);
  });

  it("CM-01 Arabic lays the whole page out right to left, and the choice is kept", async () => {
    go("/overview");
    render(<App />);
    await screen.findByRole("navigation", { name: "Dashboard menu" });
    await userEvent.click(screen.getByRole("button", { name: "العربية" }));
    await waitFor(() => expect(document.documentElement.dir).toBe("rtl"));
    expect(document.documentElement.lang).toBe("ar");
    expect(screen.getByRole("heading", { level: 1 })).toHaveTextContent("نظرة عامة");
    expect(window.localStorage.getItem("facepal.dashboard.lang")).toBe("ar");
  });

  it("an ended session offers sign-in", async () => {
    routes["/api/me"] = { status: 401, body: { code: "SESSION_REQUIRED" } };
    render(<App />);
    expect(await screen.findByRole("link", { name: "Sign in" })).toHaveAttribute("href", "/auth/login");
  });

  it("the root opens the first module the roles allow", async () => {
    routes["/api/me"] = { body: me(["transactions"]) };
    render(<App />);
    await waitFor(() => expect(window.location.pathname).toBe("/transactions"));
  });
});

describe("overview", () => {
  it("OV-01 key figures come from the period's stats, money as decimal strings", async () => {
    go("/overview");
    render(<App />);
    const ledger = await screen.findByText("11.05 ILS");
    expect(ledger.closest("dl")).toHaveTextContent("Payments3");
    expect(ledger.closest("dl")).toHaveTextContent("Success rate66.7%");
  });

  it("OV-02 OV-08 changing the period asks again; refresh keeps the period and can be paused", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    go("/overview");
    render(<App />);
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    await user.selectOptions(await screen.findByRole("combobox", { name: "Period" }), "7d");
    const stats = () => calls.filter((c) => c.pathname === "/api/stats");
    await waitFor(() => expect(stats().at(-1)?.searchParams.get("period")).toBe("7d"));
    const before = stats().length;
    await act(async () => vi.advanceTimersByTime(30_000));
    await waitFor(() => expect(stats().length).toBe(before + 1));
    expect(stats().at(-1)?.searchParams.get("period")).toBe("7d");
    expect(screen.getByRole("combobox", { name: "Period" })).toHaveValue("7d");
    await user.click(screen.getByRole("button", { name: "Pause refresh" }));
    // Pausing stops the Overview's reads; the shell's notification count (NT-01) keeps coming.
    const overview = () => calls.filter((c) => c.pathname !== "/api/notifications/summary").length;
    const paused = overview();
    await act(async () => vi.advanceTimersByTime(90_000));
    expect(overview()).toBe(paused);
    expect(screen.getByText(/Refresh paused/)).toBeInTheDocument();
  });

  it("OV-03 the trend offers a table view with exact values", async () => {
    go("/overview");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Show as table" }));
    const rows = within(screen.getByRole("table")).getAllByRole("row");
    expect(rows[2]).toHaveTextContent("11.05 ILS");
  });
});

describe("transactions", () => {
  it("TX-01 a search puts the filters in the URL, so the page can be shared, and asks the BFF with them", async () => {
    go("/transactions");
    render(<App />);
    const user = userEvent.setup();
    await user.type(await screen.findByRole("textbox", { name: "Payment ID, end-to-end ID or FPID" }), "pay_A");
    await user.selectOptions(screen.getByRole("combobox", { name: "Status" }), "CREDITED");
    await user.click(screen.getByRole("button", { name: "Search" }));
    await waitFor(() => expect(window.location.search).toBe("?q=pay_A&status=CREDITED"));
    const last = calls.filter((c) => c.pathname === "/api/payments").at(-1)!;
    expect(last.searchParams.get("q")).toBe("pay_A");
    expect(last.searchParams.get("status")).toBe("CREDITED");
    expect(screen.getByText("Customer details are masked for your role.")).toBeInTheDocument();
  });

  it("TX-02 columns sort, and saved filters come back for the same user", async () => {
    go("/transactions?status=DECLINED");
    render(<App />);
    const table = await screen.findByRole("table");
    await userEvent.click(within(table).getByRole("button", { name: /Amount/ }));
    expect(within(table).getAllByRole("row")[1]).toHaveTextContent("1,250.00 ILS");
    await userEvent.click(screen.getByRole("button", { name: "Save these filters" }));
    expect(JSON.parse(window.localStorage.getItem(savedKey("u_1042"))!)).toEqual({ status: "DECLINED" });
    expect(window.localStorage.getItem(savedKey("u_other"))).toBeNull();
  });

  it("TX-02 the columns a person chooses are shown and remembered for them", async () => {
    go("/transactions");
    render(<App />);
    const table = await screen.findByRole("table");
    expect(within(table).queryByRole("columnheader", { name: "Channel" })).toBeNull();
    await userEvent.click(screen.getByText("Columns", { selector: "summary" }));
    await userEvent.click(screen.getByRole("checkbox", { name: "Channel" }));
    await userEvent.click(screen.getByRole("checkbox", { name: "Merchant" }));
    expect(within(table).getByRole("columnheader", { name: "Channel" })).toBeInTheDocument();
    expect(within(table).queryByText("mer_001")).toBeNull();
    expect(JSON.parse(window.localStorage.getItem(columnsKey("u_1042"))!)).toEqual(["status", "amount", "created_at", "channel"]);
  });

  it("TX-08 BR-11 the list is exported as it is shown, and a large one asks for approval first", async () => {
    const page = (routes["/api/payments"] as { body: object }).body;
    routes["/api/payments"] = { body: { ...page, may_export: true } };
    routes["/api/payments/export"] = { status: 409, body: { code: "EXPORT_NEEDS_APPROVAL" } };
    routes["/api/actions"] = { status: 201, body: { id: "act_1", status: "PENDING", checkers: ["SUP", "FRM"] } };
    go("/transactions?status=CREDITED");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Export CSV" }));
    const asked = calls.find((c) => c.pathname === "/api/payments/export")!;
    expect(Object.fromEntries(asked.searchParams)).toEqual({
      status: "CREDITED",
      format: "csv",
      columns: "payment_id,status,amount,currency,merchant_id,created_at",
      lang: "en",
    });
    expect(await screen.findByRole("heading", { name: "This file needs approval" })).toBeInTheDocument();
    await userEvent.type(screen.getByRole("textbox", { name: /Reason/ }), "month end");
    await userEvent.click(screen.getByRole("button", { name: "Ask for approval" }));
    expect(await screen.findByText(/SUP, FRM/)).toBeInTheDocument();
  });

  it("TX-08 a role that may not export sees no export button", async () => {
    go("/transactions");
    render(<App />);
    await screen.findByRole("table");
    expect(screen.queryByRole("button", { name: "Export CSV" })).toBeNull();
  });

  it("ASVS 8.2.2 a saved filter never keeps the free-text search, which can name a customer", async () => {
    go("/transactions?status=DECLINED&q=fp_7Hq2");
    render(<App />);
    await screen.findByRole("table");
    await userEvent.click(screen.getByRole("button", { name: "Save these filters" }));
    expect(JSON.parse(window.localStorage.getItem(savedKey("u_1042"))!)).toEqual({ status: "DECLINED" });
  });

  it("TX-03 TX-04 the detail shows the status history to the millisecond and the journey", async () => {
    go("/transactions/pay_A");
    render(<App />);
    const detail = await screen.findByRole("complementary", { name: /Payment detail/ });
    await within(detail).findByText("Merchant's bank");
    expect(within(detail).getAllByRole("listitem").some((li) => /\.800/.test(li.textContent ?? ""))).toBe(true);
    expect(within(detail).getByRole("img", { name: "pay_A, 87.50 ILS: Completed" })).toBeInTheDocument();
    expect(within(detail).getByText("3400 ms")).toBeInTheDocument(); // iBURAQ's badge
  });
});

describe("journey replay", () => {
  const replay = () =>
    render(
      <I18nContext.Provider value={i18n("en")}>
        <JourneyReplay paymentId="pay_01JF8Q2K9D4X7M5N3P2R6S8T0B" amountLabel="87.50 ILS" events={journey} />
      </I18nContext.Provider>,
    );

  it("AN-04 stepping lands exactly on each event", async () => {
    replay();
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Previous event" }));
    expect(screen.getByText("800 ms", { selector: "output" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Previous event" }));
    expect(screen.getByText("0 ms", { selector: "output" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next event" }));
    expect(screen.getByText("800 ms", { selector: "output" })).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "Speed" })).toHaveDisplayValue("1x");
  });

  it("AN-07 AN-09 the state has an icon and words, and the payment ID is masked", () => {
    replay();
    expect(screen.getByRole("img", { name: "pay_…8T0B, 87.50 ILS: Completed" })).toBeInTheDocument();
    expect(document.body.textContent).not.toContain("pay_01JF8Q2K9D4X7M5N3P2R6S8T0B");
  });

  it("AN-08 with reduced motion the journey is a step list with no moving elements", () => {
    mockMatchMedia(true);
    replay();
    const steps = screen.getByRole("list", { name: "Journey steps" });
    expect(within(steps).getAllByRole("listitem").map((li) => li.textContent)).toEqual([
      "Customer phonenot recorded",
      "FacePal Gateway800 ms, slower than 300 ms",
      "Bank0 ms",
      "iBURAQ3400 ms",
      "Merchant's bank0 ms",
      "Settled0 ms",
    ]);
    expect(document.querySelector(".dot")).toBeNull();
    expect(screen.queryByRole("button", { name: "Play" })).toBeNull();
  });
});
