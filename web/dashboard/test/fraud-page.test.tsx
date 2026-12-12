import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { falsePositiveRate, flashes, proposalProblem, queueOrder, slaDue, truePositiveRate, type Alert, type Rule } from "../src/fraud";
import { openTasks } from "../src/pages/FraudCases";

let calls: {
  path: string;
  method: string;
  body?: string;
  key?: string | null;
}[];
let answers: Record<string, { status?: number; body: unknown }>;
let actionStatus: { status: string; checkers: string[] };

const inMinutes = (n: number) => new Date(Date.now() + n * 60_000).toISOString();
const SHA = "3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b";

function alerts(): Alert[] {
  return [
    {
      id: "fa_2",
      type: "RISK_HIGH",
      priority: "P2",
      status: "IN_REVIEW",
      assignee: "u_9",
      payment_id: "pay_02",
      score: 74,
      band: "HIGH",
      acknowledged_at: inMinutes(-5),
      ack_due_at: inMinutes(5),
      resolve_due_at: inMinutes(200),
    },
    {
      id: "fa_1",
      type: "RISK_CRITICAL",
      priority: "P1",
      status: "NEW",
      payment_id: "pay_01",
      score: 93,
      band: "CRITICAL",
      amount: "1250.00",
      currency: "ILS",
      ack_due_at: inMinutes(3),
      resolve_due_at: inMinutes(58),
    },
    {
      id: "fa_3",
      type: "WATCHLIST_HIT",
      priority: "P2",
      status: "CLOSED_GENUINE",
      watchlist_kind: "device",
      closed_at: inMinutes(-30),
    },
  ];
}

const openCase = {
  id: "fcs_1",
  status: "INVESTIGATING",
  title: "Card testing at mer_017",
  payment_ids: ["pay_01", "pay_02"],
  parties: {
    fpids: ["fpid_…X9Q", "fpid_ABC123"],
    device_ids: ["dev_…T0B"],
    merchant_ids: ["mer_017"],
  },
  created_at: inMinutes(-120),
  entries: [
    { id: "fce_1", kind: "created", at: inMinutes(-120), actor: "u_7" },
    {
      id: "fce_2",
      kind: "task",
      at: inMinutes(-100),
      actor: "u_7",
      text: "Call the customer",
      task_id: "fce_2",
    },
    {
      id: "fce_3",
      kind: "evidence",
      at: inMinutes(-90),
      actor: "u_7",
      evidence: { name: "statement.pdf", reference: "DMS-4471", sha256: SHA },
    },
    { id: "fce_4", kind: "note", at: inMinutes(-80), actor: "u_7" },
  ],
  allowed_actions: ["update_fraud_case", "add_case_entry", "refer_case_to_compliance", "close_case_as_fraud", "block_customer", "request_recall"],
};

