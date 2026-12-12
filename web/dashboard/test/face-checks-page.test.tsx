import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { rate, timeline } from "../src/faceChecks";

let calls: { path: string; method: string; body?: string; key?: string | null }[];
let roles: string[];
let fraudQueue: boolean;

const checks = [
  {
    id: "fc_1",
    created_at: "2026-12-12T08:00:00.123Z",
    payment_id: "pay_01",
    result: "failed",
    reason_code: "EVIDENCE_MATCH_LOW",
    failed_step: "match",
    fraud_type: "FF-07",
    scores: { match: 0.41, liveness: 0.93, rppg: 0.8, deepfake: 0.04 },
    rppg_pulse: true,
    camera_integrity: "real",
    attestation: "passed",
    device: { model: "Pixel 9", os_version: "Android 15", rooted: false },
    device_id: "dev_…T0B",
    model_version: "fr-2.3.1",
    sdk_version: "1.4.0",
    durations_ms: { capture: 400, geometry: 120, rppg: 900, deepfake: 210, match: 35 },
  },
  { id: "fc_2", created_at: "2026-12-12T07:59:00.000Z", payment_id: "pay_02", result: "passed", scores: { match: 0.97, liveness: 0.99, deepfake: 0.01 }, sdk_version: "1.4.0" },
];

const stats = {
  from: "2026-12-11T08:00:00Z",
  to: "2026-12-12T08:00:00Z",
  total: 3,
  by_result: { passed: 2, failed: 1 },
  by_failed_step: { match: 1 },
  by_fraud_type: { "FF-07": 1 },
  by_device_model: [{ key: "Pixel 9", total: 3, failed: 1, fraud: 1 }],
  by_sdk_version: [{ key: "1.4.0", total: 3, failed: 1, fraud: 1 }],
};

