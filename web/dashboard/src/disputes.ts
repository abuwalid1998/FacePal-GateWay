// Customer disputes (BRD EX-08, ADR-0063): an EX-08 a person opens on a payment that took the
// customer's money, then resolves with an outcome. The BFF decides who may open one
// (`allowed_actions` on the payment); this file only checks the form and builds the request.
import type { ExceptionItem, Fix } from "./exceptions";

export const DISPUTE_KINDS = ["unauthorised", "goods_not_received", "other"] as const;
export const DISPUTE_CHANNELS = ["call_centre", "branch", "bank_app", "written"] as const;
export const DISPUTE_OUTCOMES = ["recalled", "refunded", "chargeback", "not_upheld", "withdrawn"] as const;

export interface Dispute {
  kind: string;
  channel: string;
  scheme_reference?: string;
  outcome?: string;
  closed_at?: string;
}

/** The card scheme's case number: never a card number, so no spaces (gateway-v1 DisputeOpen). */
export const SCHEME_REFERENCE = /^[A-Za-z0-9-]{1,40}$/;

export interface DisputeForm {
  kind: string;
  channel: string;
  scheme_reference: string;
}

/** The action's parameters, or null while the form is not complete; a case number only on a card payment. */
export function disputeParams(form: DisputeForm, card: boolean): Record<string, string> | null {
  if (!(DISPUTE_KINDS as readonly string[]).includes(form.kind)) return null;
  if (!(DISPUTE_CHANNELS as readonly string[]).includes(form.channel)) return null;
  const params: Record<string, string> = { kind: form.kind, channel: form.channel };
  const ref = form.scheme_reference.trim();
  if (card && ref) {
    if (!SCHEME_REFERENCE.test(ref)) return null;
    params.scheme_reference = ref;
  }
  return params;
}

/** Resolving an EX-08 needs an outcome; nothing else takes one. */
export const outcomeNeeded = (f: Fix, e: Pick<ExceptionItem, "type">) => f === "resolve" && e.type === "EX-08";
