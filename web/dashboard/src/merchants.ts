// Merchants (ME-01 to ME-03, ADR-0044): what the BFF sends about the bank's merchants and the
// month's figures, and the small rules the page applies. The figures are the merchant statement's
// own lines, so amounts stay decimal strings; the refund rate is a four-digit decimal string and
// becomes a percentage with integer arithmetic. No IBAN and no customer data exist here.
import type { Alert } from "./fraud";

export const MERCHANT_STATUSES = ["ACTIVE", "SUSPENDED", "CLOSED"] as const;
export type MerchantStatus = (typeof MERCHANT_STATUSES)[number];
export const RISK_LEVELS = ["low", "medium", "high"] as const;
export type RiskLevel = (typeof RISK_LEVELS)[number];
/** gateway-v1 MerchantPaymentStatus, in the order a payment request moves. */
export const PAYMENT_STATUSES = [
  "CREATED",
  "AUTHORISED",
  "HELD",
  "SUBMITTED",
  "SENT",
  "UNKNOWN",
  "CREDITED",
  "FINAL",
  "DECLINED",
  "REJECTED",
  "EXPIRED",
  "CANCELLED",
  "REFUNDED",
] as const;

/** One merchant's figures in one currency for the billing month. */
export interface ActivityLine {
  merchant_id: string;
  currency: string;
  payments: number;
  payment_value: string;
  refunds: number;
  refund_value: string;
  fees: string;
  net: string;
  refund_rate?: string;
  risk_level?: RiskLevel;
  /** EX-08 disputes opened in the month on the merchant's payments (ME-02, ADR-0063). */
  disputes?: number;
  dispute_rate?: string;
}

export interface Totals {
  currency: string;
  payments: number;
  payment_value: string;
  refunds: number;
  refund_value: string;
  fees: string;
  net: string;
  disputes?: number;
}

export interface Merchant {
  id: string;
  name: string;
  masked_account?: string;
  category_code?: string;
  fee_plan?: string;
  status: MerchantStatus;
  onboarded_at?: string;
  terminals?: number;
  activity?: ActivityLine[];
  risk_level?: RiskLevel;
}

export interface MerchantList {
  month: string;
  generated_at?: string;
  activity_available: boolean;
  items: Merchant[];
  totals: Totals[];
  next_cursor?: string | null;
}

export interface Suspension {
  id: string;
  merchant_id: string;
  reason?: string;
  created_at?: string;
  created_by?: string;
  approved_by?: string;
  lifted_at?: string;
  lifted_by?: string;
}

export interface Refund {
  refund_id: string;
  payment_id: string;
  amount: string;
  currency: string;
  status?: string;
  created_at: string;
}

export interface MerchantDetail extends Merchant {
  month: string;
  generated_at?: string;
  activity_available: boolean;
  suspension?: Suspension;
  suspensions?: Suspension[];
  payment_counts?: Record<string, number>;
  recent_refunds?: Refund[];
  /** Absent when the roles do not see fraud scores. */
  fraud_alerts?: Partial<Alert>[];
  allowed_actions?: string[];
}

export interface MerchantPayment {
  request_id: string;
  payment_id?: string;
  terminal_id?: string;
  amount: string;
  currency: string;
  status: string;
  reason_code?: string;
  end_to_end_id?: string;
  created_at: string;
}

const MONTH = /^([0-9]{4})-(0[1-9]|1[0-2])$/;
export const validMonth = (v: string) => MONTH.test(v);

/** The billing month `by` months away, by integer arithmetic on year and month. */
export function shiftMonth(month: string, by: number): string {
  const m = MONTH.exec(month);
  if (!m) return month;
  const n = Number(m[1]) * 12 + (Number(m[2]) - 1) + by;
  return `${String(Math.floor(n / 12)).padStart(4, "0")}-${String((n % 12) + 1).padStart(2, "0")}`;
}

/** The search the merchant API takes: empty, or 2 to 80 characters. */
export const validQuery = (v: string) => v === "" || (v.length >= 2 && v.length <= 80);

/** "0.0250" → "2.50%": the four fraction digits are hundredths of a percent. */
export function ratePercent(rate: string): string {
  const m = /^([0-9]+)\.([0-9]{4})$/.exec(rate);
  if (!m) return "–";
  const e4 = BigInt(m[1]!) * 10000n + BigInt(m[2]!);
  return `${(e4 / 100n).toString()}.${(e4 % 100n).toString().padStart(2, "0")}%`;
}

/** The status counts in the order a payment request moves, then anything newer. */
export function orderedCounts(counts: Record<string, number> = {}): [string, number][] {
  const known = (PAYMENT_STATUSES as readonly string[]).filter((s) => counts[s] !== undefined);
  const rest = Object.keys(counts)
    .filter((s) => !known.includes(s))
    .sort();
  return [...known, ...rest].map((s) => [s, counts[s]!]);
}
