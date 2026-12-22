import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";

const run = {
  id: "rpr_0123456789abcdef01234567",
  report_id: "RP-01",
  from: "2027-01-12",
  to: "2027-01-12",
  time_zone: "Asia/Hebron",
  requested_by: "u_7",
  requested_name: "Rana Haddad",
  requested_at: "2027-01-13T08:00:00Z",
  row_count: 1,
  sha256: "9f".repeat(32),
  regulatory: false,
  keep_until: "2028-02-13T08:00:00Z",
  watermark: "Requested by Rana Haddad (u_7) at 2027-01-13T08:00:00Z. Confidential: for the bank's staff only.",
  columns: ["date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate", "credited_value"],
  rows: [["2027-01-12", "account", "ILS", "1203", "1180", "20", "3", "0.9809", "74250.00"]],
};

const rp23 = {
  ...run,
  id: "rpr_fedcba9876543210fedcba98",
  report_id: "RP-23",
  from: "2026-11-01",
  to: "2026-11-30",
  generated_at: "2026-12-12T03:30:07Z",
  columns: ["billing_month", "merchant_id", "currency", "payments", "payment_value", "fees", "fee_differences"],
  rows: [["2026-11-01", "mer_001", "ILS", "2", "150.00", "1.35", "0"]],
};

const custom = {
  id: "rpc_0123456789abcdef01234567",
  name: "Value by currency",
  report_id: "RP-01",
  shape: { columns: [], filters: [], group_by: ["currency"], sums: ["credited_value"] },
};

const schedule = {
  id: "rps_1",
  report_id: "RP-01",
  frequency: "weekly",
  weekday: 7,
  time: "07:30",
  period: "last_7_days",
  format: "pdf",
  language: "en",
  recipients: ["SUP"],
  sftp: true,
  status: "ACTIVE",
  next_at: "2027-01-17T05:30:00Z",
  last_run_id: run.id,
  last_outcome: "OK",
};
let schedules: unknown[];

let posts: { path: string; headers: Record<string, string>; body: unknown }[];
let postAnswer: { status: number; body: unknown };

