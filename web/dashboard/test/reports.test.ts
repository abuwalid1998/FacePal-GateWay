import { describe, expect, it } from "vitest";
import { BY_MERCHANT, LAKEHOUSE, MONTHLY, cellText, defaultPeriod, isNumeric, validPeriod } from "../src/reports";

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

  it("RP-23 RP-24 statements: fees as amounts, months as months, counts right-aligned (ADR-0039)", () => {
    const cols = ["billing_month", "merchant_id", "currency", "payments", "payment_value", "fees", "fee_differences"];
    const r = ["2026-11-01", "mer_001", "ILS", "2", "150.00", "1.35", "0"];
    expect(cellText("billing_month", "2026-11-01", r, cols, "en-GB")).toBe("2026-11");
    expect(cellText("fees", "1.35", r, cols, "en-GB")).toBe("1.35 ILS");
    expect(cellText("payment_value", "1500000.00", r, cols, "en-GB")).toBe("1,500,000.00 ILS");
    expect(isNumeric("fee_differences") && isNumeric("age_days") && isNumeric("revenue_share")).toBe(true);
    expect(isNumeric("end_to_end_id")).toBe(false);
  });

  it("RP-02 RP-06 RP-07 RP-25 the engine's new reports: shares as percentages, amounts asked and returned as decimals (ADR-0050)", () => {
    const cols = ["request_type", "request_status", "currency", "requests", "approved_by_checker", "amount_requested", "amount_returned"];
    const r = ["recall", "ACCEPTED", "ILS", "1", "1", "10.10", "10.10"];
    expect(cellText("amount_requested", "1500.00", r, cols, "en-GB")).toBe("1,500.00 ILS");
    expect(cellText("amount_returned", "0.00", r, cols, "en-GB")).toBe("0.00 ILS");
    expect(cellText("capacity_used", "0.0010", r, cols, "en-GB")).toBe("0.10%");
    expect(cellText("share_of_month", "0.4000", r, cols, "en-GB")).toBe("40.00%");
    for (const c of ["peak_minute_payments", "closed", "resolved", "written_off", "within_service_level", "outside_service_level", "requests", "approved_by_checker"]) {
      expect(isNumeric(c)).toBe(true);
    }
    expect(isNumeric("peak_minute") || isNumeric("hour") || isNumeric("channel")).toBe(false);
  });

  it("RP-09 RP-10 RP-11 RP-13 face reports: rates as percentages, counts right-aligned, score buckets and versions as text (ADR-0050)", () => {
    const cols = ["date", "checks", "passed", "step_up", "failed", "blocked", "pass_rate", "step_up_rate", "fail_rate"];
    const r = ["2027-03-10", "5", "2", "1", "1", "1", "0.4000", "0.2000", "0.4000"];
    expect(cellText("pass_rate", "0.4000", r, cols, "en-GB")).toBe("40.00%");
    expect(cellText("fail_rate", "1.0000", r, cols, "en-GB")).toBe("100.00%");
    for (const c of ["checks", "passed", "step_up", "blocked", "failed_capture", "failed_signing", "attempts", "fraud_attempts", "count"]) {
      expect(isNumeric(c)).toBe(true);
    }
    expect(isNumeric("bucket_from") || isNumeric("os_version") || isNumeric("sdk_version") || isNumeric("score")).toBe(false);
    expect(cellText("bucket_to", "1.0", r, cols, "en-GB")).toBe("1.0");
  });

  it("RP-14 RP-16 RP-17 RP-20 fraud reports: values as amounts in their currency, counts right-aligned, rule values as text (ADR-0050)", () => {
    const cols = ["month", "currency", "confirmed_payments", "confirmed_value", "saved_payments", "value_saved", "value_lost"];
    const r = ["2026-11", "ILS", "3", "475.50", "2", "420.50", "55.00"];
    expect(cellText("value_saved", "420.50", r, cols, "en-GB")).toBe("420.50 ILS");
    expect(cellText("value_lost", "90071992547409.99", r, cols, "en-GB")).toBe("90,071,992,547,409.99 ILS");
    for (const c of ["alerts", "past_resolution_due", "confirmed_payments", "saved_payments", "stepped_up", "held", "declined"]) {
      expect(isNumeric(c)).toBe(true);
    }
    expect(isNumeric("proposed_value") || isNumeric("age_band") || isNumeric("priority") || isNumeric("rule_id")).toBe(false);
  });

  it("RP-15 RP-18 RP-28 case register, watchlist and limits: counts right-aligned, case value in its currency, entries as text (ADR-0050)", () => {
    const cols = ["case_id", "case_status", "closure_reason", "payments", "currency", "payment_value"];
    expect(cellText("payment_value", "350.25", ["fc_c1", "CONFIRMED_FRAUD", "ACCOUNT_TAKEOVER", "2", "ILS", "350.25"], cols, "en-GB")).toBe("350.25 ILS");
    for (const c of ["fpids", "devices", "merchants", "hits", "payments_checked", "declined_customer_daily", "breaches", "limits_not_recorded"]) {
      expect(isNumeric(c)).toBe(true);
    }
    expect(isNumeric("entry") || isNumeric("entry_kind") || isNumeric("case_id") || isNumeric("closure_reason")).toBe(false);
    expect(cellText("entry", "dev_…456", ["device", "dev_…456"], ["entry_kind", "entry"], "en-GB")).toBe("dev_…456");
  });

  it("RP-08 RP-12 RP-19 merchant activity and risk by billing month, enrolments per week (ADR-0050)", () => {
    for (const id of ["RP-08", "RP-19"]) expect(LAKEHOUSE.has(id) && MONTHLY.has(id) && BY_MERCHANT.has(id)).toBe(true);
    expect(LAKEHOUSE.has("RP-12") || BY_MERCHANT.has("RP-12")).toBe(false);
    const cols = ["statement_month", "merchant_id", "currency", "payments", "payment_value", "refunds", "refund_value", "fees", "net"];
    const r = ["2026-11-01", "mer_002", "ILS", "0", "0.00", "1", "10.00", "0.00", "-10.00"];
    expect(cellText("net", "-10.00", r, cols, "en-GB")).toBe("-10.00 ILS");
    expect(cellText("statement_month", "2026-11-01", r, cols, "en-GB")).toBe("2026-11");
    expect(cellText("refund_value", "10.00", r, cols, "en-GB")).toBe("10.00 ILS");
    expect(cellText("refund_rate", "0.3333", ["2026-11-01", "mer_001", "ILS", "3", "1", "0.3333", "high"], cols, "en-GB")).toBe("33.33%");
    for (const c of ["refunds", "new_fpids", "idplus_linked", "idplus_not_linked", "devices_added", "reenrolments_requested", "devices_reenrolled"]) {
      expect(isNumeric(c)).toBe(true);
    }
    expect(isNumeric("risk_level") || isNumeric("week_starting") || isNumeric("statement_month")).toBe(false);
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
