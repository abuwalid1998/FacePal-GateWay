import { describe, expect, it } from "vitest";
import { cellText, defaultPeriod, isNumeric, validPeriod } from "../src/reports";

const columns = ["date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate", "credited_value"];
const row = ["2027-01-12", "account", "ILS", "1203", "1180", "20", "3", "0.9809", "1234567.50"];

describe("reports", () => {
  it("RP-F1 rates read as percentages and amounts as grouped decimals, never through floats", () => {
    expect(cellText("success_rate", "0.9809", row, columns, "en-GB")).toBe("98.09%");
    expect(cellText("share_of_all", "1.0000", row, columns, "en-GB")).toBe("100.00%");
    expect(cellText("credited_value", "1234567.50", row, columns, "en-GB")).toBe("1,234,567.50 ILS");
    expect(cellText("credited_value", "90071992547409.99", row, columns, "en-GB")).toBe("90,071,992,547,409.99 ILS");
    expect(cellText("reason_code", null, row, columns, "en-GB")).toBe("–");
    expect(cellText("station", "iburaq", row, columns, "en-GB")).toBe("iburaq");
    expect(isNumeric("p95_ms")).toBe(true);
    expect(isNumeric("station")).toBe(false);
  });

  it("RP-F1 a period is two real dates, in order, at most 400 days apart", () => {
    expect(validPeriod("2027-01-01", "2027-01-31")).toBe(true);
    expect(validPeriod("2027-01-31", "2027-01-01")).toBe(false);
    expect(validPeriod("2027-02-30", "2027-03-01")).toBe(false);
    expect(validPeriod("2026-01-01", "2027-02-06")).toBe(false);
    expect(validPeriod("2026-01-01", "2027-02-05")).toBe(true);
    expect(validPeriod("", "2027-01-01")).toBe(false);
    expect(defaultPeriod(new Date("2027-01-13T08:00:00Z"))).toEqual({ from: "2027-01-12", to: "2027-01-12" });
  });
});