beforeEach(() => {
  posts = [];
  schedules = [];
  postAnswer = { status: 201, body: run };
  window.history.replaceState(null, "", "/");
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    if (init?.method === "POST") {
      posts.push({ path: url.pathname, headers: init.headers as Record<string, string>, body: JSON.parse(init.body as string) });
      return new Response(postAnswer.status === 204 ? null : JSON.stringify(postAnswer.body), { status: postAnswer.status, headers: { "Content-Type": "application/json" } });
    }
    const routes: Record<string, unknown> = {
      "/api/me": { user_id: "u_7", display_name: "Rana Haddad", roles: ["OPS"], modules: ["reports"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" },
      "/api/reports": {
        items: [
          { id: "RP-01", group: "payments", available: true, regulatory: false, columns: run.columns, summable: ["payments", "credited", "credited_value"] },
          { id: "RP-02", group: "payments", available: false, regulatory: false },
          { id: "RP-05", group: "payments", available: true, regulatory: false },
          { id: "RP-09", group: "face", available: false, regulatory: false },
          { id: "RP-23", group: "money", available: true, regulatory: false },
        ],
      },
      "/api/reports/schedules": { items: schedules },
      "/api/reports/schedules/options": { recipients: ["OPS", "SUP"], sftp: true, time_zone: "Asia/Hebron" },
      "/api/reports/custom": { items: [custom] },
      "/api/reports/runs": { items: [run] },
      [`/api/reports/runs/${run.id}`]: run,
      [`/api/reports/runs/${rp23.id}`]: rp23,
    };
    const body = routes[url.pathname];
    return new Response(JSON.stringify(body ?? { code: "NOT_FOUND" }), { status: body ? 200 : 404, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

describe("reports", () => {
  it("RP-F1 the catalogue groups the user's reports and marks those that come later", async () => {
    window.history.replaceState(null, "", "/reports");
    render(<App />);
    const payments = (await screen.findByRole("heading", { name: "Payments and operations" })).closest("div")!;
    expect(within(payments).getByRole("link", { name: "RP-01 Daily payments summary" })).toBeInTheDocument();
    expect(within(payments).queryByRole("link", { name: /RP-02/ })).toBeNull();
    expect(within(payments).getByText("Hourly volume and peak load").closest("li")).toHaveTextContent("Comes in a later release");
    expect(screen.getByRole("heading", { name: "Face recognition" })).toBeInTheDocument();
    expect(screen.getByText("Choose a report from the list to run it.")).toBeInTheDocument();
    const history = screen.getByRole("heading", { name: "Your runs" }).closest("section")!;
    expect(within(history).getByRole("link", { name: "RP-01 Daily payments summary" })).toHaveAttribute("href", `/reports/runs/${run.id}`);
    expect(within(history).getByRole("link", { name: /Download CSV/ })).toHaveAttribute("href", `/api/reports/runs/${run.id}/file`);
    expect(within(history).getByRole("link", { name: "Download Excel RP-01 2027-01-12" })).toHaveAttribute("href", `/api/reports/runs/${run.id}/file?format=xlsx&lang=en`);
  });

  it("RP-F1 a run checks the period, sends one Idempotency-Key with the CSRF token, and opens the result", async () => {
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports?report=RP-01");
    render(<App />);
    const form = (await screen.findByRole("heading", { name: "RP-01 Daily payments summary", level: 2 })).closest("form")!;
    const from = within(form).getByLabelText("From");
    await user.clear(from);
    await user.type(from, "2027-01-20");
    await user.click(within(form).getByRole("button", { name: "Run report" }));
    expect(within(form).getByText(/Choose a start and end date, in order/)).toBeInTheDocument();
    expect(posts).toHaveLength(0);

    await user.clear(from);
    await user.type(from, "2027-01-01");
    const to = within(form).getByLabelText("To");
    await user.clear(to);
    await user.type(to, "2027-01-12");
    await user.type(within(form).getByLabelText("Merchant ID (optional)"), "mer_001");
    await user.click(within(form).getByRole("button", { name: "Run report" }));
    await waitFor(() => expect(window.location.pathname).toBe(`/reports/runs/${run.id}`));
    expect(posts).toHaveLength(1);
    expect(posts[0]!.path).toBe("/api/reports/runs");
    expect(posts[0]!.headers["X-CSRF-Token"]).toBe("c");
    expect(posts[0]!.headers["Idempotency-Key"]).toMatch(/^[0-9a-f-]{36}$/);
    expect(posts[0]!.body).toMatchObject({ report_id: "RP-01", from: "2027-01-01", to: "2027-01-12", time_zone: "Asia/Hebron", merchant_id: "mer_001" });
  });

  it("RP-F6 a report is built from the catalogue's columns, with amounts per currency", async () => {
    postAnswer = { status: 201, body: { ...custom, id: "rpc_new", name: "November" } };
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports?report=RP-01");
    render(<App />);
    await user.click(await screen.findByRole("link", { name: "Build your own report from this one" }));
    const form = (await screen.findByRole("heading", { name: "Build a report from RP-01" })).closest("form")!;
    await user.click(within(form).getByRole("button", { name: "Save report" }));
    expect(within(form).getByRole("alert")).toHaveTextContent("Give the report a name.");
    await user.type(within(form).getByLabelText("Name"), "November");
    await user.click(within(form).getByLabelText("Totals per group"));
    await user.click(within(form).getByLabelText("Credited value"));
    const currency = within(form).getByLabelText("Currency");
    expect(currency).toBeChecked();
    expect(currency).toBeDisabled();
    await user.click(within(form).getByLabelText("Date"));
    await user.click(within(form).getByRole("button", { name: "Add a filter" }));
    await user.selectOptions(within(form).getByLabelText("Column"), "payments");
    await user.selectOptions(within(form).getByLabelText("Condition"), "gte");
    await user.type(within(form).getByLabelText("Value"), "10");
    await user.click(within(form).getByRole("button", { name: "Save report" }));
    expect(await screen.findByRole("heading", { name: "RP-01 November", level: 2 })).toBeInTheDocument();
    expect(posts[0]!.path).toBe("/api/reports/custom");
    expect(posts[0]!.body).toEqual({
      name: "November",
      report_id: "RP-01",
      columns: [],
      group_by: ["date", "currency"],
      sums: ["credited_value"],
      filters: [{ column: "payments", op: "gte", value: "10" }],
    });
  });

  it("RP-F6 a saved report is run by its ID and can be deleted", async () => {
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports");
    render(<App />);
    await user.click(await screen.findByRole("link", { name: "RP-01 Value by currency" }));
    const form = (await screen.findByRole("heading", { name: "RP-01 Value by currency", level: 2 })).closest("form")!;
    expect(form).toHaveTextContent("Made from Daily payments summary.");
    await user.click(within(form).getByRole("button", { name: "Run report" }));
    await waitFor(() => expect(posts[0]?.body).toMatchObject({ report_id: "RP-01", custom_id: custom.id }));
    window.history.replaceState(null, "", `/reports?report=RP-01&custom=${custom.id}`);
    window.dispatchEvent(new PopStateEvent("popstate"));
    postAnswer = { status: 204, body: undefined };
    await user.click(await screen.findByRole("button", { name: "Delete saved report" }));
    await waitFor(() => expect(screen.queryByRole("link", { name: "RP-01 Value by currency" })).toBeNull());
    expect(posts[1]!.path).toBe(`/api/reports/custom/${custom.id}/delete`);
  });

  it("RP-F2 a schedule asks when, for which days, as which file and for whom", async () => {
    postAnswer = { status: 201, body: schedule };
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports?report=RP-01");
    render(<App />);
    await user.click(await screen.findByRole("link", { name: "Run it on a schedule" }));
    const form = (await screen.findByRole("heading", { name: "Schedule RP-01" })).closest("form")!;
    expect(await within(form).findByText("On the bank's clock (Asia/Hebron).")).toBeInTheDocument();
    await user.selectOptions(within(form).getByLabelText("Repeats"), "weekly");
    await user.selectOptions(within(form).getByLabelText("Covers"), "last_7_days");
    await user.click(within(form).getByLabelText("SUP"));
    await user.click(within(form).getByLabelText("Send the file to the bank's SFTP server"));
    await user.click(within(form).getByRole("button", { name: "Save schedule" }));
    const list = (await screen.findByRole("heading", { name: "Your schedules" })).closest("section")!;
    expect(posts[0]!.path).toBe("/api/reports/schedules");
    expect(posts[0]!.body).toEqual({
      report_id: "RP-01",
      frequency: "weekly",
      time: "07:30",
      weekday: 7,
      period: "last_7_days",
      format: "pdf",
      language: "en",
      recipients: ["SUP"],
      sftp: true,
    });
    expect(list).toHaveTextContent("Every Sunday at 07:30");
    expect(list).toHaveTextContent("you, SUP, SFTP");
    expect(list).toHaveTextContent("17/01/2027, 07:30:00");
  });

  it("RP-F2 a stopped schedule says why and can be deleted", async () => {
    schedules = [{ ...schedule, status: "STOPPED", stop_reason: "NOT_PERMITTED", last_outcome: null }];
    postAnswer = { status: 204, body: undefined };
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports");
    render(<App />);
    const list = (await screen.findByRole("heading", { name: "Your schedules" })).closest("section")!;
    expect(list).toHaveTextContent("Stopped: you no longer have access to this report");
    await user.click(within(list).getByRole("button", { name: "Delete schedule RP-01 Daily payments summary" }));
    await waitFor(() => expect(screen.queryByRole("heading", { name: "Your schedules" })).toBeNull());
    expect(posts[0]!.path).toBe("/api/reports/schedules/rps_1/delete");
  });

  it("RP-F1 a refusal says what to do next", async () => {
    postAnswer = { status: 422, body: { code: "TOO_MANY_ROWS" } };
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports?report=RP-05");
    render(<App />);
    const form = (await screen.findByRole("heading", { name: "RP-05 Exceptions ageing", level: 2 })).closest("form")!;
    expect(form).toHaveTextContent("Shows how things stand now");
    expect(within(form).queryByLabelText("Merchant ID (optional)")).toBeNull();
    await user.click(within(form).getByRole("button", { name: "Run report" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent("over 100,000 rows. Choose a shorter period.");
  });

  it("RP-23 a statement asks for months and a merchant, not a time zone, and shows when it was built (ADR-0039)", async () => {
    postAnswer = { status: 503, body: { code: "REPORT_NOT_READY" } };
    const user = userEvent.setup();
    window.history.replaceState(null, "", "/reports?report=RP-23");
    const { unmount } = render(<App />);
    const form = (await screen.findByRole("heading", { name: "RP-23 FacePal fee statement", level: 2 })).closest("form")!;
    expect(form).toHaveTextContent("A statement by billing month");
    expect(within(form).queryByLabelText("Days counted in")).toBeNull();
    await user.type(within(form).getByLabelText("Merchant ID (optional)"), "mer_001");
    await user.click(within(form).getByRole("button", { name: "Run report" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent("has not been built yet");
    expect(posts[0]!.body).toMatchObject({ report_id: "RP-23", merchant_id: "mer_001" });
    unmount();

    window.history.replaceState(null, "", `/reports/runs/${rp23.id}`);
    render(<App />);
    expect(await screen.findByRole("heading", { name: "RP-23 FacePal fee statement", level: 1 })).toBeInTheDocument();
    const main = screen.getByRole("main");
    expect(main).toHaveTextContent("Figures as of");
    expect(main).toHaveTextContent("12/12/2026");
    const table = within(main).getByRole("table");
    expect(within(table).getAllByRole("columnheader").map((h) => h.textContent)).toContain("FacePal fees");
    expect(table).toHaveTextContent("2026-11");
    expect(table).toHaveTextContent("1.35 ILS");
  });

  it("RP-F3 RP-F4 a run shows its watermark, its figures as percentages and amounts, and its file's hash", async () => {
    window.history.replaceState(null, "", `/reports/runs/${run.id}`);
    render(<App />);
    expect(await screen.findByRole("heading", { name: "RP-01 Daily payments summary", level: 1 })).toBeInTheDocument();
    const main = screen.getByRole("main");
    expect(main).toHaveTextContent("Requested by Rana Haddad (u_7) at 13/01/2027, 10:00:00. Confidential: for the bank's staff only.");
    const table = within(main).getByRole("table");
    expect(within(table).getAllByRole("columnheader").map((h) => h.textContent)).toContain("Success rate");
    expect(table).toHaveTextContent("98.09%");
    expect(table).toHaveTextContent("Account");
    expect(table).toHaveTextContent("74,250.00 ILS");
    expect(main).toHaveTextContent("9f".repeat(32));
    expect(within(main).getByRole("link", { name: "Download CSV" })).toHaveAttribute("href", `/api/reports/runs/${run.id}/file`);
    expect(within(main).getByRole("link", { name: "Download PDF" })).toHaveAttribute("href", `/api/reports/runs/${run.id}/file?format=pdf&lang=en`);
    expect(within(main).getByRole("button", { name: "Print" })).toBeInTheDocument();
  });
});
