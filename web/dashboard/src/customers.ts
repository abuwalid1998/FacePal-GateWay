// Customers (CU-01 to CU-06, ADR-0043): what the BFF sends about one customer's FacePal profile
// and the rules the page applies to it. Identifiers arrive masked for roles without customer
// data, and the page never unmasks anything. No card number and nothing about a face exists here.
import { compareAmounts } from "./format";
import type { FaceCheck } from "./faceChecks";

export type CustomerStatus = "ACTIVE" | "BLOCKED" | "SWITCHED_OFF";
export const BLOCK_REASONS = ["FRAUD_SUSPECTED", "CUSTOMER_REQUEST", "DEVICE_LOST", "DEVICE_COMPROMISED", "COMPLIANCE", "OTHER"] as const;
export type BlockReason = (typeof BLOCK_REASONS)[number];
export const METHOD_TYPES = ["iburaq_alias", "account_token", "network_token", "wallet"] as const;
export const DEVICE_STATUSES = ["ACTIVE", "BLOCKED", "REENROLMENT_REQUIRED", "REVOKED"] as const;

export interface Limits {
  per_payment: string;
  per_day: string;
  currency: string;
}

/** CU-04: the highest the bank may set, the lower of its product limits and the iBURAQ caps. */
export interface LimitCaps extends Limits {
  iburaq_per_payment?: string;
  iburaq_per_day?: string;
}

export interface PaymentMethod {
  id: string;
  type: string;
  label?: string;
  masked_reference?: string;
  is_default?: boolean;
}

export interface Block {
  id: string;
  scope: "customer" | "device";
  device_id?: string;
  reason_code?: string;
  reason?: string;
  created_at?: string;
  created_by?: string;
  expires_at?: string;
  lifted_at?: string;
  lifted_by?: string;
  active?: boolean;
}

export interface Device {
  id: string;
  model?: string;
  os?: string;
  platform?: string;
  sdk_version?: string;
  status?: string;
  enrolled_at?: string;
  revoked_at?: string;
  last_used_at?: string;
  attestations?: { at?: string; type?: string; sha256?: string }[];
  /** Absent when the roles do not see face checks. */
  face_checks?: FaceCheck[];
}

export interface Customer {
  fpid: string;
  status: CustomerStatus;
  enrolled_at?: string;
  consent_at?: string;
  idplus_link?: "verified" | "pending" | "failed";
  reenrolment_requested_at?: string;
  limits?: Limits;
  limit_caps?: LimitCaps;
  masked_accounts?: string[];
  payment_methods?: PaymentMethod[];
  blocks?: Block[];
  devices?: Device[];
  masked: boolean;
  allowed_actions?: string[];
}

/** A value the BFF masked: never offered as an action's target. */
export const masked = (v: string) => v.includes("…");

/** What a customer reference looks like: an FPID or a payment ID (the BFF checks it again). */
export const validRef = (v: string) => /^[a-z]{2,4}_[0-9A-Za-z]{1,40}$/.test(v);

const AMOUNT = /^(0|[1-9][0-9]{0,14})\.[0-9]{2}$/;

export type LimitProblem = "format" | "zero" | "order" | "cap_payment" | "cap_day" | "bank_payment" | "bank_day";

/**
 * CU-04: why a proposed pair of limits would be refused, or null. Compared as decimal strings;
 * a limit above an iBURAQ cap is named as such, so the message is the one the vault would give.
 */
export function limitProblem(perPayment: string, perDay: string, caps?: LimitCaps): LimitProblem | null {
  if (!AMOUNT.test(perPayment) || !AMOUNT.test(perDay)) return "format";
  if (compareAmounts(perPayment, "0.00") <= 0) return "zero";
  if (compareAmounts(perPayment, perDay) > 0) return "order";
  if (!caps) return null;
  if (caps.iburaq_per_payment && compareAmounts(perPayment, caps.iburaq_per_payment) > 0) return "cap_payment";
  if (caps.iburaq_per_day && compareAmounts(perDay, caps.iburaq_per_day) > 0) return "cap_day";
  if (compareAmounts(perPayment, caps.per_payment) > 0) return "bank_payment";
  if (compareAmounts(perDay, caps.per_day) > 0) return "bank_day";
  return null;
}

/** The blocks still in force, newest first as the vault sends them. */
export const activeBlocks = (c: Customer) => (c.blocks ?? []).filter((b) => b.active);

/** CU-06: devices enrolled before the request must enrol again; later ones are not affected. */
export function awaitsReEnrolment(c: Customer, d: Device): boolean {
  if (d.status === "REENROLMENT_REQUIRED") return true;
  if (!c.reenrolment_requested_at || !d.enrolled_at || d.revoked_at) return false;
  return new Date(d.enrolled_at).getTime() < new Date(c.reenrolment_requested_at).getTime();
}
