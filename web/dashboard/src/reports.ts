// Reports (BRD "Report catalogue", RP-F1, RP-F3 to RP-F5, ADR-0030). The BFF decides who may run
// what, fetches the figures, adds the watermark and keeps the file with its SHA-256; this file
// only says how the catalogue is grouped and how a cell reads on screen.
import { ZONE } from "./format";
import { percent } from "./integrations";
import { formatAmount } from "./money";

export interface CatalogueItem {
  id: string;
  group: string;
  available: boolean;
  regulatory: boolean;
  /** What the report builder may choose from, and which of them may be added up (ADR-0073). */
  columns?: string[];
  summable?: string[];
}

export const FILTER_OPS = ["eq", "ne", "contains", "gte", "lte"] as const;
export type FilterOp = (typeof FILTER_OPS)[number];

export interface Shape {
  columns: string[];
  filters: { column: string; op: FilterOp; value: string }[];
  group_by: string[];
  sums: string[];
}

export interface CustomReport {
  id: string;
  name: string;
  report_id: string;
  shape: Shape;
}

export interface Draft extends Shape {
  name: string;
  mode: "rows" | "totals";
}

/** A builder draft as the BFF takes it: columns in the report's own order, and only what its mode uses. */
export function shapeOf(d: Draft, order: string[]): Shape {
  const sorted = (list: string[]) => order.filter((c) => list.includes(c));
  const filters = d.filters.map((f) => ({ ...f, value: f.value.trim() }));
  return d.mode === "rows"
    ? { columns: sorted(d.columns), filters, group_by: [], sums: [] }
    : { columns: [], filters, group_by: sorted(d.group_by), sums: sorted(d.sums) };
}

export interface RunSummary {
  id: string;
  report_id: string;
  /** The saved report it was made from, if any. */
  custom_name?: string | null;
  from: string;
  to: string;
  time_zone: string;
  merchant_id?: string | null;
  requested_by: string;
  requested_name?: string | null;
  requested_at: string;
  row_count: number;
  sha256: string;
  regulatory: boolean;
  keep_until: string;
  watermark: string;
  /** What this user may do about the file: BR-11 and the export permission (ADR-0080). */
  export?: "allowed" | "needs_approval" | "denied";
}

export interface Run extends RunSummary {
  columns: string[];
  rows: (string | null)[][];
  /** When the source worked out the figures; for the lakehouse reports, the morning's build. */
  generated_at?: string | null;
}

/** The BRD's seven groups, in its order. */
export const GROUPS = ["payments", "face", "fraud", "money", "regulatory", "platform", "access"] as const;

/** Reports whose figures can be cut to one merchant (gateway-v1 `merchant_id`). */
export const BY_MERCHANT = new Set(["RP-01", "RP-02", "RP-03", "RP-04", "RP-07", "RP-08", "RP-19", "RP-23", "RP-25"]);

/** Built in the lakehouse each morning (ADR-0039): days are the business date, not a time zone. */
export const LAKEHOUSE = new Set(["RP-08", "RP-19", "RP-21", "RP-22", "RP-23", "RP-24"]);

/** Statements by billing month: the months from the month of `from` to that of `to`. */
export const MONTHLY = new Set(["RP-08", "RP-19", "RP-23", "RP-24"]);

/** Reports that are a snapshot now; the period does not change them. */
export const SNAPSHOT = new Set(["RP-05"]);

/** The bank's own zone first, and UTC. */
export const zones = () => [...new Set([ZONE, "UTC"])];

