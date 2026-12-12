// Face checks (FC-01 to FC-06, ADR-0040): what the BFF sends, and how each result, step and
// attempt type reads. Scores and context only: there is no field for a face here (FC-05).
import type { I18n, Key } from "./i18n";

export type Result = "passed" | "step_up" | "failed" | "blocked";
export type Step = "capture" | "geometry" | "rppg" | "deepfake" | "match" | "signing";

export const RESULTS: Result[] = ["passed", "step_up", "failed", "blocked"];
export const STEPS: Step[] = ["capture", "geometry", "rppg", "deepfake", "match", "signing"];
export const FRAUD_TYPES = ["FF-01", "FF-02", "FF-03", "FF-04", "FF-05", "FF-06", "FF-07", "FF-08", "FF-09"] as const;
export const SCORES = ["match", "liveness", "deepfake"] as const;

export interface FaceCheck {
  id: string;
  created_at?: string;
  payment_id?: string;
  device_id?: string;
  result: Result;
  reason_code?: string;
  failed_step?: Step;
  fraud_type?: string;
  scores?: { match?: number; liveness?: number; rppg?: number; deepfake?: number };
  rppg_pulse?: boolean;
  camera_integrity?: "real" | "virtual" | "unknown";
  attestation?: "passed" | "failed" | "not_available";
  device?: { model?: string; os_version?: string; rooted?: boolean };
  model_version?: string;
  sdk_version?: string;
  durations_ms?: Partial<Record<Step, number>>;
  label?: "genuine" | "confirmed_fraud";
  labelled_at?: string;
  allowed_actions?: string[];
}

export interface FaceCheckPage {
  items: FaceCheck[];
  next_cursor?: string | null;
  fraud_queue?: boolean;
}

export interface Count {
  key: string;
  total: number;
  failed: number;
  fraud?: number;
}

export interface Stats {
  from?: string;
  to?: string;
  total: number;
  by_result: Partial<Record<Result, number>>;
  by_failed_step: Partial<Record<Step, number>>;
  by_fraud_type?: Record<string, number>;
  by_device_model: Count[];
  by_sdk_version: Count[];
}

/** Every result has an icon and words as well as a colour (AN-07). */
export const RESULT_ICON: Record<Result, string> = { passed: "✓", step_up: "?", failed: "×", blocked: "⛔" };

export const resultText = (t: I18n["t"], r: Result) => t(`fcr.${r}` as Key);
export const stepText = (t: I18n["t"], s: Step) => t(`fcs.${s}` as Key);
export const fraudText = (t: I18n["t"], code: string) => ((FRAUD_TYPES as readonly string[]).includes(code) ? t(`ff.${code}` as Key) : code);

/** A score to two places, as the BRD shows it (0.00 to 1.00); a score is not money. */
export const score = (n: number | undefined) => (n === undefined ? "" : n.toFixed(2));

/**
 * A share of a count as a percentage to one place, by integer arithmetic so the page and the
 * face recognition report agree (FC-04). Rounds half up; "0.0%" when there is nothing to count.
 */
export function rate(n: number, total: number): string {
  if (total <= 0) return "0.0%";
  const tenths = Math.floor((n * 1000 * 2 + total) / (total * 2));
  return `${Math.floor(tenths / 10)}.${tenths % 10}%`;
}

export type StepState = "passed" | "failed" | "not_judged";

/**
 * The step timeline (FC-02): each step in order with its time. A refused check fails at its
 * failing step; the steps after it were not judged. A check that passed passed every step.
 */
export function timeline(c: FaceCheck): { step: Step; ms?: number; state: StepState }[] {
  const failedAt = c.failed_step ? STEPS.indexOf(c.failed_step) : -1;
  return STEPS.map((step, i) => ({
    step,
    ms: c.durations_ms?.[step],
    state: failedAt < 0 || i < failedAt ? "passed" : i === failedAt ? "failed" : "not_judged",
  }));
}

/** The filters FC-01 names, as they travel in the URL and to the BFF. */
export const FILTERS = [
  "result",
  "fraud_type",
  "device_model",
  "sdk_version",
  "from",
  "to",
  "match_min",
  "match_max",
  "liveness_min",
  "liveness_max",
  "deepfake_min",
  "deepfake_max",
] as const;
export type Filter = (typeof FILTERS)[number];

/** A score bound is 0, 1 or a decimal between them; anything else is left out. */
export const validScore = (v: string) => /^(0(\.\d{1,3})?|1(\.0{1,3})?)$/.test(v);
