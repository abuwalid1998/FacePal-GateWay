import { fireEvent, render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import type { SdkRollout } from "../src/integrations";

let calls: { path: string; method: string; body?: string }[];
let sdk: SdkRollout & { allowed_actions?: string[] };

beforeEach(() => {
  calls = [];
  window.history.replaceState(null, "", "/integrations");
  sdk = {
    min_version: "1.4.0",
    rollout_percent: 0,
    cohorts: ["staff"],
    kill_switch: false,
    fallback: "bank-confirmation",
    face_check: { min_match: "0.90", min_liveness: "0.90", min_rppg: "0.60", max_deepfake: "0.10" },
    version: 3,
    changed_at: "2026-12-19T10:00:00Z",
    allowed_actions: ["change_sdk_settings"],
  };
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    calls.push({ path: url.pathname, method: init?.method ?? "GET", body: init?.body as string | undefined });
    const answers: Record<string, unknown> = {
      "/api/me": { user_id: "u_eng", roles: ["ENG"], modules: ["overview", "integrations"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" },
      "/api/stats": { period: "today", totals: { count: 0 }, series: [] },
      "/api/integrations/status": { reported: true, items: [{ service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 1 }] },
      "/api/integrations/maintenance": { items: [], allowed_actions: [] },
      "/api/integrations/sdk": sdk,
      "/api/actions": { id: "act_1", action: "change_sdk_settings", status: "PENDING", checkers: ["FRM"] },
    };
    const body = answers[url.pathname];
    return new Response(JSON.stringify(body ?? { code: "NOT_FOUND" }), { status: body ? 200 : 404, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

const posted = () => calls.filter((c) => c.method === "POST").map((c) => JSON.parse(c.body!) as Record<string, unknown>);

describe("rollout form", () => {
  it("IN-04 an engineer proposes the next step from the version on screen, and a fraud manager is asked to approve", async () => {
    render(<App />);
    const card = (await screen.findByRole("heading", { name: "Bank app rollout" })).closest("section")!;
    expect(await within(card).findByText(/change 3/)).toBeInTheDocument();
    await userEvent.click(within(card).getByRole("button", { name: "Change rollout" }));
    const form = within(card).getByRole("form", { name: "Change the bank app's rollout" });
    const share = within(form).getByLabelText("Share of customers offered FacePal (%)");
    expect(share).toHaveValue(0);
    expect(within(form).getByLabelText("Groups offered FacePal whatever the share")).toHaveValue("staff");
    fireEvent.change(share, { target: { value: "1" } });
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "staff step passed its gates");
    await userEvent.click(within(form).getByRole("button", { name: "Propose change" }));
    expect(posted()).toEqual([
      {
        action: "change_sdk_settings",
        target: "sdk",
        reason: "staff step passed its gates",
        params: { version: 3, min_version: "1.4.0", rollout_percent: 1, cohorts: ["staff"], kill_switch: false },
      },
    ]);
    expect(await within(card).findByText("Sent for approval. A FRM must approve it before it runs.")).toBeInTheDocument();
  });

  it("IN-04 a share outside 0 to 100 or a group that is not a name is not sent", async () => {
    render(<App />);
    const card = (await screen.findByRole("heading", { name: "Bank app rollout" })).closest("section")!;
    await userEvent.click(await within(card).findByRole("button", { name: "Change rollout" }));
    const form = within(card).getByRole("form", { name: "Change the bank app's rollout" });
    fireEvent.change(within(form).getByLabelText("Share of customers offered FacePal (%)"), { target: { value: "120" } });
    fireEvent.change(within(form).getByLabelText("Groups offered FacePal whatever the share"), { target: { value: "staff, Branch A" } });
    await userEvent.type(within(form).getByLabelText("Reason (kept in the audit log)"), "x");
    await userEvent.click(within(form).getByRole("button", { name: "Propose change" }));
    expect(within(form).getByText("Enter a whole number from 0 to 100.")).toBeInTheDocument();
    expect(within(form).getByText(/Use up to 8 different lower-case names/)).toBeInTheDocument();
    expect(posted()).toEqual([]);

    fireEvent.change(within(form).getByLabelText("Share of customers offered FacePal (%)"), { target: { value: "10" } });
    fireEvent.change(within(form).getByLabelText("Groups offered FacePal whatever the share"), { target: { value: "" } });
    await userEvent.click(within(form).getByLabelText("Switch FacePal off for every customer"));
    await userEvent.click(within(form).getByRole("button", { name: "Propose change" }));
    expect(posted()[0]!.params).toEqual({ version: 3, min_version: "1.4.0", rollout_percent: 10, cohorts: [], kill_switch: true });
  });

  it("IN-04 the fraud manager and the auditor see the rollout without a change button; the tenant file is named until the first change", async () => {
    sdk = { ...sdk, version: 0, changed_at: undefined, allowed_actions: [] };
    render(<App />);
    const card = (await screen.findByRole("heading", { name: "Bank app rollout" })).closest("section")!;
    expect(await within(card).findByText("Set by FacePal, not yet changed here")).toBeInTheDocument();
    expect(within(card).queryByRole("button", { name: "Change rollout" })).toBeNull();
  });
});
