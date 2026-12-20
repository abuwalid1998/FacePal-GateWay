import { render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "../src/App";
import { olderThan, shareOf, type SdkDeviceSummary, type SdkRollout } from "../src/integrations";

let sdk: SdkRollout;
let devices: SdkDeviceSummary;
let devicesStatus: number;

beforeEach(() => {
  devicesStatus = 200;
  window.history.replaceState(null, "", "/integrations");
  sdk = { min_version: "1.4.0", rollout_percent: 10, cohorts: [], kill_switch: false, version: 3, changed_at: "2027-01-12T09:15:00Z", allowed_actions: [] };
  devices = {
    as_of: "2027-01-12T10:00:00Z",
    days: 30,
    devices: 120,
    by_settings_version: [
      { version: 3, devices: 70 },
      { version: 2, devices: 30 },
    ],
    not_reported: 20,
    by_sdk_version: [
      { sdk_version: "1.5.0", devices: 90 },
      { sdk_version: "1.3.2", devices: 30 },
    ],
  };
  vi.stubGlobal("fetch", async (input: string) => {
    const url = new URL(input, "https://dashboard.test");
    if (url.pathname === "/api/integrations/sdk/devices") {
      return new Response(JSON.stringify(devicesStatus === 200 ? devices : { code: "X" }), { status: devicesStatus, headers: { "Content-Type": "application/json" } });
    }
    const answers: Record<string, unknown> = {
      "/api/me": { user_id: "u_x", roles: ["ENG"], modules: ["overview", "integrations"], csrf_token: "c", expires_at: "2027-01-01T00:00:00Z" },
      "/api/integrations/status": { reported: true, items: [{ service: "gateway", state: "OPERATIONAL", error_rate: "0.0000", answers: 1 }] },
      "/api/integrations/maintenance": { items: [], allowed_actions: [] },
      "/api/integrations/sdk": sdk,
      "/api/integrations/sdk/history": { items: [], next_cursor: null },
    };
    const body = answers[url.pathname];
    return new Response(JSON.stringify(body ?? { code: "NOT_FOUND" }), { status: body ? 200 : 404, headers: { "Content-Type": "application/json" } });
  });
});

afterEach(() => vi.unstubAllGlobals());

describe("device rollout", () => {
  it("IN-09 shares are worked out with whole numbers, and versions compare part by part", () => {
    expect(shareOf(70, 120)).toBe("58.3%");
    expect(shareOf(1, 3)).toBe("33.3%");
    expect(shareOf(2, 3)).toBe("66.7%");
    expect(shareOf(120, 120)).toBe("100.0%");
    expect(shareOf(0, 0)).toBe("—");
    expect(olderThan("1.3.2", "1.4.0")).toBe(true);
    expect(olderThan("1.10.0", "1.4.0")).toBe(false);
    expect(olderThan("1.4.0", "1.4.0")).toBe(false);
    expect(olderThan("not a version", "1.4.0")).toBe(false);
  });

  it("IN-09 the page says how many phones hold the change in force, then each change and SDK version", async () => {
    render(<App />);
    const section = await screen.findByRole("region", { name: "Phones reached" });
    expect(section).toHaveTextContent("70 of 120 phones (58.3%) hold change 3, the change in force.");
    expect(section).toHaveTextContent("Phones that approved a payment in the last 30 days");
    const versions = within(screen.getByRole("table", { name: "Phones by change" })).getAllByRole("row");
    expect(versions.map((r) => r.textContent)).toEqual(["ChangePhonesShare", "Change 3 (in force)7058.3%", "Change 230" + "25.0%", "SDK too old to say2016.7%"]);
    const sdks = within(screen.getByRole("table", { name: "Phones by SDK version" })).getAllByRole("row");
    expect(sdks[2]).toHaveTextContent("1.3.2");
    expect(sdks[2]).toHaveTextContent("Below the oldest allowed (1.4.0)");
    expect(sdks[1]).not.toHaveTextContent("Below");
  });

  it("IN-09 with no phones counted yet the page says so, and a refusal hides the section", async () => {
    devices = { ...devices, devices: 0, by_settings_version: [], not_reported: 0, by_sdk_version: [] };
    const { unmount } = render(<App />);
    expect(await screen.findByText("No phone has approved a payment in the last 30 days.")).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "Phones by change" })).not.toBeInTheDocument();
    unmount();
    devicesStatus = 403;
    render(<App />);
    await screen.findByRole("heading", { name: "Bank app rollout" });
    await new Promise((r) => setTimeout(r, 20));
    expect(screen.queryByRole("region", { name: "Phones reached" })).not.toBeInTheDocument();
  });
});