beforeEach(() => {
  calls = [];
  actionStatus = { status: "DONE", checkers: [] };
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": {
      body: {
        user_id: "u_7",
        roles: ["FRA"],
        modules: ["transactions", "fraud_centre"],
        csrf_token: "c",
        expires_at: "2027-01-01T00:00:00Z",
      },
    },
    "/api/fraud/alerts": {
      body: {
        items: alerts(),
        next_cursor: null,
        allowed_actions: ["update_fraud_alert", "create_fraud_case"],
      },
    },
    "/api/payments/pay_01/risk": {
      body: {
        score: 93,
        band: "CRITICAL",
        model_version: "risk-1.4.0",
        reasons: ["New device", "Night-time high value"],
        reason_details: [
          { code: "NEW_DEVICE", text: "New device", points: 22 },
          {
            code: "NIGHT_HIGH_VALUE",
            text: "Night-time high value",
            points: 18,
          },
        ],
        action: "DECLINE",
        rules_version: "rules-7",
      },
    },
    "/api/fraud/holds": {
      body: {
        items: [
          {
            payment_id: "pay_09",
            amount: "990.00",
            currency: "ILS",
            merchant_id: "mer_004",
            risk_band: "HIGH",
            held_at: inMinutes(-3),
            hold_until: inMinutes(12),
          },
        ],
        allowed_actions: ["decide_hold"],
      },
    },
    "/api/fraud/cases": {
      body: {
        items: [{ ...openCase, entries: undefined, open_tasks: 1 }],
        allowed_actions: ["create_fraud_case"],
      },
    },
    "/api/fraud/cases/fcs_1": { body: openCase },
    "/api/fraud/watchlists": {
      body: {
        entries: [
          {
            kind: "device",
            value: "dev_A1B2C3",
            reason: "stolen phone",
            added_at: inMinutes(-600),
            added_by: "u_7",
          },
          { kind: "merchant", value: "mer_017", expires_at: inMinutes(-1) },
        ],
        masked: false,
        allowed_actions: ["update_watchlists"],
      },
    },
    "/api/fraud/rules": {
      body: {
        items: [
          {
            id: "limits.ILS.max_payment",
            description: "Largest single payment",
            value: "5000.00",
            unit: "amount",
            currency: "ILS",
            level: "bank",
            stricter: "lower",
            facepal_limit: "20000.00",
          },
          {
            id: "bands.high_from",
            description: "High band starts at",
            value: "70",
            unit: "score",
            level: "model",
            stricter: "lower",
            facepal_limit: "80",
          },
        ],
        allowed_actions: ["propose_rule_change"],
      },
    },
    "/api/fraud/stats": {
      body: {
        total: 12,
        open: 4,
        closed_fraud: 3,
        closed_genuine: 5,
        median_minutes_to_close: 42,
        breached: 1,
        by_type: { RISK_HIGH: 7, WATCHLIST_HIT: 5 },
        by_priority: { P1: 2, P2: 10 },
        value_saved: [{ currency: "ILS", amount: "15400.00" }],
      },
    },
  };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({
      path: url.pathname + url.search,
      method: init?.method ?? "GET",
      body: init?.body as string | undefined,
      key: headers["Idempotency-Key"] ?? null,
    });
    const a =
      url.pathname === "/api/actions"
        ? { body: { id: "act_1", action: "x", ...actionStatus } }
        : (answers[url.pathname] ?? {
            status: 404,
            body: { code: "NOT_FOUND" },
          });
    return new Response(JSON.stringify(a.body), {
      status: a.status ?? 200,
      headers: { "Content-Type": "application/json" },
    });
  });
});

afterEach(() => vi.unstubAllGlobals());

const posted = () => calls.filter((c) => c.method === "POST").map((c) => ({ ...JSON.parse(c.body!), key: c.key }));

