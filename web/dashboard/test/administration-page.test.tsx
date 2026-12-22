import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import {
  definition,
  parseCurrencies,
  parseHolidays,
  roleChoices,
  rolesChange,
  startingGrants,
  validEvent,
  validRoleName,
  validSearch,
  validUser,
  validZone,
  windowProblem,
  type AuditPage,
  type RolesPage,
  type SettingsPage,
  type SettingsVersion,
  type UsersPage,
} from "../src/administration";

let calls: { path: string; method: string; body?: string; key?: string | null }[];
let answers: Record<string, { status?: number; body: unknown }>;
let actionStatus: { status: string; checkers: string[] };

const RANA = "0f8e5c1a-3b2d-4c6e-9a7f-1d2e3f4a5b6c";
const OMAR = "7a6b5c4d-3e2f-4a1b-8c9d-0e1f2a3b4c5d";
const ME = "1b2c3d4e-5f6a-4b7c-8d9e-0f1a2b3c4d5e";

function users(over: Partial<UsersPage> = {}): UsersPage {
  return {
    items: [
      {
        id: RANA,
        username: "rana.h",
        name: "Rana Haddad",
        enabled: true,
        created_at: "2026-11-02T08:00:00Z",
        roles: [
          { role: "OPS", source: "directory" },
          { role: "SUP", source: "dashboard" },
        ],
        self: false,
      },
      { id: OMAR, username: "omar.k", name: "Omar Khalil", enabled: false, roles: [{ role: "CSA", source: "directory" }], self: false },
      { id: ME, username: "admin.one", name: "Admin One", enabled: true, roles: [{ role: "ADM", source: "directory" }], self: true },
    ],
    allowed_actions: ["change_user_roles", "disable_user", "enable_user"],
    ...over,
  };
}

function roles(over: Partial<RolesPage> = {}): RolesPage {
  return {
    permissions: ["fraud_scores.view", "payment.inquiry", "transactions.view"],
    standard: [
      { name: "ADM", grants: {}, forbidden: ["payment.inquiry"] },
      { name: "OPS", grants: { "transactions.view": "V", "payment.inquiry": "A" }, forbidden: [] },
      { name: "CSA", grants: { "transactions.view": "M" }, forbidden: ["fraud_scores.view", "payment.inquiry"] },
    ],
    custom: [{ name: "OPS-NIGHT", base: "OPS", grants: { "transactions.view": "V" }, created_at: "2026-12-01T08:00:00Z", in_sign_on: false }],
    allowed_actions: ["change_custom_role"],
    ...over,
  };
}

