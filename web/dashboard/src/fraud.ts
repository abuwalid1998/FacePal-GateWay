// Fraud centre (FD-01 to FD-10, ADR-0041, ADR-0042): what the BFF sends and the rules the page
// applies to it. Scores arrive only for roles with fraud scores; identifiers arrive masked for
// roles without customer data, and the page never unmasks anything.
import { compareAmounts } from "./format";
import type { I18n, Key } from "./i18n";

export type Priority = "P1" | "P2" | "P3";
export type AlertStatus = "NEW" | "IN_REVIEW" | "ESCALATED" | "CLOSED_FRAUD" | "CLOSED_GENUINE";
export type CaseStatus = "OPEN" | "INVESTIGATING" | "CONFIRMED_FRAUD" | "CLOSED";
export type Band = "LOW" | "MEDIUM" | "HIGH" | "CRITICAL";

export const PRIORITIES: Priority[] = ["P1", "P2", "P3"];
export const ALERT_STATUSES: AlertStatus[] = ["NEW", "IN_REVIEW", "ESCALATED", "CLOSED_FRAUD", "CLOSED_GENUINE"];
export const ALERT_TYPES = ["RISK_HIGH", "RISK_CRITICAL", "FACE_CHECKS_REPEATED", "WATCHLIST_HIT"] as const;
export const CASE_STATUSES: CaseStatus[] = ["OPEN", "INVESTIGATING", "CONFIRMED_FRAUD", "CLOSED"];
/** The reason codes a closing takes (FD-06): an FF code or a pattern when fraud, else why not. */
export const FRAUD_REASONS = ["FF-01", "FF-02", "FF-03", "FF-04", "FF-05", "FF-06", "FF-07", "FF-08", "FF-09", "ACCOUNT_TAKEOVER", "SOCIAL_ENGINEERING", "OTHER"] as const;
export const CLOSING_REASONS = ["GENUINE", "INSUFFICIENT_EVIDENCE", "DUPLICATE", "OTHER"] as const;
export const WATCH_KINDS = ["device", "fpid", "account", "merchant"] as const;
export type WatchKind = (typeof WATCH_KINDS)[number];
export const MAX_CASE_PAYMENTS = 500;

export interface Alert {
  id: string;
  type: string;
  priority: Priority;
  status: AlertStatus;
  assignee?: string;
  payment_id?: string;
  created_at?: string;
  score?: number;
  band?: Band;
  fraud_type?: string;
  amount?: string;
  currency?: string;
  merchant_id?: string;
  device_id?: string;
  watchlist_kind?: string;
  ack_due_at?: string;
  resolve_due_at?: string;
  acknowledged_at?: string;
  escalated_at?: string;
  escalated_to?: "FRM" | "HEAD_OF_RISK";
  closed_at?: string;
  case_id?: string;
  note?: string;
}

export interface Held {
  payment_id: string;
  amount: string;
  currency: string;
  merchant_id?: string;
  risk_band?: Band;
  held_at?: string;
  hold_until: string;
}

export interface Parties {
  fpids: string[];
  device_ids: string[];
  merchant_ids: string[];
}

export interface CaseEntry {
  id: string;
  kind: "created" | "note" | "task" | "task_done" | "evidence" | "link" | "status" | "referral";
  at: string;
  actor?: string;
  text?: string;
  task_id?: string;
  done?: boolean;
  status?: string;
  evidence?: { name: string; reference: string; sha256: string };
  payment_ids?: string[];
  parties?: Partial<Parties>;
}

export interface FraudCase {
  id: string;
  status: CaseStatus;
  title?: string;
  payment_ids?: string[];
  closure_reason?: string;
  approver?: string;
  created_at?: string;
  updated_at?: string;
  created_by?: string;
  closed_at?: string;
  referred_at?: string;
  alert_ids?: string[];
  open_tasks?: number;
  parties?: Parties;
  entries?: CaseEntry[];
  allowed_actions?: string[];
}

export interface WatchEntry {
  kind: WatchKind;
  value: string;
  expires_at?: string;
  reason?: string;
  added_at?: string;
  added_by?: string;
}

export interface Rule {
  id: string;
  description: string;
  enabled?: boolean;
  value?: string;
  unit?: "points" | "count" | "score" | "minutes" | "hours" | "amount";
  currency?: string;
  level?: "bank" | "model";
  stricter?: "lower" | "higher";
  facepal_limit?: string;
}

export interface Risk {
  score: number;
  band: Band;
  model_version: string;
  reasons: string[];
  reason_details?: { code: string; text?: string; points: number }[];
  action?: "APPROVE" | "STEP_UP" | "HOLD" | "DECLINE";
  rules_version?: string;
  assessed_at?: string;
}

export interface FraudStats {
  from?: string;
  to?: string;
  total: number;
  open?: number;
  closed_fraud: number;
  closed_genuine: number;
  median_minutes_to_close?: number | null;
  breached?: number;
  by_type: Record<string, number>;
  by_priority: Record<string, number>;
  value_saved: { currency: string; amount: string }[];
}

export interface FraudPage<T> {
  items: T[];
  next_cursor?: string | null;
  allowed_actions?: string[];
}