describe("fraud centre", () => {
  it("FD-01 the queue puts the nearest service level first and flags the unassigned P1", async () => {
    window.history.replaceState(null, "", "/fraud");
    render(<App />);
    await screen.findAllByText("Nobody");
    const table = screen.getByRole("table", {
      name: "Alerts, the nearest service level first",
    });
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows[0]).toHaveTextContent("P1");
    expect(rows[0]).toHaveTextContent("Take: due in 2 min");
    expect(rows[0]).toHaveTextContent("Nobody");
    expect(rows[0]).toHaveClass("fd-flash");
    expect(rows[1]).toHaveTextContent("Resolve: due in 3 h 19 min");
    expect(rows[1]).not.toHaveClass("fd-flash");
    expect(rows[2]).toHaveTextContent("Closed as genuine");
    expect(screen.getByText(/1 priority 1 alerts have nobody on them/)).toBeInTheDocument();

    await userEvent.selectOptions(screen.getByLabelText("Priority"), "P1");
    await userEvent.selectOptions(screen.getByLabelText("Alert type"), "RISK_CRITICAL");
    await userEvent.click(screen.getByRole("button", { name: "Search" }));
    expect(calls.map((c) => c.path)).toContain("/api/fraud/alerts?priority=P1&type=RISK_CRITICAL&limit=100");
  });

  it("FD-01 taking an alert is an action with the analyst as assignee, a reason and a fresh key", async () => {
    window.history.replaceState(null, "", "/fraud/alerts/fa_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Take this alert" }));
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(screen.getByText("Give a reason before sending.")).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText(/Reason/), "on shift");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(await screen.findByText("Taken. The alert is in review with you.")).toBeInTheDocument();
    expect(posted()).toEqual([
      {
        action: "update_fraud_alert",
        target: "fa_1",
        params: { status: "IN_REVIEW", assignee: "u_7" },
        reason: "on shift",
        key: expect.stringMatching(/^[0-9a-f-]{36}$/),
      },
    ]);
  });

  it("FD-04 an alert opens a case for its payment, carrying the alert", async () => {
    window.history.replaceState(null, "", "/fraud/alerts/fa_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Open a case" }));
    await userEvent.type(screen.getByLabelText(/Reason/), "same device as last week");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    await screen.findByText("Case opened. It is in the case list.");
    expect(posted()[0]).toMatchObject({
      action: "create_fraud_case",
      target: "pay_01",
      params: { alert_ids: ["fa_1"] },
    });
  });

  it("FD-02 the score panel shows the score, band, model version and reasons with their points", async () => {
    window.history.replaceState(null, "", "/fraud/alerts/fa_1");
    render(<App />);
    const panel = (await screen.findByRole("heading", { name: "Fraud score" })).closest("section")!;
    expect(panel).toHaveTextContent("93out of 100◆ CriticalDeclined");
    expect(
      within(panel)
        .getAllByRole("listitem")
        .map((li) => li.textContent),
    ).toEqual(["New device+22", "Night-time high value+18"]);
    expect(panel).toHaveTextContent("Model risk-1.4.0, rules rules-7");
  });

  it("FD-02 the panel is not there at all for roles without fraud scores", async () => {
    answers["/api/payments/pay_01/risk"] = {
      status: 403,
      body: { code: "NOT_PERMITTED" },
    };
    window.history.replaceState(null, "", "/fraud/alerts/fa_1");
    render(<App />);
    await screen.findByRole("button", { name: "Take this alert" });
    expect(calls.some((c) => c.path === "/api/payments/pay_01/risk")).toBe(true);
    expect(screen.queryByRole("heading", { name: "Fraud score" })).toBeNull();
  });

  it("FD-03 a held payment shows the time left and is declined through decide_hold", async () => {
    window.history.replaceState(null, "", "/fraud/holds");
    render(<App />);
    const row = (await screen.findByRole("link", { name: "pay_09" })).closest("tr")!;
    expect(row).toHaveTextContent(/1[12]:\d\d/);
    expect(row).toHaveTextContent("990.00 ILS");
    await userEvent.click(within(row).getByRole("button", { name: "Decline held payment pay_09" }));
    await userEvent.type(screen.getByLabelText(/Reason/), "customer denies it");
    await userEvent.click(screen.getByRole("button", { name: "Decline" }));
    await screen.findByText("Declined. The customer is told.");
    expect(posted()[0]).toMatchObject({
      action: "decide_hold",
      target: "pay_09",
      params: { decision: "decline" },
      reason: "customer denies it",
    });
  });

  it("FD-04 a case shows its payments, parties, open tasks and a timeline of references only", async () => {
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    const detail = (await screen.findByRole("heading", { name: /Case fcs_1/ })).closest("aside")!;
    expect(
      await within(detail).findByRole("heading", {
        name: "Payments (2 of at most 500)",
      }),
    ).toBeInTheDocument();
    expect(within(detail).getByRole("link", { name: "pay_01" })).toHaveAttribute("href", "/transactions/pay_01");
    expect(detail).toHaveTextContent("fpid_…X9Q");
    expect(detail).toHaveTextContent(`statement.pdf DMS-4471 SHA-256 ${SHA}`);
    expect(detail).toHaveTextContent("Text withheld for your role.");
    expect(within(detail).getByRole("heading", { name: "Open tasks" }).nextElementSibling).toHaveTextContent("Call the customer");
    expect(document.querySelector("input[type=file]")).toBeNull();
  });

  it("FD-04 evidence is a reference and a SHA-256, checked before it is sent", async () => {
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Add to the case" }));
    await userEvent.click(screen.getByLabelText("Evidence reference"));
    await userEvent.type(screen.getByLabelText("File name"), "cctv.mp4");
    await userEvent.type(screen.getByLabelText("Reference in the bank's store"), "DMS-4480");
    await userEvent.type(screen.getByLabelText("SHA-256 of the file"), "abc");
    await userEvent.type(screen.getByLabelText(/Reason/), "footage from the shop");
    await userEvent.click(screen.getByRole("button", { name: "Add" }));
    expect(screen.getByText(/a SHA-256 of 64 hexadecimal characters/)).toBeInTheDocument();
    expect(posted()).toEqual([]);
    await userEvent.clear(screen.getByLabelText("SHA-256 of the file"));
    await userEvent.type(screen.getByLabelText("SHA-256 of the file"), SHA.toUpperCase());
    await userEvent.click(screen.getByRole("button", { name: "Add" }));
    await screen.findByText("Added to the timeline.");
    expect(posted()[0]).toMatchObject({
      action: "add_case_entry",
      target: "fcs_1",
      params: {
        kind: "evidence",
        evidence: { name: "cctv.mp4", reference: "DMS-4480", sha256: SHA },
      },
    });
  });

  it("FD-05 case actions offer only unmasked parties, and a recall goes out with the fraud reason", async () => {
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Block, recall or suspend" }));
    const targets = () =>
      within(screen.getByLabelText("For"))
        .getAllByRole("option")
        .map((o) => o.textContent);
    expect(
      within(screen.getByLabelText("Action"))
        .getAllByRole("option")
        .map((o) => o.textContent),
    ).toEqual(["Block the customer", "Request a recall of a payment"]);
    expect(targets()).toEqual(["Choose…", "fpid_ABC123"]);
    await userEvent.selectOptions(screen.getByLabelText("Action"), "request_recall");
    expect(targets()).toEqual(["Choose…", "pay_01", "pay_02"]);
    await userEvent.selectOptions(screen.getByLabelText("For"), "pay_02");
    await userEvent.type(screen.getByLabelText(/Reason/), "confirmed card testing");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    await screen.findByText("Done. The change is in the history.");
    expect(posted()[0]).toMatchObject({
      action: "request_recall",
      target: "pay_02",
      params: { reason_code: "FRAD" },
    });
  });

  it("FD-05 blocking a case's customer says why: fraud suspected (CU-03)", async () => {
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Block, recall or suspend" }));
    await userEvent.selectOptions(screen.getByLabelText("For"), "fpid_ABC123");
    await userEvent.type(screen.getByLabelText(/Reason/), "confirmed takeover");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    await screen.findByText("Done. The change is in the history.");
    expect(posted()[0]).toMatchObject({ action: "block_customer", target: "fpid_ABC123", params: { scope: "customer", reason_code: "FRAUD_SUSPECTED" } });
  });

  it("FD-06 closing takes a reason code and waits for a fraud manager or compliance", async () => {
    actionStatus = { status: "PENDING", checkers: ["FRM", "CMP"] };
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Close the case" }));
    await userEvent.type(screen.getByLabelText(/Reason/), "customer confirmed the takeover");
    await userEvent.click(screen.getByRole("button", { name: "Send for approval" }));
    expect(screen.getByText("Choose a closure reason.")).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByLabelText("Closure reason"), "ACCOUNT_TAKEOVER");
    await userEvent.click(screen.getByRole("button", { name: "Send for approval" }));
    expect(await screen.findByText("Sent for approval. A FRM, CMP must approve it before it runs.")).toBeInTheDocument();
    expect(posted()[0]).toMatchObject({
      action: "close_case_as_fraud",
      target: "fcs_1",
      params: { status: "CONFIRMED_FRAUD", closure_reason: "ACCOUNT_TAKEOVER" },
    });
  });

  it("FD-06 a closed case offers reopening only when the BFF allows it", async () => {
    answers["/api/fraud/cases/fcs_1"] = {
      body: {
        ...openCase,
        status: "CONFIRMED_FRAUD",
        closure_reason: "FF-07",
        approver: "u_3",
        allowed_actions: ["refer_case_to_compliance"],
      },
    };
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    expect(await screen.findByText("Impostor")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Reopen the case" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Add to the case" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Mark done" })).toBeNull();
  });

  it("FD-10 referring a case to compliance names what the report draft holds", async () => {
    window.history.replaceState(null, "", "/fraud/cases/fcs_1");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Refer to compliance" }));
    expect(screen.getByText(/suspicious transaction report draft with every payment and party/)).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText(/Reason/), "pattern across two merchants");
    await userEvent.click(screen.getByRole("button", { name: "Refer" }));
    expect(await screen.findByText("Referred. The report draft lists the case's 2 payments and its parties.")).toBeInTheDocument();
    expect(posted()[0]).toMatchObject({
      action: "refer_case_to_compliance",
      target: "fcs_1",
      params: {},
    });
  });

  it("FD-07 watchlist changes are kept on the page until the whole list is sent", async () => {
    window.history.replaceState(null, "", "/fraud/watchlists");
    render(<App />);
    expect(await screen.findByText("(expired, ignored)")).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByLabelText("List"), "fpid");
    await userEvent.type(screen.getByLabelText("ID"), "fpid_ZZ9");
    await userEvent.type(screen.getByLabelText("Why"), "mule account");
    await userEvent.click(screen.getByRole("button", { name: "Add to the list" }));
    await userEvent.click(screen.getByRole("button", { name: "Remove mer_017" }));
    expect(screen.getByText("Not sent yet")).toBeInTheDocument();
    expect(posted()).toEqual([]);
    await userEvent.click(screen.getByRole("button", { name: "Send the lists" }));
    await userEvent.type(screen.getByLabelText(/Reason/), "weekly review");
    await userEvent.click(screen.getAllByRole("button", { name: "Send the lists" }).pop()!);
    await screen.findByText(/matches the new lists from the next payment/);
    expect(posted()[0]).toMatchObject({
      action: "update_watchlists",
      target: "watchlists",
      params: {
        entries: [
          { kind: "device", value: "dev_A1B2C3", reason: "stolen phone" },
          { kind: "fpid", value: "fpid_ZZ9", reason: "mule account" },
        ],
      },
    });
  });

  it("FD-07 masked roles see the lists but cannot change them", async () => {
    answers["/api/fraud/watchlists"] = {
      body: {
        entries: [{ kind: "device", value: "dev_…3C" }],
        masked: true,
        allowed_actions: [],
      },
    };
    window.history.replaceState(null, "", "/fraud/watchlists");
    render(<App />);
    expect(await screen.findByText(/masked for your role, so you cannot change the lists/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Remove/ })).toBeNull();
    expect(screen.queryByLabelText("ID")).toBeNull();
  });

  it("FD-08 a proposal looser than FacePal allows is not sent; one within the limit waits for the fraud manager", async () => {
    actionStatus = { status: "PENDING", checkers: ["FRM"] };
    window.history.replaceState(null, "", "/fraud/rules");
    render(<App />);
    const row = (await screen.findByText("Largest single payment")).closest("tr")!;
    expect(row).toHaveTextContent("5,000.00 ILS20,000.00 ILS at mostBank");
    await userEvent.click(
      within(row).getByRole("button", {
        name: "Propose a change to Largest single payment",
      }),
    );
    await userEvent.type(screen.getByLabelText("New value (ILS)"), "25000");
    await userEvent.type(screen.getByLabelText(/Justification/), "seasonal high-value sales");
    await userEvent.click(screen.getByRole("button", { name: "Send for approval" }));
    expect(screen.getByText("That is looser than FacePal allows.")).toBeInTheDocument();
    expect(posted()).toEqual([]);
    await userEvent.clear(screen.getByLabelText("New value (ILS)"));
    await userEvent.type(screen.getByLabelText("New value (ILS)"), "7500.50");
    await userEvent.click(screen.getByRole("button", { name: "Send for approval" }));
    expect(await screen.findByText("Sent for approval. A FRM must approve it before it runs.")).toBeInTheDocument();
    expect(posted()[0]).toMatchObject({
      action: "propose_rule_change",
      target: "limits.ILS.max_payment",
      params: { proposed_value: "7500.50", currency: "ILS" },
      reason: "seasonal high-value sales",
    });
  });

  it("FD-09 statistics show the rates, time to close and value saved", async () => {
    window.history.replaceState(null, "", "/fraud/stats");
    render(<App />);
    expect(await screen.findByText("37.5%")).toBeInTheDocument();
    expect(screen.getByText("62.5%")).toBeInTheDocument();
    expect(screen.getByText("42 min")).toBeInTheDocument();
    expect(screen.getByText("15,400.00 ILS")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Alerts by type" }).nextElementSibling).toHaveTextContent("High risk score7Watchlist match5");
  });

  it("FD-02 a payment's detail in Transactions carries the score panel", async () => {
    answers["/api/payments/pay_01"] = {
      body: {
        id: "pay_01",
        status: "DECLINED",
        amount: "1250.00",
        currency: "ILS",
        created_at: inMinutes(-5),
        masked: false,
      },
    };
    answers["/api/payments"] = { body: { items: [], next_cursor: null } };
    window.history.replaceState(null, "", "/transactions/pay_01");
    render(<App />);
    expect(await screen.findByRole("heading", { name: "Fraud score" })).toBeInTheDocument();
  });
});

