import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { awaitsReEnrolment, limitProblem, type Customer } from "../src/customers";
import type { Result } from "../src/faceChecks";

let calls: { path: string; method: string; body?: string; key?: string | null }[];
let answers: Record<string, { status?: number; body: unknown }>;
let actionStatus: { status: string; checkers: string[] };

const FPID = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0A";
const DEV = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B";
const OLD = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0C";

const check = (id: string, result: Result, match: number) => ({
  id,
  created_at: "2027-01-12T08:00:00Z",
  device_id: DEV,
  result,
  scores: { match },
  device: { model: "Pixel 9" },
});

function customer(over: Partial<Customer> = {}): Customer {
  return {
    fpid: FPID,
    status: "ACTIVE",
    enrolled_at: "2026-01-02T08:00:00Z",
    consent_at: "2026-01-02T08:00:00Z",
    idplus_link: "verified",
    masked_accounts: ["••••4321"],
    limits: { per_payment: "500.00", per_day: "2000.00", currency: "ILS" },
    limit_caps: { per_payment: "1000.00", per_day: "4000.00", currency: "ILS", iburaq_per_payment: "1000.00", iburaq_per_day: "4000.00" },
    payment_methods: [{ id: "acc_01", type: "account_token", label: "Current account", masked_reference: "••••4321", is_default: true }],
    blocks: [
      {
        id: "blk_1",
        scope: "customer",
        reason_code: "CUSTOMER_REQUEST",
        reason: "travelling",
        created_at: "2026-11-01T08:00:00Z",
        created_by: "u_9",
        lifted_at: "2026-11-03T08:00:00Z",
        active: false,
      },
    ],
    devices: [
      {
        id: DEV,
        model: "Pixel 9",
        os: "15",
        platform: "android",
        sdk_version: "1.2.0",
        status: "ACTIVE",
        enrolled_at: "2026-01-02T08:00:00Z",
        last_used_at: "2027-01-12T08:00:00Z",
        attestations: [{ at: "2026-01-02T08:00:00Z", type: "android_key", sha256: "b".repeat(64) }],
        face_checks: [check("fc_1", "passed", 0.97), check("fc_2", "failed", 0.41)],
      },
      { id: OLD, model: "iPhone 13", platform: "ios", os: "17.1", status: "REVOKED", revoked_at: "2026-06-01T08:00:00Z", face_checks: [] },
    ],
    masked: false,
    allowed_actions: ["block_customer", "change_customer_limits", "force_re_enrolment"],
    ...over,
  };
}