export const closedAlert = (a: Alert) => a.status === "CLOSED_FRAUD" || a.status === "CLOSED_GENUINE";
export const closedCase = (c: FraudCase) => c.status === "CONFIRMED_FRAUD" || c.status === "CLOSED";

/**
 * FD-01: the countdown an alert is held to. Until someone takes it, the acknowledgement time;
 * then the resolution time. A closed alert has none.
 */
export function slaDue(a: Alert): { due: string; kind: "ack" | "resolve" } | null {
  if (closedAlert(a)) return null;
  if (!a.acknowledged_at && a.ack_due_at) return { due: a.ack_due_at, kind: "ack" };
  return a.resolve_due_at ? { due: a.resolve_due_at, kind: "resolve" } : null;
}

/** FD-01: an unassigned P1 that is still open flashes (still, with reduced motion). */
export const flashes = (a: Alert) => a.priority === "P1" && !a.assignee && !closedAlert(a);

/** The queue order: open before closed, then the nearest service level first, P1 before P2 on a tie. */
export function queueOrder(a: Alert, b: Alert): number {
  const da = slaDue(a)?.due;
  const db = slaDue(b)?.due;
  if (!da !== !db) return da ? -1 : 1;
  if (da && db && da !== db) return Date.parse(da) - Date.parse(db);
  return a.priority.localeCompare(b.priority);
}

/** Every band has words and a mark as well as a colour (AN-07). */
export const BAND_MARK: Record<Band, string> = {
  LOW: "○",
  MEDIUM: "◐",
  HIGH: "●",
  CRITICAL: "◆",
};
export const bandText = (t: I18n["t"], b: Band) => t(`band.${b}` as Key);
export const alertTypeText = (t: I18n["t"], type: string) => ((ALERT_TYPES as readonly string[]).includes(type) ? t(`fdt.${type}` as Key) : type);
export const reasonText = (t: I18n["t"], code: string) => (code.startsWith("FF-") ? t(`ff.${code}` as Key) : t(`fdr.${code}` as Key));

/** FD-09: alerts closed as fraud out of all closed alerts, by integer arithmetic (as in RP-14). */
export function truePositiveRate(s: Pick<FraudStats, "closed_fraud" | "closed_genuine">): string {
  const closed = s.closed_fraud + s.closed_genuine;
  if (closed <= 0) return "–";
  const tenths = Math.floor((s.closed_fraud * 2000 + closed) / (closed * 2));
  return `${Math.floor(tenths / 10)}.${tenths % 10}%`;
}
export function falsePositiveRate(s: Pick<FraudStats, "closed_fraud" | "closed_genuine">): string {
  return truePositiveRate({
    closed_fraud: s.closed_genuine,
    closed_genuine: s.closed_fraud,
  });
}

const AMOUNT = /^(0|[1-9][0-9]{0,14})(\.[0-9]{1,2})?$/;
const WHOLE = /^(0|[1-9][0-9]{0,14})$/;

/**
 * FD-08: whether a proposed value is well formed and within FacePal's limit in the direction the
 * bank may move it. Values compare as decimal strings, never as floats.
 */
export function proposalProblem(r: Rule, value: string): "format" | "limit" | "same" | null {
  if (!(r.unit === "amount" ? AMOUNT : WHOLE).test(value)) return "format";
  if (r.value !== undefined && compareAmounts(value, r.value) === 0) return "same";
  if (r.facepal_limit === undefined || !r.stricter) return null;
  const c = compareAmounts(value, r.facepal_limit);
  // "lower" means lower is stricter: the bank may not go above FacePal's bound, and the reverse.
  return (r.stricter === "lower" && c > 0) || (r.stricter === "higher" && c < 0) ? "limit" : null;
}

/** FD-07: a watchlist entry as the action sends it (only the members the BFF accepts). */
export function sendable(e: WatchEntry): Pick<WatchEntry, "kind" | "value" | "expires_at" | "reason"> {
  return {
    kind: e.kind,
    value: e.value,
    ...(e.expires_at ? { expires_at: e.expires_at } : {}),
    ...(e.reason ? { reason: e.reason } : {}),
  };
}

export const VALUE = /^[A-Za-z0-9._:-]{1,80}$/;
export const SHA256 = /^[0-9a-f]{64}$/;
/** A value the BFF masked (it ends "…abc"): it can be shown but never sent back as a target. */
export const masked = (v: string) => v.includes("…");
export const expired = (e: WatchEntry, now: number) => e.expires_at !== undefined && Date.parse(e.expires_at) <= now;

/** The tabs of the Fraud centre, by path segment. */
export const VIEWS = ["alerts", "holds", "cases", "watchlists", "rules", "stats"] as const;
export type View = (typeof VIEWS)[number];
export function viewOf(path: string): { view: View; id?: string } {
  const [, , seg, id] = path.split("/");
  if (!seg) return { view: "alerts" };
  if ((VIEWS as readonly string[]).includes(seg)) return { view: seg as View, id: id ? decodeURIComponent(id) : undefined };
  return { view: "alerts" };
}
