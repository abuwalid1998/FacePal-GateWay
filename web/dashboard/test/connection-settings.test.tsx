import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Me } from "../src/api";
import { ConnectionSettings, changed, problem, type SettingField } from "../src/components/ConnectionSettings";

const me = { user_id: "u_eng_1", roles: ["ENG"], modules: ["integrations"], csrf_token: "c", expires_at: "2099-01-01T00:00:00Z" } as Me;
const field = (name: string, type: SettingField["type"], more: Partial<SettingField> = {}): SettingField => ({ name, type, required: false, applied: false, ...more });
const iburaq = {
  service: "iburaq",
  version: 2,
  settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22", slow_after_seconds: "20" },
  changed_at: "2027-01-10T08:00:00Z",
  changed_by: "u_eng_1",
  approved_by: "u_eng_2",
  testable: true,
  allowed_actions: ["change_integration"],
  fields: [
    field("participant_id", "text", { required: true }),
    field("bank_bic", "bic", { required: true }),
    field("connector_reference", "reference"),
    field("slow_after_seconds", "number", { applied: true, default: "10", min: 1, max: 60 }),
    field("unknown_limit", "number", { applied: true, default: "3", min: 1, max: 100 }),
  ],
};
const history = {
  items: [
    { version: 2, settings: iburaq.settings, changed_at: "2027-01-10T08:00:00Z", changed_by: "u_eng_1", approved_by: "u_eng_2" },
    { version: 1, settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22" }, changed_at: "2027-01-02T08:00:00Z", changed_by: "u_eng_2", approved_by: "u_eng_1" },
  ],
  next_cursor: null,
};

let answers: Record<string, { status?: number; body: unknown }>;
let sent: { path: string; body: Record<string, unknown> }[];

beforeEach(() => {
  sent = [];
  answers = {
    "/api/integrations/settings/iburaq": { body: iburaq },
    "/api/integrations/settings/iburaq/history": { body: history },
    "/api/integrations/settings/iburaq/connection": { body: { ok: true, latency_ms: 41, checked_at: "2027-01-12T08:00:00Z" } },
    "/api/actions": { status: 201, body: { id: "act_1", status: "PENDING", checkers: ["ENG"] } },
  };
  vi.stubGlobal("fetch", async (url: string | URL, init?: RequestInit) => {
    const path = new URL(String(url), "http://localhost").pathname;
    if (init?.method === "POST") sent.push({ path, body: JSON.parse(String(init.body)) as Record<string, unknown> });
    const a = answers[path] ?? { status: 404, body: { code: "NOT_FOUND" } };
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});
afterEach(() => vi.unstubAllGlobals());

describe("connection settings", () => {
  it("IN-04 checks a value before anyone is asked to approve it", () => {
    const number = field("n", "number", { min: 1, max: 60 });
    expect([problem(number, "60"), problem(number, "61"), problem(number, "1.5"), problem(number, "")]).toEqual([null, "cs.badNumber", "cs.badNumber", null]);
    expect(problem(field("p", "text", { required: true }), " ")).toBe("cs.needed");
    expect(problem(field("r", "reference"), "my actual key")).toBe("cs.badReference");
    expect(problem(field("a", "amount"), "0.00")).toBe("cs.badAmount");
    expect(problem(field("a", "amount"), "50000.00")).toBeNull();
    expect(changed({ a: "1", b: "2" }, { b: "3", c: "4" })).toEqual(["a", "b", "c"]);
  });

  it("IN-04 shows which settings FacePal works with, and FacePal's value where the bank set none", async () => {
    render(<ConnectionSettings me={me} />);
    expect(await screen.findByRole("heading", { name: "Used by FacePal" })).toBeInTheDocument();
    expect(screen.getByText("(FacePal's value)")).toBeInTheDocument();
    expect(screen.getByText(/Version 2, in force since .* Made by u_eng_1, approved by u_eng_2/)).toBeInTheDocument();
  });

  it("IN-04 proposes the whole set from the version on screen, showing what would change", async () => {
    render(<ConnectionSettings me={me} />);
    await userEvent.click(await screen.findByRole("button", { name: "Change settings" }));
    const form = screen.getByRole("form", { name: "Change settings: iBURAQ" });
    const slow = within(form).getByLabelText(/Slow after/);
    await userEvent.clear(slow);
    await userEvent.type(slow, "90");
    await userEvent.type(within(form).getByLabelText(/Reason/), "slower at night");
    await userEvent.click(within(form).getByRole("button", { name: "Send for approval" }));
    expect(within(form).getByText("Give a whole number from 1 to 60.")).toBeInTheDocument();
    expect(sent).toEqual([]);
    await userEvent.clear(slow);
    await userEvent.type(slow, "30");
    expect(within(form).getByText("30")).toBeInTheDocument();
    await userEvent.click(within(form).getByRole("button", { name: "Send for approval" }));
    expect(await screen.findByText(/approval/i, { selector: ".outcome" })).toBeInTheDocument();
    expect(sent[0]!.body).toMatchObject({
      action: "change_integration",
      target: "iburaq",
      params: { version: 2, settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22", slow_after_seconds: "30" } },
    });
  });

  it("IN-05 rolls back by proposing an earlier version's values from the version in force", async () => {
    render(<ConnectionSettings me={me} />);
    await userEvent.click(await screen.findByRole("button", { name: "Roll back to version 1" }));
    const form = screen.getByRole("form", { name: "Roll back to version 1" });
    await userEvent.type(within(form).getByLabelText(/Reason/), "back to normal");
    await userEvent.click(within(form).getByRole("button", { name: "Send for approval" }));
    await screen.findByText(/approval/i, { selector: ".outcome" });
    expect(sent[0]!.body.params).toEqual({ version: 2, settings: { participant_id: "PS-0077", bank_bic: "SBKAPS22" } });
  });

  it("IN-04 tests the connection and says plainly when nothing answered", async () => {
    render(<ConnectionSettings me={me} />);
    await userEvent.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText(/connector answered in/)).toBeInTheDocument();
    answers["/api/integrations/settings/iburaq/connection"] = { body: { ok: false, latency_ms: 2000, checked_at: "2027-01-12T08:00:00Z" } };
    await userEvent.click(screen.getByRole("button", { name: "Test connection" }));
    expect(await screen.findByText(/connector did not answer/)).toBeInTheDocument();
  });

  it("CM-03 is not there for a role the BFF refuses, and offers an auditor no change", async () => {
    answers["/api/integrations/settings/iburaq"] = { body: { ...iburaq, allowed_actions: [] } };
    const { unmount } = render(<ConnectionSettings me={me} />);
    await screen.findByRole("heading", { name: "Used by FacePal" });
    expect(screen.queryByRole("button", { name: /Change settings|Roll back|Test connection/ })).toBeNull();
    unmount();
    answers["/api/integrations/settings/iburaq"] = { status: 403, body: { code: "NOT_PERMITTED" } };
    const { container } = render(<ConnectionSettings me={me} />);
    await vi.waitFor(() => expect(container).toBeEmptyDOMElement());
  });
});