describe("fraud centre rules", () => {
  const rule = (r: Partial<Rule>): Rule => ({
    id: "r",
    description: "r",
    value: "5000.00",
    unit: "amount",
    currency: "ILS",
    stricter: "lower",
    facepal_limit: "20000.00",
    ...r,
  });

  it("FD-08 proposals compare as decimal strings in the stricter direction", () => {
    expect(proposalProblem(rule({}), "20000")).toBeNull();
    expect(proposalProblem(rule({}), "20000.01")).toBe("limit");
    expect(proposalProblem(rule({}), "5000")).toBe("same");
    expect(proposalProblem(rule({}), "1e5")).toBe("format");
    expect(proposalProblem(rule({}), "10.555")).toBe("format");
    expect(
      proposalProblem(
        rule({
          unit: "minutes",
          value: "15",
          stricter: "lower",
          facepal_limit: "15",
        }),
        "20",
      ),
    ).toBe("limit");
    expect(
      proposalProblem(
        rule({
          unit: "hours",
          value: "24",
          stricter: "higher",
          facepal_limit: "24",
        }),
        "12",
      ),
    ).toBe("limit");
    expect(
      proposalProblem(
        rule({
          unit: "hours",
          value: "24",
          stricter: "higher",
          facepal_limit: "24",
        }),
        "48",
      ),
    ).toBeNull();
    expect(proposalProblem(rule({ unit: "points" }), "2.5")).toBe("format");
  });

  it("FD-09 rates use integer arithmetic and say nothing when nothing closed", () => {
    expect(truePositiveRate({ closed_fraud: 1, closed_genuine: 2 })).toBe("33.3%");
    expect(falsePositiveRate({ closed_fraud: 1, closed_genuine: 2 })).toBe("66.7%");
    expect(truePositiveRate({ closed_fraud: 0, closed_genuine: 0 })).toBe("–");
  });

  it("FD-01 the countdown is to acknowledgement until taken, then to resolution; closed alerts have none", () => {
    const [taken, fresh, closed] = alerts();
    expect(slaDue(fresh!)?.kind).toBe("ack");
    expect(slaDue(taken!)?.kind).toBe("resolve");
    expect(slaDue(closed!)).toBeNull();
    expect(
      alerts()
        .sort(queueOrder)
        .map((a) => a.id),
    ).toEqual(["fa_1", "fa_2", "fa_3"]);
    expect(flashes(fresh!)).toBe(true);
    expect(flashes({ ...fresh!, assignee: "u_1" })).toBe(false);
  });

  it("FD-04 a task stays open until a task_done names it", () => {
    const entries = [
      { id: "e1", kind: "task" as const, at: "", task_id: "e1" },
      { id: "e2", kind: "task" as const, at: "", task_id: "e2" },
      { id: "e3", kind: "task_done" as const, at: "", task_id: "e1" },
    ];
    expect(openTasks(entries).map((e) => e.id)).toEqual(["e2"]);
  });
});
