// The transaction journey (BRD "Transaction journey animation", ADR-0027): pure functions the
// live monitor and the replay share. Times are milliseconds; nothing here touches the DOM.

export const STATIONS = ["customer_phone", "gateway", "bank", "iburaq", "merchant", "settled"] as const;
export type Station = (typeof STATIONS)[number];

export interface JourneyEvent {
  id: string;
  type: string;
  occurred_at: string;
  station: Station;
  duration_ms?: number;
  status?: string;
}

/** How a payment looks (BRD "States and how they look"); each has a colour, an icon and words (AN-07). */
export type JourneyState = "in_progress" | "completed" | "slow" | "step_up" | "held" | "unknown" | "blocked" | "failed";

/** AN-10 defaults; a bank may set its own. Milliseconds per station. */
export const DEFAULT_THRESHOLDS: Partial<Record<Station, number>> = {
  customer_phone: 2000,
  gateway: 300,
  bank: 1000,
  iburaq: 5000,
  merchant: 3000,
};

export interface Point {
  /** Milliseconds from the journey's first event. */
  t: number;
  station: Station;
  type: string;
  status?: string;
}

export interface Timeline {
  start: number;
  total: number;
  points: Point[];
}

export function timeline(events: JourneyEvent[]): Timeline {
  const sorted = [...events].sort((a, b) => Date.parse(a.occurred_at) - Date.parse(b.occurred_at));
  const start = sorted.length ? Date.parse(sorted[0]!.occurred_at) : 0;
  const points = sorted.map((e) => ({ t: Date.parse(e.occurred_at) - start, station: e.station, type: e.type, status: e.status }));
  return { start, total: points.length ? points[points.length - 1]!.t : 0, points };
}

export interface StationTime {
  station: Station;
  /** Time spent there, or null when the payment never reached it (or it was not recorded). */
  ms: number | null;
  slow: boolean;
}

/**
 * AN-03: each station's time is the difference between the first event at that station and the
 * first event at the next station reached. The last station reached runs to the last event.
 */
export function stationTimes(events: JourneyEvent[], thresholds = DEFAULT_THRESHOLDS): StationTime[] {
  const { points } = timeline(events);
  const firstAt = new Map<Station, number>();
  for (const p of points) if (!firstAt.has(p.station)) firstAt.set(p.station, p.t);
  const reached = STATIONS.filter((s) => firstAt.has(s));
  const last = points.length ? points[points.length - 1]!.t : 0;
  return STATIONS.map((station) => {
    const i = reached.indexOf(station);
    if (i < 0) return { station, ms: null, slow: false };
    const next = reached[i + 1];
    const ms = (next === undefined ? last : firstAt.get(next)!) - firstAt.get(station)!;
    const limit = thresholds[station];
    return { station, ms, slow: limit !== undefined && ms > limit };
  });
}

const BLOCKING_REASONS = /^(RISK_|DEVICE_BLOCKED|LIMIT_EXCEEDED|STEP_UP_REQUIRED)/;

/** The payment's state for the dot's colour, icon and label. */
export function journeyState(events: JourneyEvent[], reasonCode?: string, thresholds = DEFAULT_THRESHOLDS): JourneyState {
  const { points } = timeline(events);
  const last = points[points.length - 1];
  if (!last) return "in_progress";
  switch (last.status) {
    case "CREDITED":
    case "FINAL":
    case "REFUNDED":
      return "completed";
    case "DECLINED":
      return last.station === "gateway" || (reasonCode !== undefined && BLOCKING_REASONS.test(reasonCode)) ? "blocked" : "failed";
    case "REJECTED":
    case "EXPIRED":
    case "CANCELLED":
      return "failed";
    case "UNKNOWN":
      return "unknown";
    case "HELD":
      return "held";
  }
  if (last.type === "step_up.requested") return "step_up";
  return stationTimes(events, thresholds).some((s) => s.slow) ? "slow" : "in_progress";
}

/**
 * AN-02: where the dot is at time [t] (ms from the start), as a fractional station index. Between
 * two events the dot travels from the first event's station to the second's, so a replay at 1x
 * lasts exactly as long as the payment did.
 */
export function positionAt(tl: Timeline, t: number): number {
  const ps = tl.points;
  if (!ps.length) return 0;
  const idx = (p: Point) => STATIONS.indexOf(p.station);
  // The last event at or before t: events at the same moment all count as passed.
  let i = -1;
  while (i + 1 < ps.length && ps[i + 1]!.t <= t) i++;
  if (i < 0) return idx(ps[0]!);
  const a = ps[i]!;
  const b = ps[i + 1];
  if (!b) return idx(a);
  return idx(a) + ((idx(b) - idx(a)) * (t - a.t)) / (b.t - a.t);
}

/** AN-04: stepping lands exactly on an event time. */
export function stepForward(tl: Timeline, t: number): number {
  return tl.points.find((p) => p.t > t)?.t ?? tl.total;
}

export function stepBack(tl: Timeline, t: number): number {
  const earlier = tl.points.filter((p) => p.t < t);
  return earlier.length ? earlier[earlier.length - 1]!.t : 0;
}

export const SPEEDS = [0.25, 0.5, 1, 2, 4] as const;

/** AN-09: the animation shows a masked payment ID, never the whole one. */
export function maskId(id: string): string {
  const prefix = id.includes("_") ? id.slice(0, id.indexOf("_") + 1) : "";
  return id.length <= prefix.length + 4 ? id : `${prefix}…${id.slice(-4)}`;
}