beforeEach(() => {
  calls = [];
  actionStatus = { status: "DONE", checkers: [] };
  window.history.replaceState(null, "", "/");
  answers = {
    "/api/me": {
      body: {
        user_id: "u_7",
        roles: ["FRA"],
        modules: ["transactions", "face_recognition", "fraud_centre", "customers"],
        csrf_token: "c",
        expires_at: "2027-01-01T00:00:00Z",
      },
    },
    [`/api/customers/${FPID}`]: { body: customer() },
    [`/api/customers/${FPID}/payments`]: {
      body: { items: [{ id: "pay_1", status: "CREDITED", amount: "1250.00", currency: "ILS", merchant_id: "M-12345", created_at: "2027-01-12T08:00:00Z" }], next_cursor: null },
    },
    [`/api/customers/${FPID}/face-checks`]: { body: { items: [check("fc_1", "passed", 0.97)], next_cursor: null } },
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

describe("customers", () => {
  it("CU-01 CU-02 the profile: status, payment methods by token only, limits, devices with their last checks", async () => {
    window.history.replaceState(null, "", `/customers/${FPID}`);
    render(<App />);
    expect(await screen.findByRole("heading", { name: `FacePal ID ${FPID}` })).toBeInTheDocument();
    expect(screen.getByText("FacePal on")).toBeInTheDocument();
    expect(screen.getByText("Verified")).toBeInTheDocument();
    expect(screen.getByText("Current account")).toBeInTheDocument();
    expect(screen.getByText("Bank account")).toBeInTheDocument();
    expect(document.body.textContent).not.toMatch(/4111|card_number/);

    const limits = screen.getByRole("table", { name: "Customer limits beside the highest the bank may set" });
    expect(within(limits).getByRole("row", { name: /Per payment/ })).toHaveTextContent("500.00 ILS1,000.00 ILS1,000.00 ILS");

    const pixel = screen.getByRole("article", { name: `Pixel 9 ${DEV}` });
    expect(pixel).toHaveTextContent("Active");
    expect(pixel).toHaveTextContent("android 15");
    expect(pixel).toHaveTextContent("android_key");
    const rows = within(within(pixel).getByRole("table")).getAllByRole("row").slice(1);
    expect(rows).toHaveLength(2);
    expect(rows[1]).toHaveTextContent("Failed");
    expect(rows[1]).toHaveTextContent("0.41");
    expect(within(rows[0]!).getByRole("link")).toHaveAttribute("href", "/face-checks/fc_1");
    const old = screen.getByRole("article", { name: `iPhone 13 ${OLD}` });
    expect(old).toHaveTextContent("Removed");
    expect(within(old).queryByRole("button")).toBeNull();
    // A lifted block is history, not an action.
    expect(screen.getByText("travelling")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Lift this block" })).toBeNull();
  });

  it("CU-03 blocking one device with a reason code, a reason and a fresh key", async () => {
    window.history.replaceState(null, "", `/customers/${FPID}`);
    render(<App />);
    const pixel = await screen.findByRole("article", { name: `Pixel 9 ${DEV}` });
    await userEvent.click(within(pixel).getByRole("button", { name: "Block this device" }));
    await userEvent.click(within(pixel).getByRole("button", { name: "Send" }));
    expect(posted()).toEqual([]);
    await userEvent.selectOptions(within(pixel).getByLabelText("Reason code"), "DEVICE_LOST");
    await userEvent.type(within(pixel).getByLabelText(/Reason \(kept/), "phone stolen");
    await userEvent.click(within(pixel).getByRole("button", { name: "Send" }));
    expect(await screen.findByText("Blocked. The gateway refuses new payments within 5 seconds.")).toBeInTheDocument();
    expect(posted()).toEqual([
      {
        action: "block_customer",
        target: FPID,
        params: { scope: "device", reason_code: "DEVICE_LOST", device_id: DEV },
        reason: "phone stolen",
        key: expect.stringMatching(/^[0-9a-f-]{36}$/),
      },
    ]);
  });

  it("CU-03 a blocked customer shows red, offers the lift only to those allowed, and the lift waits for a checker", async () => {
    actionStatus = { status: "PENDING", checkers: ["FRM"] };
    answers[`/api/customers/${FPID}`] = {
      body: customer({
        blocks: [{ id: "blk_2", scope: "customer", reason_code: "FRAUD_SUSPECTED", reason: "case fcs_1", created_at: "2027-01-12T08:00:00Z", created_by: "u_7", active: true }],
        allowed_actions: ["unblock_customer", "change_customer_limits"],
      }),
    };
    window.history.replaceState(null, "", `/customers/${FPID}`);
    render(<App />);
    expect(await screen.findByText("Blocked")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Block FacePal" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "Lift this block" }));
    await userEvent.type(screen.getByLabelText(/Reason \(kept/), "customer verified in branch");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(await screen.findByText("Sent for approval. A FRM must approve it before it runs.")).toBeInTheDocument();
    expect(posted()[0]).toMatchObject({ action: "unblock_customer", target: FPID, params: { block_id: "blk_2" } });
  });

  it("CU-04 a limit above the iBURAQ cap is refused with a clear message before anything is sent", async () => {
    window.history.replaceState(null, "", `/customers/${FPID}`);
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Change limits" }));
    const perPayment = screen.getByLabelText(/^Per payment/);
    await userEvent.clear(perPayment);
    await userEvent.type(perPayment, "1500.00");
    expect(screen.getByRole("alert")).toHaveTextContent("Above the iBURAQ cap of 1,000.00 ILS per payment.");
    await userEvent.type(screen.getByLabelText(/Reason \(kept/), "salary raised");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    expect(posted()).toEqual([]);

    await userEvent.clear(perPayment);
    await userEvent.type(perPayment, "800.00");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    await screen.findByText("Limits changed.");
    expect(posted()[0]).toMatchObject({ action: "change_customer_limits", params: { per_payment: "800.00", per_day: "2000.00", currency: "ILS" } });
  });

  it("CU-04 limits are compared as decimal strings", () => {
    const caps = { per_payment: "900.00", per_day: "4000.00", currency: "ILS", iburaq_per_payment: "1000.00", iburaq_per_day: "4000.00" };
    expect(limitProblem("100.00", "50.00", caps)).toBe("order");
    expect(limitProblem("0.00", "50.00", caps)).toBe("zero");
    expect(limitProblem("100", "500.00", caps)).toBe("format");
    expect(limitProblem("1000.01", "4000.00", caps)).toBe("cap_payment");
    expect(limitProblem("950.00", "4000.00", caps)).toBe("bank_payment");
    expect(limitProblem("100.00", "4000.01", caps)).toBe("cap_day");
    expect(limitProblem("900.00", "4000.00", caps)).toBeNull();
  });

  it("CU-06 the re-enrolment request, and devices enrolled before it marked as awaiting it", async () => {
    window.history.replaceState(null, "", `/customers/${FPID}`);
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Ask to enrol again" }));
    await userEvent.type(screen.getByLabelText(/Reason \(kept/), "new glasses keep failing");
    await userEvent.click(screen.getByRole("button", { name: "Send" }));
    await screen.findByText("Requested. The next payment attempt asks the customer to enrol again.");
    expect(posted()[0]).toMatchObject({ action: "force_re_enrolment", target: FPID, params: {} });

    const c = customer({ reenrolment_requested_at: "2027-01-01T00:00:00Z" });
    expect(awaitsReEnrolment(c, c.devices![0]!)).toBe(true);
    expect(awaitsReEnrolment(c, { ...c.devices![0]!, enrolled_at: "2027-01-02T00:00:00Z" })).toBe(false);
    expect(awaitsReEnrolment(c, c.devices![1]!)).toBe(false);
  });

  it("CU-01 a masked reader opens the customer by payment and is offered nothing to act on", async () => {
    answers["/api/customers/pay_1"] = {
      body: customer({ fpid: "fp_…T0A", masked: true, devices: [{ ...customer().devices![0]!, id: "dev_…T0B" }], allowed_actions: [] }),
    };
    window.history.replaceState(null, "", "/customers");
    render(<App />);
    const ref = await screen.findByLabelText("FacePal ID or payment ID");
    await userEvent.type(ref, "not an id");
    await userEvent.click(screen.getByRole("button", { name: "Open" }));
    expect(screen.getByText("Enter an ID such as fp_01J… or pay_01J….")).toBeInTheDocument();
    await userEvent.clear(ref);
    await userEvent.type(ref, "pay_1");
    await userEvent.click(screen.getByRole("button", { name: "Open" }));
    expect(await screen.findByText("Customer details are masked for your role.")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "FacePal ID fp_…T0A" })).toBeInTheDocument();
    for (const name of ["Block FacePal", "Change limits", "Ask to enrol again", "Block this device"]) expect(screen.queryByRole("button", { name })).toBeNull();
    expect(screen.queryByText("travelling")).toBeNull();

    window.history.pushState(null, "", "/customers/fp_unknown");
    window.dispatchEvent(new PopStateEvent("popstate"));
    expect(await screen.findByText(/No customer found for this reference/)).toBeInTheDocument();
  });

  it("CU-05 payment and face check history for the customer's devices, linked to their modules", async () => {
    window.history.replaceState(null, "", `/customers/${FPID}/payments`);
    render(<App />);
    const link = await screen.findByRole("link", { name: "pay_1" });
    expect(link).toHaveAttribute("href", "/transactions/pay_1");
    expect(screen.getByText("1,250.00 ILS")).toBeInTheDocument();
    expect(calls.map((c) => c.path)).toContain(`/api/customers/${FPID}/payments?limit=50`);

    await userEvent.click(screen.getByRole("link", { name: "Face checks" }));
    expect(await screen.findByText(/No face image, video or template ever leaves/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /12\/01|01\/12|12-01|2027/ })).toHaveAttribute("href", "/face-checks/fc_1");
  });

  it("CU-05 a payment's detail opens its customer by the payment", async () => {
    answers["/api/payments/pay_1"] = {
      body: { id: "pay_1", status: "CREDITED", amount: "10.00", currency: "ILS", customer_fpid: "fp_…T0A", created_at: "2027-01-12T08:00:00Z", masked: true },
    };
    answers["/api/payments/pay_1/journey"] = { body: { items: [], next_cursor: null } };
    answers["/api/payments"] = { body: { items: [], next_cursor: null } };
    window.history.replaceState(null, "", "/transactions/pay_1");
    render(<App />);
    expect(await screen.findByRole("link", { name: "Open the customer" })).toHaveAttribute("href", "/customers/pay_1");
  });
});
