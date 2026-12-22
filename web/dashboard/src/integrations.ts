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
  /** IN-07: when the first certificate of the connection expires (the connector only). */
  certificate_expires_at?: string;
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

/** IN-09, ADR-0059: what the bank's app is signed (gateway-v1 SdkSettings as the BFF keeps it). Thresholds are decimal strings. */
export interface SdkRollout {
  min_version: string;
  rollout_percent: number;
  cohorts?: string[];
  kill_switch?: boolean;
  fallback?: "bank-confirmation" | "none";
  face_check?: Partial<Record<(typeof THRESHOLDS)[number], string>>;
  /** ADR-0060: approved dashboard changes so far; 0 while FacePal's tenant file alone sets the rollout. */
  version?: number;
  changed_at?: string;
  allowed_actions?: string[];
}

/** One version of the rollout (IN-05, ADR-0061); version 0 is FacePal's starting values and names nobody. */
export interface SdkRolloutVersion {
  version: number;
  rollout_percent: number;
  cohorts: string[];
  kill_switch: boolean;
  changed_at?: string;
  changed_by?: string;
  approved_by?: string;
}

/** IN-09, ADR-0062: how many phones hold each rollout version and SDK version (counts only, no phone named). */
export interface SdkDeviceSummary {
  as_of: string;
  days: number;
  devices: number;
  by_settings_version: { version: number; devices: number }[];
  not_reported: number;
  by_sdk_version: { sdk_version: string; devices: number }[];
}

/** n of total as a percentage with one decimal, rounded half up, in whole-number arithmetic. */
export function shareOf(n: number, total: number): string {
  if (!Number.isSafeInteger(n) || !Number.isSafeInteger(total) || total <= 0 || n < 0) return "—";
  const tenths = Math.floor((n * 2000 + total) / (2 * total));
  return `${Math.floor(tenths / 10)}.${tenths % 10}%`;
}

const SEMVER = /^(\d+)\.(\d+)\.(\d+)$/;

/** Whether SDK version a is below b, part by part (1.10.0 is above 1.4.0); false when either is not x.y.z. */
export function olderThan(a: string, b: string): boolean {
  const x = SEMVER.exec(a);
  const y = SEMVER.exec(b);
  if (!x || !y) return false;
  for (let i = 1; i <= 3; i++) {
    const d = Number(x[i]) - Number(y[i]);
    if (d !== 0) return d < 0;
  }
  return false;
}

const COHORT = /^[a-z][a-z0-9_]{1,19}$/;

/** Groups typed as "staff, branch_a": the names, or null when one is not a name, repeats, or there are more than 8. */
export function parseCohorts(text: string): string[] | null {
  const names = text
    .split(",")
    .map((n) => n.trim())
    .filter(Boolean);
  if (names.length > 8 || new Set(names).size !== names.length || !names.every((n) => COHORT.test(n))) return null;
  return names;
}

/** A share typed in the form: a whole number from 0 to 100, or null. */
export function parseShare(text: string): number | null {
  if (!/^(0|[1-9][0-9]?|100)$/.test(text.trim())) return null;
  return Number(text.trim());
}

/** The face-check thresholds in the order the page lists them. */
export const THRESHOLDS = ["min_match", "min_liveness", "min_rppg", "max_deepfake"] as const;

/** Cohorts the page has words for; any other name the bank's app uses is shown as it is. */
const KNOWN_COHORTS = ["staff"];
export const cohortName = (t: I18n["t"], c: string) => (KNOWN_COHORTS.includes(c) ? t(`sdk.cohort.${c}` as Key) : c);