const RATE = new Set(["refund_rate", "dispute_rate", "success_rate", "share_of_all", "availability", "capacity_used", "share_of_month", "pass_rate", "step_up_rate", "fail_rate"]);
export const MONEY = new Set([
  "credited_value",
  "amount",
  "payment_value",
  "fees",
  "revenue_share",
  "facepal_net",
  "amount_requested",
  "amount_returned",
  "confirmed_value",
  "value_saved",
  "value_lost",
  "refund_value",
  "net",
]);
const COUNT = new Set([
  "row_count",
  "payments",
  "credited",
  "failed",
  "in_progress",
  "p50_ms",
  "p95_ms",
  "over_10s",
  "open",
  "past_due",
  "sign_ins",
  "role_changes",
  "position",
  "incidents",
  "open_now",
  "minutes_affected",
  "attempt",
  "facepal_records",
  "matched",
  "breaks",
  "carried",
  "missing_in_iburaq",
  "missing_in_facepal",
  "missing_in_bank",
  "missing_in_acquirer",
  "amount_differs",
  "fee_differences",
  "age_days",
  "peak_minute_payments",
  "closed",
  "resolved",
  "written_off",
  "within_service_level",
  "outside_service_level",
  "requests",
  "approved_by_checker",
  "checks",
  "passed",
  "step_up",
  "blocked",
  "failed_capture",
  "failed_geometry",
  "failed_rppg",
  "failed_deepfake",
  "failed_match",
  "failed_signing",
  "attempts",
  "fraud_attempts",
  "count",
  "alerts",
  "past_resolution_due",
  "confirmed_payments",
  "saved_payments",
  "stepped_up",
  "held",
  "declined",
  "fpids",
  "devices",
  "merchants",
  "hits",
  "payments_checked",
  "declined_per_payment",
  "declined_daily",
  "declined_customer_per_payment",
  "declined_customer_daily",
  "breaches",
  "limits_not_recorded",
  "refunds",
  "new_fpids",
  "idplus_linked",
  "idplus_not_linked",
  "devices_added",
  "reenrolments_requested",
  "devices_reenrolled",
]);

/** Right-aligned on screen: counts, rates and amounts. */
export const isNumeric = (column: string) => COUNT.has(column) || RATE.has(column) || MONEY.has(column);

/** A cell as shown: rates as percentages and amounts grouped, both by integer arithmetic; empty as a dash. */
export function cellText(column: string, value: string | null, row: (string | null)[], columns: string[], locale: string): string {
  if (value === null || value === "") return "–";
  if (RATE.has(column)) return percent(value) || value;
  if (MONEY.has(column)) return formatAmount(value, row[columns.indexOf("currency")] ?? "", locale);
  if ((column === "billing_month" || column === "statement_month") && /^\d{4}-\d{2}-01$/.test(value)) return value.slice(0, 7);
  return value;
}

const DAY = /^\d{4}-\d{2}-\d{2}$/;
const toDay = (d: Date) => d.toISOString().slice(0, 10);

/** Yesterday to yesterday, in the calendar of [now]; daily reports default to the last whole day. */
export function defaultPeriod(now: Date = new Date()): { from: string; to: string } {
  const y = toDay(new Date(now.getTime() - 86_400_000));
  return { from: y, to: y };
}

/** The BFF's own rule: real dates, `to` on or after `from`, at most 400 days apart. */
export function validPeriod(from: string, to: string): boolean {
  if (!DAY.test(from) || !DAY.test(to)) return false;
  const f = Date.parse(`${from}T00:00:00Z`);
  const t = Date.parse(`${to}T00:00:00Z`);
  if (Number.isNaN(f) || Number.isNaN(t) || toDay(new Date(f)) !== from || toDay(new Date(t)) !== to) return false;
  return t >= f && (t - f) / 86_400_000 <= 400;
}

export const MERCHANT = /^mer_[0-9A-Za-z]{1,40}$/;

export const FORMATS = ["csv", "xlsx", "pdf"] as const;
export type FileFormat = (typeof FORMATS)[number];

/** The stored CSV has the codes and one language; Excel and PDF come in the reader's (ADR-0072). */
export const fileUrl = (id: string, format: FileFormat = "csv", lang = "en") =>
  `/api/reports/runs/${encodeURIComponent(id)}/file${format === "csv" ? "" : `?format=${format}&lang=${lang}`}`;

/** The texts a report file needs: report and column names, and the words around them (ADR-0072). */
export const reportLabels = (all: Record<string, string>): Record<string, string> =>
  Object.fromEntries(
    Object.entries(all)
      .filter(([k]) => k.startsWith("rpn.") || k.startsWith("col.") || k === "rp.until" || k === "rp.watermark" || k === "rp.empty")
      .sort(([a], [b]) => (a < b ? -1 : 1)),
  );
