// Integration status (BRD IN-01, ADR-0029): what each state means on screen and the order of
// the services. The BFF measures the gateway; the cell measures iBURAQ and the bank connector.
import type { I18n, Key } from "./i18n";

export interface IntegrationStatus {
  service: string;
  state: "OPERATIONAL" | "DEGRADED" | "DOWN" | "MAINTENANCE";
  state_reason?: string;
  since?: string;
  checked_at?: string;
  last_success_at?: string;
  latency_ms_p95?: number;
  error_rate: string;
  answers: number;
  unknown_count?: number;
  /** IN-08: the declared maintenance window this service is in, beside what was measured. */
  maintenance?: { id: string; ends_at: string };
}

export interface StatusPage {
  items: IntegrationStatus[];
  reported: boolean;
}

/** The order of the page: FacePal's own status notice (ADR-0056), then what the bank's staff depend on first. */
export const ORDER = ["facepal", "gateway", "iburaq", "connector"];

/** Services the BRD lists that nothing measures yet (ADR-0029): named, never given a state. */
export const NOT_MONITORED = ["iburaq_reconciliation", "buraq_rtgs", "idplus", "ffu_channel", "sdk"];

export const REFRESH_MS = 30_000;

const place = (service: string) => (ORDER.includes(service) ? ORDER.indexOf(service) : ORDER.length);

export const sorted = (items: IntegrationStatus[]) => [...items].sort((a, b) => place(a.service) - place(b.service) || a.service.localeCompare(b.service));

/** An icon for each state, so the state never rests on colour alone (AN-07). */
export const ICON: Record<IntegrationStatus["state"], string> = { OPERATIONAL: "✓", DEGRADED: "!", DOWN: "×", MAINTENANCE: "‖" };

/** Not operational, worst first: the health strip shows these. Nothing is raised inside a declared window (IN-08). */
export function troubled(items: IntegrationStatus[]): IntegrationStatus[] {
  const rank = { DOWN: 0, DEGRADED: 1, MAINTENANCE: 2, OPERATIONAL: 3 } as const;
  return sorted(items.filter((i) => i.state !== "OPERATIONAL" && !i.maintenance)).sort((a, b) => rank[a.state] - rank[b.state]);
}

/** "0.0125" to "1.25%" with integer arithmetic only: rates are decimal strings, never floats. */
export function percent(rate: string): string {
  const m = /^(0|1)\.(\d{4})$/.exec(rate);
  if (!m) return "";
  const basisPoints = Number(m[1]) * 10_000 + Number(m[2]);
  return `${Math.floor(basisPoints / 100)}.${String(basisPoints % 100).padStart(2, "0")}%`;
}

export const serviceName = (t: I18n["t"], service: string) => (ORDER.includes(service) || NOT_MONITORED.includes(service) ? t(`svc.${service}` as Key) : service);
export const stateName = (t: I18n["t"], s: IntegrationStatus) => t(`ist.${s.state}` as Key);
export const reasonText = (t: I18n["t"], s: IntegrationStatus) => (s.state_reason ? t(`isr.${s.state_reason}` as Key) : "");
