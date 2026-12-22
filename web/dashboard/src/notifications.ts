// The Notification centre (NT-01 to NT-03, ADR-0046): the BFF makes the notifications; the browser
// lists them, asks for the count every few seconds and acknowledges one with an Idempotency-Key.
import type { Key } from "./i18n";

export type Severity = "CRITICAL" | "HIGH" | "NORMAL";
export type NotificationState = "OPEN" | "ACKNOWLEDGED" | "RESOLVED";

export interface Notification {
  id: string;
  code: string;
  severity: Severity;
  /** "you", or the role family it was sent to. */
  for: string;
  object_id: string;
  link?: string;
  state: NotificationState;
  step: number;
  created_at: string;
  ack_due_at?: string;
  acknowledged_at?: string;
  acknowledged_by?: string;
}

export interface NotificationsPage {
  items: Notification[];
  next_cursor?: string | null;
  open: number;
}

export interface Summary {
  open: number;
  critical: number;
  latest?: string | null;
}

/** NT-01: the BFF reads its own records every second and the cell every 2; asking every 3 keeps the whole within 5 seconds. */
export const POLL_MS = 3000;

export const CODES = [
  "action.pending",
  "action.returned",
  "action.rejected",
  "action.expired",
  "action.done",
  "action.failed",
  "report.ready",
  "report.scheduled",
  "report.schedule_failed",
  "report.schedule_stopped",
  "report.not_delivered",
  "fraud_alert.new",
  "fraud_alert.escalated",
  "exception.raised",
  "exception.escalated",
  "hold.raised",
  "hold.escalated",
  "certificate.days_30",
  "certificate.days_14",
  "certificate.days_7",
  "certificate.escalated",
  "reference.days_30",
  "reference.days_14",
  "reference.days_7",
  "reference.escalated",
  "integration.down",
  "integration.escalated",
] as const;

/** The words for a code; an unknown code still says what it is about. */
export function codeKey(code: string): Key {
  return ((CODES as readonly string[]).includes(code) ? `nt.code.${code}` : "nt.code.other") as Key;
}

export const SEVERITY_ICON: Record<Severity, string> = { CRITICAL: "‼", HIGH: "!", NORMAL: "•" };

/** Only links inside the dashboard are followed. */
export const safeLink = (link?: string) => (link && link.startsWith("/") && !link.startsWith("//") ? link : undefined);

// NT-02 routes to the bank's email, SMS and chat (ADR-0046).
export const RECIPIENTS = [
  "ADM",
  "VWR",
  "OPS",
  "SUP",
  "FRA",
  "FRM",
  "CMP",
  "CSA",
  "ENG",
  "AUD",
  "EXE",
  "HEAD_OF_RISK",
  "IBURAQ_OPERATIONS",
  "FINANCE",
  "CIO",
  "ENG_ON_CALL",
  "ENG_LEAD",
] as const;
export const SEVERITIES: Severity[] = ["NORMAL", "HIGH", "CRITICAL"];
export const CHANNELS = ["EMAIL", "SMS", "CHAT"] as const;
export type Channel = (typeof CHANNELS)[number];

export interface Route {
  recipient: string;
  min_severity: Severity;
  channels: Channel[];
  reference: string;
  language: "en" | "ar";
  /** Quiet hours in the bank's time zone, HH:MM: outside critical, messages wait for the end (ADR-0070). */
  quiet_from?: string;
  quiet_to?: string;
}

const HOURS = /^([01][0-9]|2[0-3]):[0-5][0-9]$/;

/** No quiet hours, or both ends and not the same. */
export const validQuiet = (r: Route) => (!r.quiet_from && !r.quiet_to) || (HOURS.test(r.quiet_from ?? "") && HOURS.test(r.quiet_to ?? "") && r.quiet_from !== r.quiet_to);

export interface RoutesVersion {
  version: number;
  routes: Route[];
  action_id: string;
  created_at: string;
}

export interface RoutesPage {
  current?: RoutesVersion | null;
  history: RoutesVersion[];
  recipients: string[];
  allowed_actions: string[];
}

const REFERENCE = /^[A-Za-z0-9._-]{1,64}$/;

/** A list or rota name the bank's relay knows; never an address or a number, as the BFF checks. */
export const validReference = (r: string) => REFERENCE.test(r) && !/^[0-9]+$/.test(r);

/** The whole table to propose, or null while a route is incomplete, repeated, or there are none. */
export function routesParams(routes: Route[]): { routes: Route[] } | null {
  if (routes.length === 0 || routes.length > 50) return null;
  if (routes.some((r) => r.channels.length === 0 || !validReference(r.reference) || !validQuiet(r))) return null;
  const keys = routes.map((r) => JSON.stringify([r.recipient, r.min_severity, [...r.channels].sort(), r.reference, r.language, r.quiet_from, r.quiet_to]));
  if (new Set(keys).size !== keys.length) return null;
  return {
    routes: routes.map(({ quiet_from, quiet_to, ...r }) => ({
      ...r,
      channels: CHANNELS.filter((c) => r.channels.includes(c)),
      ...(quiet_from && quiet_to ? { quiet_from, quiet_to } : {}),
    })),
  };
}
