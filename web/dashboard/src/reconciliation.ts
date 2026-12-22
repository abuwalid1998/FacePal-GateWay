// Reconciliation runs and breaks (ADR-0034, ADR-0037): what the BFF sends, and how each status
// and kind reads. Every status has an icon and words as well as a colour (AN-07).
import type { I18n, Key } from "./i18n";

export type RunStatus = "RUNNING" | "MATCHED" | "BREAKS" | "FAILED";

export interface Run {
  id: string;
  business_date: string;
  /** Account payments against iBURAQ, or card payments against the acquirers (ADR-0078). */
  rail?: "bank" | "card";
  status: RunStatus;
  matched?: number;
  breaks?: number;
}

export type BreakKind = "missing_in_iburaq" | "missing_in_facepal" | "missing_in_bank" | "missing_in_acquirer" | "amount_differs";

export interface Break {
  id: string;
  run_id: string;
  payment_id?: string;
  end_to_end_id?: string;
  kind: BreakKind;
  exception_id?: string;
}

export const RUN_ICON: Record<RunStatus, string> = { RUNNING: "…", MATCHED: "✓", BREAKS: "!", FAILED: "×" };

export const runStatus = (t: I18n["t"], s: RunStatus) => t(`rcs.${s}` as Key);
export const railName = (t: I18n["t"], r: Run) => t(r.rail === "card" ? "rc.card" : "rc.bank");
export const breakKind = (t: I18n["t"], k: BreakKind) => t(`rck.${k}` as Key);

/** The run to show: the one in the URL, else the newest with breaks, else the newest. */
export function pick(runs: Run[], wanted?: string): Run | undefined {
  return runs.find((r) => r.id === wanted) ?? runs.find((r) => r.status === "BREAKS") ?? runs[0];
}
