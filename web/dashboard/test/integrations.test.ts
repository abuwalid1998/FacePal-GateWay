import { describe, expect, it } from "vitest";
import { i18n } from "../src/i18n";
import { percent, serviceName, sorted, troubled, type IntegrationStatus } from "../src/integrations";

const s = (service: string, state: IntegrationStatus["state"]): IntegrationStatus => ({ service, state, error_rate: "0.0000", answers: 0 });

describe("integrations", () => {
  it("IN-01 rates are shown from their decimal strings without floating point", () => {
    expect(percent("0.0125")).toBe("1.25%");
    expect(percent("0.0000")).toBe("0.00%");
    expect(percent("1.0000")).toBe("100.00%");
    expect(percent("0.1000")).toBe("10.00%");
    expect(percent("0.5")).toBe("");
  });

  it("IN-01 the page lists the gateway, iBURAQ and the connector first, and the strip worst first", () => {
    const items = [s("connector", "DEGRADED"), s("zeta", "OPERATIONAL"), s("iburaq", "DOWN"), s("gateway", "OPERATIONAL")];
    expect(sorted(items).map((i) => i.service)).toEqual(["gateway", "iburaq", "connector", "zeta"]);
    expect(troubled(items).map((i) => i.service)).toEqual(["iburaq", "connector"]);
  });

  it("IN-01 FacePal's own status notice comes first on the page and in the strip, named in both languages", () => {
    const items = [s("gateway", "OPERATIONAL"), s("iburaq", "DOWN"), s("facepal", "DOWN")];
    expect(sorted(items).map((i) => i.service)).toEqual(["facepal", "gateway", "iburaq"]);
    expect(troubled(items).map((i) => i.service)).toEqual(["facepal", "iburaq"]);
    expect(serviceName(i18n("en").t, "facepal")).toBe("FacePal service status");
    expect(serviceName(i18n("ar").t, "facepal")).not.toBe("facepal");
  });
});
