import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import type { SdkRollout, SdkRolloutVersion } from "../src/integrations";

let calls: { path: string; query: string; method: string; body?: string }[];
let sdk: SdkRollout;
let historyStatus: number;
let roles: string[];

const v3: SdkRolloutVersion = {
  version: 3,
  rollout_percent: 10,
  cohorts: ["staff"],
  kill_switch: false,
  changed_at: "2027-01-12T09:15:00Z",
  changed_by: "u_eng_2",
  approved_by: "u_frm_1",
};
const v2: SdkRolloutVersion = { ...v3, version: 2, rollout_percent: 1, changed_at: "2027-01-05T09:15:00Z", changed_by: "u_eng_1" };
const v1: SdkRolloutVersion = { ...v3, version: 1, rollout_percent: 0, kill_switch: true, changed_at: "2027-01-01T09:15:00Z" };
const v0: SdkRolloutVersion = { version: 0, rollout_percent: 0, cohorts: ["staff"], kill_switch: false };

beforeEach(() => {
  calls = [];
  historyStatus = 200;
  roles = ["ENG"];
  window.history.replaceState(null, "", "/integrations");
  sdk = {
    min_version: "1.4.0",
    rollout_percent: 10,
    cohorts: ["staff"],
    kill_switch: false,
    fallback: "bank-confirmation",
    face_check: {},
    version: 3,
    changed_at: "2027-01-12T09:15:00Z",
    allowed_actions: ["change_sdk_settings"],
  };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    calls.push({ path: url.pathname, query: url.search, method: init?.method ?? "GET", body: init?.body as string | undefined });
    if (url.pathname === "/api/integrations/sdk/history") {
      const body =
        historyStatus !== 200 ? { code: "FORBIDDEN" } : url.searchParams.get("cursor") === "2" ? { items: [v1, v0], next_cursor: null } : { items: [v3, v2], next_cursor: "2" };
      return new Response(JSON.stringify(body), { status: historyStatus, headers: { "Content-Type": "application/json" } });
    }
    const answers: Record<string, unknown> = {
      "/api/me": { user_id: "u_x", roles, modules: ["overview", "integrations"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" },
      "/api/stats": { period: "today", totals: { count: 0 }, series: [] },
      "/api/integrations/status": { reported: true, items: [{ service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 1 }] },
      "/api/integrations/maintenance": { items: [], allowed_actions: [] },
      "/api/integrations/sdk": sdk,
      "/api/actions": { id: "act_9", action: "change_sdk_settings", status: "PENDING", checkers: ["FRM"] },
    };
    const body = answers[url.pathname];
    return new Response(JSON.stringify(body ?? { code: "NOT_FOUND" }), { status: body ? 200 : 404, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

const historyTable = async () => {
  const heading = await screen.findByRole("heading", { name: "Rollout history" });
  return within(heading.closest("div")!).getByRole("table");
};

describe("rollout history", () => {
  it("IN-05 every change is listed newest first with who made and approved it, ending with FacePal's starting values", async () => {
    render(<App />);
    const table = await historyTable();
    const rows = () => within(table).getAllByRole("row").slice(1);
    await within(table).findByText("u_eng_2");
    expect(rows()).toHaveLength(2);
    expect(rows()[0]).toHaveTextContent(/Change 3 \(in force\)/);
    expect(rows()[0]).toHaveTextContent("10%");
    expect(rows()[0]).toHaveTextContent("u_frm_1");
    expect(within(rows()[0]!).queryByRole("button")).toBeNull();
    expect(calls.find((c) => c.path === "/api/integrations/sdk/history")?.query).toBe("?limit=10");
    await userEvent.click(screen.getByRole("button", { name: "Show earlier changes" }));
    await within(table).findByText("Starting values set by FacePal");
    expect(rows()).toHaveLength(4);
    expect(calls.filter((c) => c.path === "/api/integrations/sdk/history").at(-1)?.query).toBe("?limit=10&cursor=2");
    expect(rows()[2]).toHaveTextContent("Switched off for every customer");
    expect(screen.queryByRole("button", { name: "Show earlier changes" })).toBeNull();
  });

  it("IN-05 rolling back proposes the earlier change's values from the version in force, for a fraud manager to approve", async () => {
    render(<App />);
    const table = await historyTable();
    await userEvent.click(await within(table).findByRole("button", { name: "Roll back to change 2" }));
    const form = screen.getByRole("form", { name: "Roll back to change 2" });
    expect(form).toHaveTextContent("1% of customers");
    await userEvent.click(within(form).getByRole("button", { name: "Propose change" }));
    expect(await within(form).findByText("Give a reason before sending.")).toBeInTheDocument();
    expect(calls.some((c) => c.method === "POST")).toBe(false);
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "the 10% step declined too many genuine customers");
    await userEvent.click(within(form).getByRole("button", { name: "Propose change" }));
    await screen.findByText(/Sent for approval/);
    const post = calls.find((c) => c.method === "POST")!;
    expect(JSON.parse(post.body!)).toEqual({
      action: "change_sdk_settings",
      target: "sdk",
      reason: "the 10% step declined too many genuine customers",
      params: { version: 3, min_version: "1.4.0", rollout_percent: 1, cohorts: ["staff"], kill_switch: false },
    });
  });

  it("IN-05 an auditor reads the history with nothing to press, and a refused history is not shown", async () => {
    roles = ["AUD"];
    sdk.allowed_actions = [];
    const { unmount } = render(<App />);
    const table = await historyTable();
    await within(table).findByText("u_eng_2");
    expect(within(table).queryAllByRole("button")).toHaveLength(0);
    unmount();
    historyStatus = 403;
    render(<App />);
    await screen.findByRole("heading", { name: "Bank app rollout" });
    await screen.findByText("Last changed");
    expect(screen.queryByRole("heading", { name: "Rollout history" })).toBeNull();
  });
});
