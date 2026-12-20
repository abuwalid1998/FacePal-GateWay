// The Exceptions module's rules (BRD "Problem resolution", RS-02 to RS-08, ADR-0028), kept out of
// the page so they can be tested alone. The BFF decides which fixes a user may start
// (`allowed_actions`); this file only turns them into buttons and requests.
import { outcomeNeeded, type Dispute } from "./disputes";
import type { I18n } from "./i18n";

export interface ExceptionChange {
  at: string;
  before_status?: string;
  after_status: string;
  owner?: string;
  fix?: string;
  reason?: string;
  actor?: string;
  checker?: string;
}

export interface ExceptionItem {
  id: string;
  type: string;
  payment_id: string;
  owner?: string;
  status: string;
  due_at: string;
  raised_at?: string;
  updated_at?: string;
  fixes_applied?: string[];
  reason?: string;
  amount?: string;
  currency?: string;
  payment_status?: string;
  payment_reason_code?: string;
  history?: ExceptionChange[];
  allowed_actions: string[];
  /** EX-08 only (ADR-0063). */
  dispute?: Dispute;
}

export interface ActionView {
  id: string;
  action: string;
  target: string;
  params: Record<string, unknown>;
  reason: string;
  maker_id: string;
  maker_role: string;
  status: string;
  checkers: string[];
  moves_money: boolean;
  expires_at?: string | null;
  created_at: string;
  may_decide?: boolean | null;
  result_code?: string | null;
  decision_note?: string | null;
}

export const EX_TYPES = ["EX-01", "EX-02", "EX-03", "EX-04", "EX-05", "EX-06", "EX-07", "EX-08", "EX-09", "EX-10"] as const;
export const EX_STATUSES = ["OPEN", "IN_PROGRESS", "AWAITING_APPROVAL", "RESOLVED", "WRITTEN_OFF"] as const;
export const ACTIVE = "OPEN,IN_PROGRESS,AWAITING_APPROVAL";
export const BULK_LIMIT = 50;

export const closed = (e: ExceptionItem) => e.status === "RESOLVED" || e.status === "WRITTEN_OFF";

/** RS-02: time left until the service level, or how far past it. */
export function due(dueAt: string, now: number): { ms: number; breached: boolean } {
  const ms = Date.parse(dueAt) - now;
  return { ms: Math.abs(ms), breached: ms < 0 };
}

/** A span in minutes, hours and minutes, or days and hours. */
export function span(t: I18n["t"], ms: number): string {
  const minutes = Math.floor(ms / 60_000);
  if (minutes < 60) return t("span.min", { n: Math.max(minutes, 0) });
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return t("span.h", { h: hours, m: minutes % 60 });
  return t("span.d", { d: Math.floor(hours / 24), h: hours % 24 });
}

export function dueText(t: I18n["t"], dueAt: string, now: number): string {
  const d = due(dueAt, now);
  return t(d.breached ? "ex.overdue" : "ex.dueIn", { time: span(t, d.ms) });
}

/** A button on an exception: `update_exception` shows as assign, start and resolve. */
export type Fix = "assign" | "start" | "resolve" | string;

/** RS-03: only what the BFF allowed, only while the exception is open. */
export function fixesFor(e: ExceptionItem, userId: string): Fix[] {
  if (closed(e)) return [];
  return e.allowed_actions.flatMap((a): Fix[] => {
    if (a !== "update_exception") return [a];
    const out: Fix[] = [];
    if (e.owner !== userId) out.push("assign");
    if (e.status === "OPEN") out.push("start");
    out.push("resolve");
    return out;
  });
}

export const fixAction = (f: Fix) => (f === "assign" || f === "start" || f === "resolve" ? "update_exception" : f);

/** The extra fields a fix asks for, besides the reason. */
export const FIX_FIELDS: Record<string, ("reason_code" | "amount")[]> = { request_recall: ["reason_code"], request_refund: ["amount"] };
export const RECALL_REASONS = ["DUPL", "FRAD", "TECH", "CUST", "AM09"] as const;

/** Fixes on the payment go to the payment; the rest change the exception itself. */
const ON_PAYMENT = new Set(["send_inquiry", "retry_technical_reject", "resend_merchant_webhook", "request_recall", "request_refund"]);

export interface Proposal {
  action: string;
  target: string;
  params: Record<string, string>;
  reason: string;
}

/** RS-08: every fix carries a reason; assigning records who took it. */
export function proposal(f: Fix, e: ExceptionItem, userId: string, form: { reason: string; reason_code?: string; amount?: string; outcome?: string }): Proposal {
  const action = fixAction(f);
  const target = ON_PAYMENT.has(action) ? e.payment_id : e.id;
  const params: Record<string, string> = {};
  if (f === "assign") params.owner = userId;
  if (f === "start") params.status = "IN_PROGRESS";
  if (f === "resolve") params.status = "RESOLVED";
  if (outcomeNeeded(f, e) && form.outcome) params.outcome = form.outcome;
  if (action === "request_recall" && form.reason_code) params.reason_code = form.reason_code;
  if (action === "request_refund") {
    params.amount = form.amount || e.amount || "";
    params.currency = e.currency ?? "ILS";
  }
  return { action, target, params, reason: form.reason.trim() };
}

/** A fix may be sent once it has a reason and the fields it needs; amounts are decimal strings. */
export function ready(f: Fix, form: { reason: string; reason_code?: string; amount?: string; outcome?: string }, e?: Pick<ExceptionItem, "type">): boolean {
  if (!form.reason.trim() || form.reason.length > 500) return false;
  if (e && outcomeNeeded(f, e) && !form.outcome) return false;
  const fields = FIX_FIELDS[fixAction(f)] ?? [];
  if (fields.includes("reason_code") && !form.reason_code) return false;
  if (fields.includes("amount") && form.amount !== undefined && !/^(0|[1-9]\d{0,14})\.\d{2}$/.test(form.amount)) return false;
  return true;
}

/** RS-05: bulk approval takes one type of action at a time, at most 50. */
export function canSelect(selected: ActionView[], a: ActionView): boolean {
  if (!a.may_decide) return false;
  if (selected.some((s) => s.id === a.id)) return true;
  return selected.length < BULK_LIMIT && (selected.length === 0 || selected[0]!.action === a.action);
}