beforeEach(() => {
  calls = [];
  roles = ["FRA"];
  fraudQueue = true;
  window.history.replaceState(null, "", "/");
  vi.stubGlobal("fetch", async (input: string, init?: RequestInit) => {
    const url = new URL(input, "https://dashboard.test");
    const headers = (init?.headers ?? {}) as Record<string, string>;
    calls.push({ path: url.pathname + url.search, method: init?.method ?? "GET", body: init?.body as string | undefined, key: headers["Idempotency-Key"] ?? null });
    const visible = checks.map((c) => (fraudQueue ? c : { ...c, fraud_type: undefined }));
    const routes: Record<string, { status?: number; body: unknown }> = {
      "/api/me": { body: { user_id: "u_7", roles, modules: ["face_recognition"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" } },
      "/api/face-checks": { body: { items: url.searchParams.get("fraud_only") ? visible.filter((c) => c.fraud_type) : visible, next_cursor: null, fraud_queue: fraudQueue } },
      "/api/face-checks/fc_1": { body: { ...visible[0], allowed_actions: fraudQueue ? ["label_face_check"] : [] } },
      "/api/face-checks/stats": { body: fraudQueue ? stats : { ...stats, by_fraud_type: undefined } },
      "/api/actions": { body: { id: "act_1", action: "label_face_check", status: "DONE", checkers: [] } },
    };
    const a = routes[url.pathname] ?? { status: 404, body: { code: "NOT_FOUND" } };
    return new Response(JSON.stringify(a.body), { status: a.status ?? 200, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

describe("face recognition", () => {
  it("FC-01 lists the checks with result words, scores and device, and passes the filters on", async () => {
    window.history.replaceState(null, "", "/face-checks");
    render(<App />);
    const table = ((await screen.findAllByText("1.4.0", { selector: "td bdi" }, { timeout: 2000 }))[0]!).closest("table")!;
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows[0]).toHaveTextContent("× Failed");
    expect(rows[0]).toHaveTextContent("0.41");
    expect(rows[0]).toHaveTextContent("Pixel 9");
    expect(rows[1]).toHaveTextContent("✓ Passed");

    await userEvent.selectOptions(screen.getByLabelText("Result"), "failed");
    await userEvent.type(screen.getByLabelText("Device model"), "SM-S921B");
    const match = screen.getByRole("group", { name: "Match score" });
    await userEvent.type(within(match).getByLabelText("To"), "0.5");
    await userEvent.type(within(screen.getByRole("group", { name: "Liveness score" })).getByLabelText("From"), "2");
    await userEvent.click(screen.getByRole("button", { name: "Search" }));
    const last = calls.filter((c) => c.path.startsWith("/api/face-checks?")).pop()!;
    // An out-of-range bound is left out rather than sent.
    expect(last.path).toBe("/api/face-checks?result=failed&device_model=SM-S921B&match_max=0.5&limit=50");
  });

  it("FC-02 the detail names the failing step, marks later steps not judged and shows the evidence", async () => {
    window.history.replaceState(null, "", "/face-checks/fc_1");
    render(<App />);
    const detail = (await screen.findByRole("heading", { name: /Face check/ })).closest("section")!;
    expect(await within(detail).findByText(/at the Match step/)).toBeInTheDocument();
    const steps = within(detail).getAllByRole("listitem").map((li) => li.textContent);
    expect(steps).toEqual(["✓CapturePassed400 ms", "✓GeometryPassed120 ms", "✓rPPG pulsePassed900 ms", "✓DeepfakePassed210 ms", "×MatchFailed35 ms", "–SigningNot judged"]);
    expect(detail).toHaveTextContent("EVIDENCE_MATCH_LOW");
    expect(detail).toHaveTextContent("Detected (signal quality 80)");
    expect(detail).toHaveTextContent("Real camera");
    expect(within(detail).getByRole("link", { name: "pay_01" })).toHaveAttribute("href", "/transactions/pay_01");
  });

  it("FC-03 the face fraud queue lists attempts by type with counts per type", async () => {
    window.history.replaceState(null, "", "/face-checks/fraud");
    render(<App />);
    const counts = await screen.findByRole("list", { name: "Attempts by type in this period" });
    expect(within(counts).getAllByRole("listitem")).toHaveLength(9);
    expect(counts).toHaveTextContent("FF-07 Impostor 1");
    expect(counts).toHaveTextContent("FF-01 Printed photo 0");
    expect(await screen.findByText("Impostor", { selector: "td span" })).toBeInTheDocument();
    expect(calls.map((c) => c.path)).toContain("/api/face-checks?fraud_only=true&limit=50");
  });

  it("FC-03 the fraud queue tab is shown only when the BFF says the roles open it", async () => {
    fraudQueue = false;
    roles = ["OPS"];
    window.history.replaceState(null, "", "/face-checks");
    render(<App />);
    const nav = await screen.findByRole("navigation", { name: "Face recognition views" });
    (await screen.findAllByText("1.4.0", { selector: "td bdi" }, { timeout: 2000 }))[0]!;
    expect(within(nav).queryByRole("link", { name: "Face fraud queue" })).toBeNull();
    expect(within(nav).getByRole("link", { name: "Statistics" })).toBeInTheDocument();
  });

  it("FC-04 statistics show rates computed from counts, causes, devices and SDK versions", async () => {
    window.history.replaceState(null, "", "/face-checks/stats");
    render(<App />);
    expect(await screen.findByText("66.7%")).toBeInTheDocument();
    expect(screen.getAllByText("33.3%").length).toBeGreaterThan(0);
    const cause = screen.getByRole("heading", { name: "Failures by cause" }).nextElementSibling!;
    expect(cause).toHaveTextContent("Match133.3%");
    expect(screen.getByRole("heading", { name: "By device model" }).nextElementSibling).toHaveTextContent("Pixel 9333.3%1");
    expect(screen.getByRole("heading", { name: "Face fraud attempts by type" })).toBeInTheDocument();
  });

  it("FC-05 the module carries the privacy notice and shows no image", async () => {
    window.history.replaceState(null, "", "/face-checks/fc_1");
    render(<App />);
    await screen.findByRole("heading", { name: /Face check/ });
    expect(screen.getByText(/No face image, video or template ever leaves the customer's phone/)).toBeInTheDocument();
    expect(document.querySelector("img, video, canvas")).toBeNull();
  });

  it("FC-06 a fraud analyst labels a check through an action with a reason and a fresh key", async () => {
    window.history.replaceState(null, "", "/face-checks/fc_1");
    render(<App />);
    const send = await screen.findByRole("button", { name: "Send label" });
    await userEvent.click(send);
    expect(screen.getByText("Choose a label before sending.")).toBeInTheDocument();
    expect(calls.some((c) => c.method === "POST")).toBe(false);
    await userEvent.click(screen.getByLabelText("Confirmed fraud"));
    await userEvent.type(screen.getByLabelText(/Reason/), "customer reported the phone stolen");
    await userEvent.click(send);
    expect(await screen.findByRole("status")).toHaveTextContent("Labelled “Confirmed fraud”");
    const post = calls.find((c) => c.method === "POST")!;
    expect(post.path).toBe("/api/actions");
    expect(JSON.parse(post.body!)).toEqual({ action: "label_face_check", target: "fc_1", params: { label: "confirmed_fraud" }, reason: "customer reported the phone stolen" });
    expect(post.key).toMatch(/^[0-9a-f-]{36}$/);
  });

  it("FC-06 roles that may not label see no label form", async () => {
    fraudQueue = false;
    window.history.replaceState(null, "", "/face-checks/fc_1");
    render(<App />);
    await screen.findByText(/at the Match step/);
    expect(screen.queryByRole("button", { name: "Send label" })).toBeNull();
  });

  it("FC-04 rates use integer arithmetic and round half up", () => {
    expect(rate(1, 3)).toBe("33.3%");
    expect(rate(2, 3)).toBe("66.7%");
    expect(rate(1, 8)).toBe("12.5%");
    expect(rate(1, 2000)).toBe("0.1%");
    expect(rate(0, 0)).toBe("0.0%");
    expect(rate(5, 5)).toBe("100.0%");
  });

  it("FC-02 a passed check passed every step", () => {
    expect(timeline({ id: "x", result: "passed" }).every((s) => s.state === "passed")).toBe(true);
  });
});
