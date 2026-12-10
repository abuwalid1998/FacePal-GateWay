// The rules checkout.js applies before it shows anything (ADR-0021). Pure functions, unit-tested.

export type Environment = "production" | "sandbox";

export const LINK_HOSTS: Record<Environment, string> = {
  production: "pay.facepal.example",
  sandbox: "pay.sandbox.facepal.example",
};

const AMOUNT = /^(0|[1-9][0-9]{0,11})\.[0-9]{2}$/;
const CURRENCY = /^[A-Z]{3}$/;
const REQUEST_ID = /^rq_[0-9A-HJKMNP-TV-Z]{26}$/;
const JWS = /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/;

/** merchant-v1 PaymentRequest, as the merchant's server passes it on. */
export interface PaymentRequest {
  id: string;
  payment_id: string;
  amount: string;
  currency: string;
  link_url: string;
  qr_payload: string;
  expires_at: string;
}

/** merchant-v1 PaymentResult. */
export interface PaymentResult {
  request_id: string;
  payment_id: string;
  status: string;
  pos_result: string;
}

export function validMoney(amount: string, currency: string): boolean {
  return AMOUNT.test(amount) && CURRENCY.test(currency);
}

/** The signed link for this request on this environment's link host, and nothing else. */
export function linkOk(link: string, requestId: string, env: Environment): boolean {
  let u: URL;
  try {
    u = new URL(link);
  } catch {
    return false;
  }
  if (u.protocol !== "https:" || u.hostname !== LINK_HOSTS[env] || u.port !== "" || u.username !== "" || u.password !== "" || u.hash !== "") {
    return false;
  }
  if (u.pathname !== `/r/${requestId}`) return false;
  const q = u.search.slice(1);
  return q.startsWith("sig=") && !q.includes("&") && JWS.test(q.slice(4));
}

/**
 * Null when the request may be shown, else why not. The amount must be the one on the button,
 * and until the PMA "Quick" specification is confirmed the QR text must be the signed link.
 */
export function checkRequest(r: unknown, amount: string, currency: string, env: Environment): string | null {
  if (typeof r !== "object" || r === null) return "ANSWER_INVALID";
  const q = r as Partial<PaymentRequest>;
  if (typeof q.id !== "string" || !REQUEST_ID.test(q.id)) return "ANSWER_INVALID";
  if (q.amount !== amount || q.currency !== currency) return "AMOUNT_MISMATCH";
  if (typeof q.link_url !== "string" || !linkOk(q.link_url, q.id, env)) return "LINK_REFUSED";
  if (q.qr_payload !== q.link_url) return "QR_REFUSED";
  if (typeof q.expires_at !== "string" || Number.isNaN(Date.parse(q.expires_at))) return "ANSWER_INVALID";
  return null;
}

export type Outcome = "APPROVED" | "DECLINED" | "USE_ANOTHER_METHOD" | "CANCELLED" | "EXPIRED";

/** The pos_result values that end the wait; WAITING and PENDING keep it going. */
export function outcomeOf(posResult: string): Outcome | null {
  switch (posResult) {
    case "APPROVED":
    case "DECLINED":
    case "USE_ANOTHER_METHOD":
    case "CANCELLED":
    case "EXPIRED":
      return posResult;
    case "WAITING":
    case "PENDING":
      return null;
    default:
      return "USE_ANOTHER_METHOD";
  }
}

export interface DeviceHints {
  userAgent: string;
  userAgentData?: { mobile?: boolean };
  maxTouchPoints?: number;
}

/** Phones get the hand-off to the bank app; computers get the QR. iPadOS says "Macintosh" but has touch. */
export function isPhone(d: DeviceHints): boolean {
  if (typeof d.userAgentData?.mobile === "boolean" && d.userAgentData.mobile) return true;
  if (/Android|iPhone|iPod|Mobile/i.test(d.userAgent)) return true;
  return /iPad|Macintosh/.test(d.userAgent) && (d.maxTouchPoints ?? 0) > 1;
}

/** One key per button press, reused on every retry of that press. */
export function newKey(): string {
  const b = new Uint8Array(16);
  crypto.getRandomValues(b);
  return "fp-" + Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
}
