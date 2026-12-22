// The browser talks only to the BFF (ADR-0026): same origin, the session cookie, and the CSRF
// token on writes. A 401 means the session ended; the shell offers sign-in again.

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
  ) {
    super(code);
  }
}

export interface Me {
  user_id: string;
  display_name?: string;
  roles: string[];
  modules: string[];
  csrf_token: string;
  expires_at: string;
  /** The bank's own zone (AD-07). */
  time_zone?: string;
}

export type Query = Record<string, string | undefined>;

export function withQuery(path: string, query: Query = {}): string {
  const qs = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) if (v !== undefined && v !== "") qs.set(k, v);
  const s = qs.toString();
  return s ? `${path}?${s}` : path;
}

export async function getJson<T>(path: string, query?: Query, signal?: AbortSignal): Promise<T> {
  const r = await fetch(withQuery(path, query), { credentials: "same-origin", headers: { Accept: "application/json" }, signal });
  if (!r.ok) {
    const body = (await r.json().catch(() => ({}))) as { code?: string };
    throw new ApiError(r.status, body.code ?? `HTTP_${r.status}`);
  }
  return (await r.json()) as T;
}

/** A file the BFF makes: saved under its own name, or its refusal as an ApiError. */
export async function saveFile(path: string, query?: Query): Promise<void> {
  const r = await fetch(withQuery(path, query), { credentials: "same-origin" });
  if (!r.ok) {
    const body = (await r.json().catch(() => ({}))) as { code?: string };
    throw new ApiError(r.status, body.code ?? `HTTP_${r.status}`);
  }
  const url = URL.createObjectURL(await r.blob());
  const a = document.createElement("a");
  a.href = url;
  a.download = /filename="([^"]+)"/.exec(r.headers.get("Content-Disposition") ?? "")?.[1] ?? "export";
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

export interface PaymentSummary {
  id: string;
  end_to_end_id?: string;
  status: string;
  amount: string;
  currency: string;
  merchant_id?: string;
  customer_fpid?: string;
  masked_account?: string;
  channel?: string;
  created_at: string;
}

export interface PaymentDetail extends PaymentSummary {
  funding_source_type?: string;
  terminal_id?: string;
  reason_code?: string;
  station?: string;
  risk_band?: string;
  updated_at?: string;
  /** Last moment a recall may be asked for (RS-06, ADR-0047); absent once it has passed or never possible. */
  recall_until?: string;
  /** Last moment a technical reject may be retried (EX-02, ADR-0047). */
  retry_until?: string;
  recalls?: PaymentRecall[];
  refunds?: PaymentRefund[];
  masked: boolean;
  /** What this user may start on the payment: `open_dispute` (EX-08, ADR-0063). */
  allowed_actions?: string[];
}

export interface PaymentRecall {
  id: string;
  payment_id?: string;
  status: "REQUESTED" | "ACCEPTED" | "REJECTED" | "EXPIRED";
  reason_code?: string;
  answer_code?: string;
  requested_at?: string;
  answered_at?: string;
}

export interface PaymentRefund {
  id: string;
  payment_id?: string;
  status: "PENDING" | "COMPLETED" | "FAILED";
  amount: string;
  currency: string;
}

export interface Page<T> {
  items: T[];
  next_cursor?: string | null;
  masked?: boolean;
  /** On the payments list: whether this user may take it away as a file (TX-08). */
  may_export?: boolean;
}

export interface Stats {
  period: string;
  totals?: { count?: number; approved?: number; declined?: number; value?: string; currency?: string };
  series: { bucket: string; count: number; value: string }[];
}

/** A write: same origin, the session's CSRF token and, where the BFF wants one, an Idempotency-Key. */
export async function postJson<T>(path: string, csrf: string, body: unknown, idempotencyKey?: string): Promise<T> {
  const headers: Record<string, string> = { Accept: "application/json", "Content-Type": "application/json", "X-CSRF-Token": csrf };
  if (idempotencyKey) headers["Idempotency-Key"] = idempotencyKey;
  const r = await fetch(path, { method: "POST", credentials: "same-origin", headers, body: JSON.stringify(body) });
  if (!r.ok) {
    const b = (await r.json().catch(() => ({}))) as { code?: string };
    throw new ApiError(r.status, b.code ?? `HTTP_${r.status}`);
  }
  return (r.status === 204 ? undefined : await r.json()) as T;
}

/** A new key per proposal; a retry of the same proposal reuses it so the BFF answers once. */
export const newKey = () => crypto.randomUUID();