beforeEach(() => {
  calls = [];
  actionStatus = { status: "PENDING", checkers: ["ADM"] };
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": { body: { user_id: ME, roles: ["ADM"], modules: ["administration"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } },
    "/api/admin/users": { body: users() },
    "/api/admin/roles": { body: roles() },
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

describe("administration", () => {
  it("AD-02 the users list each role with where it comes from, and offers no change to your own account", async () => {
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Users of the bank's sign-on" });
    const [rana, omar, me] = within(table).getAllByRole("row").slice(1);
    expect(rana).toHaveTextContent("Rana Haddad");
    expect(rana).toHaveTextContent("rana.h");
    expect(within(rana!).getByText("OPS").closest("li")).toHaveTextContent("OPS from the bank's directory");
    expect(within(rana!).getByText("SUP").closest("li")).toHaveTextContent("SUP granted in the dashboard");
    expect(rana).toHaveTextContent("Active");
    expect(within(rana!).getByRole("button", { name: "Change roles of Rana Haddad" })).toBeInTheDocument();
    expect(within(rana!).getByRole("button", { name: "Disable Rana Haddad" })).toBeInTheDocument();
    expect(omar).toHaveTextContent("Disabled");
    expect(within(omar!).getByRole("button", { name: "Enable Omar Khalil" })).toBeInTheDocument();
    expect(me).toHaveTextContent("You");
    expect(within(me!).queryByRole("button")).toBeNull();
    expect(screen.getByText(/appear here after their first sign-in/)).toBeInTheDocument();
    expect(gets("/api/admin/users")).toEqual(["/api/admin/users"]);
  });

  it("AD-02 a role change grants and takes back only what the dashboard granted, and waits for a second administrator", async () => {
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Change roles of Rana Haddad" }));
    const form = screen.getByRole("form", { name: "Change roles of Rana Haddad" });
    const grant = within(form).getByRole("group", { name: "Grant" });
    const takeBack = within(form).getByRole("group", { name: "Take back" });
    expect(within(grant).queryByLabelText("OPS")).toBeNull();
    expect(within(grant).getByLabelText("OPS-NIGHT")).toBeInTheDocument();
    expect(
      within(takeBack)
        .getAllByRole("checkbox")
        .map((c) => c.getAttribute("value")),
    ).toEqual(["SUP"]);
    expect(within(form).getByText(/Roles from the bank's directory change at the bank/)).toBeInTheDocument();

    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "moved to nights");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(within(form).getByText("Choose at least one role to grant or take back.")).toBeInTheDocument();
    expect(posted()).toEqual([]);

    await userEvent.click(within(grant).getByLabelText("OPS-NIGHT"));
    await userEvent.click(within(takeBack).getByLabelText("SUP"));
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    const [p] = posted();
    expect(p).toMatchObject({ action: "change_user_roles", target: RANA, params: { grant: ["OPS-NIGHT"], revoke: ["SUP"] }, reason: "moved to nights" });
    expect(p!.key).toMatch(/^[0-9a-f-]{36}$/);
    expect(await screen.findByText("Sent for approval. A ADM must approve it before it runs.")).toBeInTheDocument();
  });

  it("AD-02 disabling and enabling are proposals with a reason, and the search goes to the bank's sign-on", async () => {
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Disable Rana Haddad" }));
    const form = screen.getByRole("form", { name: "Disable Rana Haddad" });
    expect(within(form).getByText(/ends their sessions/)).toBeInTheDocument();
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "leaver");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(posted()[0]).toMatchObject({ action: "disable_user", target: RANA, params: {}, reason: "leaver" });

    await userEvent.click(screen.getByRole("button", { name: "Enable Omar Khalil" }));
    expect(screen.getByRole("form", { name: "Enable Omar Khalil" })).toBeInTheDocument();

    await userEvent.type(screen.getByLabelText("Name or username"), "x*");
    await userEvent.click(screen.getByRole("button", { name: "Search" }));
    expect(screen.getByText("Type up to 64 letters, digits, spaces or . _ @ -")).toBeInTheDocument();
    await userEvent.clear(screen.getByLabelText("Name or username"));
    await userEvent.type(screen.getByLabelText("Name or username"), "rana");
    await userEvent.click(screen.getByRole("button", { name: "Search" }));
    await screen.findByRole("table", { name: "Users of the bank's sign-on" });
    expect(gets("/api/admin/users").at(-1)).toBe("/api/admin/users?q=rana");
  });

  it("AD-02 a reader the policy gives no user actions sees the list without buttons", async () => {
    answers["/api/admin/users"] = { body: users({ allowed_actions: [] }) };
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Users of the bank's sign-on" });
    expect(within(table).queryAllByRole("button")).toEqual([]);
    expect(gets("/api/admin/roles")).toEqual([]);
  });

  it("AD-03 the matrix shows every level in words, and what each family may never hold", async () => {
    window.history.replaceState(null, "", "/administration/roles");
    render(<App />);
    const matrix = await screen.findByRole("table", { name: "What each role may do" });
    const head = within(matrix)
      .getAllByRole("columnheader")
      .map((c) => c.textContent);
    expect(head).toEqual(["Permission", "ADM", "OPS", "CSA", "OPS-NIGHT"]);
    const inquiry = within(matrix).getByRole("row", { name: /payment\.inquiry/ });
    expect(inquiry).toHaveTextContent("Never for this family");
    expect(inquiry).toHaveTextContent("Act (maker)");
    const tx = within(matrix).getByRole("row", { name: /transactions\.view/ });
    expect(tx).toHaveTextContent("Masked view");
    expect(screen.getByRole("link", { name: "Roles" })).toHaveAttribute("aria-current", "page");
  });

  it("AD-03 a clone starts from its base, never offers what the family may not hold, and says when the sign-on lacks its group", async () => {
    window.history.replaceState(null, "", "/administration/roles");
    render(<App />);
    expect(await screen.findByText(/Nobody can hold OPS-NIGHT yet/)).toBeInTheDocument();
    expect(screen.getByText(/dashboard-ops-night/)).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Define a role" }));
    const form = screen.getByRole("form", { name: "Define a role" });
    await userEvent.type(within(form).getByLabelText("Name"), "csa senior");
    await userEvent.selectOptions(within(form).getByLabelText("Cloned from"), "CSA");
    expect(within(form).queryByLabelText("fraud_scores.view")).toBeNull();
    expect(within(form).getByLabelText("transactions.view")).toHaveValue("M");
    expect(within(form).getByText(/left out: this family may never hold them/)).toBeInTheDocument();
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "senior desk");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(within(form).getByText(/Use capitals, digits and hyphens/)).toBeInTheDocument();
    expect(posted()).toEqual([]);

    await userEvent.clear(within(form).getByLabelText("Name"));
    await userEvent.type(within(form).getByLabelText("Name"), "CSA-SENIOR");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(posted()[0]).toMatchObject({ action: "change_custom_role", target: "CSA-SENIOR", params: { base: "CSA", grants: { "transactions.view": "M" } } });

    await userEvent.click(screen.getByRole("button", { name: "Remove OPS-NIGHT" }));
    const remove = screen.getByRole("form", { name: "Remove OPS-NIGHT" });
    await userEvent.type(within(remove).getByLabelText("Reason (kept in the audit log)"), "unused");
    await userEvent.click(within(remove).getByRole("button", { name: "Propose" }));
    expect(posted()[1]).toMatchObject({ action: "change_custom_role", target: "OPS-NIGHT", params: { remove: true } });
  });

  it("AD-02 without the permission the page says so", async () => {
    answers["/api/admin/users"] = { status: 403, body: { code: "NOT_PERMITTED" } };
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    expect(await screen.findByRole("heading", { name: "Not permitted" })).toBeInTheDocument();
  });

  it("AD-03 the rules for names, choices and definitions", () => {
    expect(validRoleName("OPS-NIGHT")).toBe(true);
    expect(validRoleName("OPS")).toBe(false);
    expect(validRoleName("ops-night")).toBe(false);
    expect(validRoleName("X")).toBe(false);
    expect(validSearch("")).toBe(true);
    expect(validSearch("رنا")).toBe(true);
    expect(validSearch("a;b")).toBe(false);
    const u = users().items[0]!;
    expect(roleChoices(u, ["OPS", "SUP", "FRA"])).toEqual({ grant: ["FRA"], revoke: ["SUP"] });
    expect(rolesChange([], [])).toBeNull();
    expect(rolesChange(["FRA"], [])).toEqual({ grant: ["FRA"] });
    const csa = roles().standard[2]!;
    expect(startingGrants({ ...csa, grants: { ...csa.grants, "fraud_scores.view": "V" } })).toEqual({ "transactions.view": "M" });
    expect(definition("CSA-SENIOR", csa, { "transactions.view": "M", "payment.inquiry": "" })).toEqual({ base: "CSA", grants: { "transactions.view": "M" } });
    expect(definition("CSA-SENIOR", csa, { "fraud_scores.view": "V" })).toBeNull();
    expect(definition("CSA", csa, {})).toBeNull();
  });
});

const auditPage = (over: Partial<AuditPage> = {}): AuditPage => ({
  items: [
    { position: 12, id: "aud_12", at: "2027-01-13T08:05:00Z", user_id: "u_1042", roles: "OPS", event: "payment.view", object: "pay_01JHX4C2Q8", outcome: "OK", unmasked: true },
    { position: 11, id: "aud_11", at: "2027-01-13T08:00:00Z", user_id: "u_7", roles: "ADM", event: "action.proposed", object: "act_9", outcome: "PENDING", unmasked: false, client_ip: "203.0.113.7", change: { before: { per_day: "500.00" }, after: { per_day: "900.00", roles: ["OPS"] } } },
  ],
  ...over,
});

const settingsPage = (): SettingsPage => {
  const v1: SettingsVersion = {
    version: 1,
    settings: {
      name: "Sandbox Bank A",
      time_zone: "Asia/Hebron",
      currencies: ["ILS", "JOD", "USD"],
      work_start: "08:00",
      work_end: "16:00",
      business_days: ["SUN", "MON", "TUE", "WED", "THU"],
      holidays: [{ date: "2026-12-25", name: "Christmas" }],
    },
    action_id: "act_a1",
    created_at: "2026-12-01T08:00:00Z",
  };
  const v2: SettingsVersion = { ...v1, version: 2, settings: { ...v1.settings, name: "Bank A" }, action_id: "act_a2", created_at: "2026-12-10T08:00:00Z" };
  return { current: v2, history: [v2, v1], allowed_actions: ["change_bank_settings"] };
};

describe("administration: audit log and settings", () => {
  it("AD-05 the audit log reads newest first, with filters the BFF applies and the chain checked on request", async () => {
    answers["/api/audit"] = { body: auditPage({ next_cursor: "11" }) };
    answers["/api/audit/verify"] = { body: { ok: true, entries: 12 } };
    window.history.replaceState(null, "", "/administration/audit");
    render(<App />);
    const table = await screen.findByRole("table", { name: "Audit log entries, newest first" });
    const [first, second] = within(table).getAllByRole("row").slice(1);
    expect(first).toHaveTextContent("payment.view");
    expect(first).toHaveTextContent("pay_01JHX4C2Q8");
    expect(within(first!).getByText("Unmasked view")).toBeInTheDocument();
    expect(second).toHaveTextContent("PENDING");
    expect(screen.getByText(/Reading the audit log is itself recorded/)).toBeInTheDocument();
    const changed = screen.getByText("act_9").closest("tr")!;
    expect(changed).toHaveTextContent("203.0.113.7");
    await userEvent.click(within(changed).getByText("Values"));
    expect(within(changed).getByText("per_day").closest("div")).toHaveTextContent("per_dayBefore: 500.00After: 900.00");
    expect(within(changed).getByText("roles").closest("div")).toHaveTextContent('rolesAfter: ["OPS"]');
    expect(screen.getByText("Times are the bank's: Asia/Hebron.")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Show more" }));
    expect(gets("/api/audit").at(-1)).toBe("/api/audit?cursor=11");

    await userEvent.type(screen.getByLabelText("Event"), "Payment View");
    await userEvent.click(screen.getByRole("button", { name: "Show" }));
    expect(screen.getByText("An event is lower-case letters, dots and underscores, as in payment.view.")).toBeInTheDocument();
    await userEvent.clear(screen.getByLabelText("Event"));
    await userEvent.type(screen.getByLabelText("Event"), "payment.view");
    await userEvent.type(screen.getByLabelText("User ID"), "u_1042");
    fireEvent.change(screen.getByLabelText("From"), { target: { value: "2027-01-13T08:00" } });
    await userEvent.click(screen.getByRole("button", { name: "Show" }));
    await screen.findByRole("table", { name: "Audit log entries, newest first" });
    const from = encodeURIComponent("2027-01-13T06:00:00.000Z");
    expect(gets("/api/audit").at(-1)).toBe(`/api/audit?event=payment.view&user=u_1042&from=${from}`);

    await userEvent.click(screen.getByRole("button", { name: "Check the chain" }));
    expect(await screen.findByText("The chain is intact: 12 entries checked.")).toBeInTheDocument();
  });

  it("AD-07 the settings in force, their history with rollback, and a change sent as a whole version", async () => {
    answers["/api/admin/settings"] = { body: settingsPage() };
    window.history.replaceState(null, "", "/administration/settings");
    render(<App />);
    const current = await screen.findByRole("region", { name: "Settings in force" });
    expect(current).toHaveTextContent("Bank A");
    expect(current).toHaveTextContent("Asia/Hebron");
    expect(current).toHaveTextContent("ILS, JOD, USD");
    expect(current).toHaveTextContent("Sunday, Monday, Tuesday, Wednesday, Thursday");
    expect(current).toHaveTextContent("2026-12-25 Christmas");
    expect(current).toHaveTextContent("08:00–16:00");
    expect(screen.getByText(/are counted in these hours, business days and holidays/)).toBeInTheDocument();

    const history = screen.getByRole("table", { name: "Earlier versions" });
    expect(within(history).queryByRole("button", { name: "Roll back to version 2" })).toBeNull();
    await userEvent.click(within(history).getByRole("button", { name: "Roll back to version 1" }));
    const back = screen.getByRole("form", { name: "Roll back to version 1" });
    await userEvent.type(within(back).getByLabelText("Reason (kept in the audit log)"), "name change was wrong");
    await userEvent.click(within(back).getByRole("button", { name: "Propose" }));
    expect(posted()[0]).toMatchObject({ action: "change_bank_settings", target: "settings", params: { rollback_to: 1 } });

    await userEvent.click(screen.getByRole("button", { name: "Change settings" }));
    const form = screen.getByRole("form", { name: "Change settings" });
    expect(within(form).getByLabelText("Bank name")).toHaveValue("Bank A");
    await userEvent.clear(within(form).getByLabelText("Time zone"));
    await userEvent.type(within(form).getByLabelText("Time zone"), "Mars/Olympus");
    await userEvent.clear(within(form).getByLabelText("Currencies"));
    await userEvent.type(within(form).getByLabelText("Currencies"), "ILS, US");
    await userEvent.type(within(form).getByLabelText("Holidays, one a line"), "{enter}2026-02-30 Nowhere");
    await userEvent.clear(within(form).getByLabelText("Work starts"));
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "yearly review");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(within(form).getByText("Use a time zone name such as Asia/Hebron.")).toBeInTheDocument();
    expect(within(form).getByText("Write 1 to 10 three-letter ISO 4217 codes, such as ILS, JOD, USD.")).toBeInTheDocument();
    expect(within(form).getByText(/Write one holiday a line/)).toBeInTheDocument();
    expect(within(form).getByText("Give both times; the end comes after the start.")).toBeInTheDocument();
    expect(posted()).toHaveLength(1);

    await userEvent.clear(within(form).getByLabelText("Time zone"));
    await userEvent.type(within(form).getByLabelText("Time zone"), "Asia/Hebron");
    await userEvent.clear(within(form).getByLabelText("Currencies"));
    await userEvent.type(within(form).getByLabelText("Currencies"), "ils, usd");
    await userEvent.clear(within(form).getByLabelText("Holidays, one a line"));
    await userEvent.type(within(form).getByLabelText("Holidays, one a line"), "2026-12-25 Christmas{enter}2027-01-01 New Year");
    await userEvent.click(within(form).getByLabelText("Friday"));
    await userEvent.type(within(form).getByLabelText("Work starts"), "08:00");
    await userEvent.clear(within(form).getByLabelText("Work ends"));
    await userEvent.type(within(form).getByLabelText("Work ends"), "15:30");
    const views = within(form).getByRole("textbox", { name: /Unmasked views a day/ });
    await userEvent.clear(views);
    await userEvent.type(views, "5");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(views).toHaveAttribute("aria-invalid", "true");
    expect(posted()).toHaveLength(1);
    await userEvent.clear(views);
    await userEvent.type(views, "50");
    await userEvent.click(within(form).getByRole("button", { name: "Propose" }));
    expect(posted()[1]).toMatchObject({
      action: "change_bank_settings",
      target: "settings",
      params: {
        name: "Bank A",
        time_zone: "Asia/Hebron",
        currencies: ["ILS", "USD"],
        business_days: ["MON", "TUE", "WED", "THU", "FRI", "SUN"],
        holidays: [
          { date: "2026-12-25", name: "Christmas" },
          { date: "2027-01-01", name: "New Year" },
        ],
        work_start: "08:00",
        work_end: "15:30",
        unmasked_views_per_day: 50,
        export_approval_rows: 10000,
      },
    });
  });

  it("AD-05 a view the roles do not open says so and leaves the other views in reach", async () => {
    answers["/api/admin/users"] = { status: 403, body: { code: "NOT_PERMITTED" } };
    window.history.replaceState(null, "", "/administration");
    render(<App />);
    expect(await screen.findByText(/The other views above may still be open to you/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Audit log" })).toHaveAttribute("href", "/administration/audit");
  });

  it("AD-07 the rules for settings, audit filters and times", () => {
    expect(parseCurrencies("ils, JOD usd")).toEqual(["ILS", "JOD", "USD"]);
    expect(parseCurrencies("ILS ILS")).toBeNull();
    expect(parseCurrencies("")).toBeNull();
    expect(parseHolidays("2026-12-25 Christmas\n\n2027-01-01  New Year ")).toEqual([
      { date: "2026-12-25", name: "Christmas" },
      { date: "2027-01-01", name: "New Year" },
    ]);
    expect(parseHolidays("2026-02-30 Nowhere")).toBeNull();
    expect(parseHolidays("2026-12-25 A\n2026-12-25 B")).toBeNull();
    expect(validZone("Asia/Hebron")).toBe(true);
    expect(validZone("Mars/Olympus")).toBe(false);
    expect(validZone("+02:00")).toBe(false);
    expect(validEvent("payment.view")).toBe(true);
    expect(validEvent("DROP TABLE")).toBe(false);
    expect(validUser("u_1042")).toBe(true);
    const now = Date.parse("2027-01-13T08:00:00Z");
    const h = (n: number) => new Date(now + n * 3_600_000).toISOString();
    expect(windowProblem(h(1), h(3), now)).toBeNull();
    expect(windowProblem(h(3), h(1), now)).toBe("endsInvalid");
    expect(windowProblem(h(1), h(80), now)).toBe("endsInvalid");
    expect(windowProblem(h(24 * 91), h(24 * 91 + 1), now)).toBe("startsInvalid");
    expect(windowProblem(null, h(1), now)).toBe("startsInvalid");
  });
});
