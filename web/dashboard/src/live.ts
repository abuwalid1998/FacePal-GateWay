// The live monitor's model (BRD LM-01 to LM-05, AN-01, AN-06): pure functions over the events
// the BFF relays from gateway-v1 streamEvents. No DOM, no timers: callers pass the time.
import { DEFAULT_THRESHOLDS, STATIONS, type JourneyState, type Station } from "./journey";

export interface LiveEvent {
  id: string;
  type: string;
  payment_id?: string;
  station?: string;
  status?: string;
  amount?: string;
  currency?: string;
  merchant_id?: string;
  reason_code?: string;
  occurred_at: string;
}

export interface LivePayment {
  id: string;
  station: Station;
  /** The state the last event gave; "slow" is worked out when drawing (see [shownState]). */
  state: JourneyState;
  status?: string;
  amount?: string;
  currency?: string;
  merchantId?: string;
  reasonCode?: string;
  firstSeen: number;
  enteredStation: number;
  /** When a completed payment finished; it fades 3 seconds later. */
  doneAt?: number;
}

export type LiveView = ReadonlyMap<string, LivePayment>;

export const FADE_MS = 3000;
export const BAND_FROM = 200;

const BY_TYPE: [RegExp, Station][] = [
  [/^face\.check\./, "customer_phone"],
  [/^step\.up\./, "customer_phone"],
  [/^(approval\.signed|risk\.|payment\.held|payment\.hold\.decided)/, "gateway"],
  [/^(payment\.submitted\.to\.bank|payment\.resubmitted|bank\.)/, "bank"],
  [/^iburaq\.accepted/, "merchant"],
  [/^iburaq\./, "iburaq"],
  [/^(merchant\.|payment\.final|payment\.refunded)/, "settled"],
];

/** The BRD station an event puts its payment at. Types arrive as `payment.submitted.to.bank`. */
export function stationOf(e: LiveEvent): Station {
  const type = e.type.toLowerCase().replace(/_/g, ".");
  for (const [re, s] of BY_TYPE) if (re.test(type)) return s;
  if (e.station === "risk") return "gateway";
  return (STATIONS as readonly string[]).includes(e.station ?? "") ? (e.station as Station) : "gateway";
}

const BLOCKING = /^(RISK_|DEVICE_BLOCKED|LIMIT_EXCEEDED|STEP_UP_REQUIRED)/;

export function stateOf(e: LiveEvent, station: Station): JourneyState {
  const type = e.type.toLowerCase().replace(/_/g, ".");
  if (type.startsWith("step.up")) return "step_up";
  if (type === "iburaq.status.unknown" || e.status === "UNKNOWN") return "unknown";
  switch (e.status) {
    case "CREDITED":
    case "FINAL":
    case "REFUNDED":
      return "completed";
    case "DECLINED":
      return station === "gateway" || BLOCKING.test(e.reason_code ?? "") ? "blocked" : "failed";
    case "REJECTED":
    case "EXPIRED":
    case "CANCELLED":
      return "failed";
    case "HELD":
      return "held";
  }
  if (type === "iburaq.accepted" || type.startsWith("merchant.")) return "completed";
  return "in_progress";
}

/** LM-01: an event moves its payment; a payment seen for the first time appears. */
export function apply(view: LiveView, e: LiveEvent, now: number): LiveView {
  if (!e.payment_id) return view;
  const before = view.get(e.payment_id);
  const station = stationOf(e);
  const state = stateOf(e, station);
  // A late event never moves a finished payment back.
  if (before && (before.state === "completed" || before.state === "blocked" || before.state === "failed") && state === "in_progress") return view;
  const next = new Map(view);
  next.set(e.payment_id, {
    id: e.payment_id,
    station,
    state,
    status: e.status ?? before?.status,
    amount: e.amount ?? before?.amount,
    currency: e.currency ?? before?.currency,
    merchantId: e.merchant_id ?? before?.merchantId,
    reasonCode: e.reason_code ?? before?.reasonCode,
    firstSeen: before?.firstSeen ?? now,
    enteredStation: before && before.station === station ? before.enteredStation : now,
    doneAt: state === "completed" ? (before?.doneAt ?? now) : undefined,
  });
  return next;
}

/** Completed payments fade after 3 seconds; failed, blocked and unknown ones stay (LM-04). */
export function sweep(view: LiveView, now: number): LiveView {
  let changed = false;
  const next = new Map(view);
  for (const [id, p] of view) {
    if (p.doneAt !== undefined && now - p.doneAt >= FADE_MS) {
      next.delete(id);
      changed = true;
    }
  }
  return changed ? next : view;
}

/** LM-04: only a person's Acknowledge takes a failed, blocked or unknown payment off the screen. */
export function acknowledge(view: LiveView, id: string): LiveView {
  if (!view.has(id)) return view;
  const next = new Map(view);
  next.delete(id);
  return next;
}

export const needsAcknowledging = (p: LivePayment) => p.state === "failed" || p.state === "blocked" || p.state === "unknown";

/** AN-10: in progress, but longer at its station than the bank's threshold. */
export function shownState(p: LivePayment, now: number, thresholds = DEFAULT_THRESHOLDS): JourneyState {
  if (p.state !== "in_progress") return p.state;
  const limit = thresholds[p.station];
  return limit !== undefined && now - p.enteredStation > limit ? "slow" : "in_progress";
}

export interface LiveFilter {
  state?: JourneyState;
  merchant?: string;
  amountMin?: string;
  amountMax?: string;
}

const cents = (a: string) => {
  const m = /^(\d+)\.(\d{2})$/.exec(a);
  return m ? BigInt(m[1]!) * 100n + BigInt(m[2]!) : null;
};

/** LM-02: filters apply in the page, without asking the server again. */
export function matches(p: LivePayment, f: LiveFilter, now: number): boolean {
  if (f.state && shownState(p, now) !== f.state) return false;
  if (f.merchant && p.merchantId !== f.merchant) return false;
  const amount = p.amount ? cents(p.amount) : null;
  const min = f.amountMin ? cents(f.amountMin) : null;
  const max = f.amountMax ? cents(f.amountMax) : null;
  if (min !== null && (amount === null || amount < min)) return false;
  if (max !== null && (amount === null || amount > max)) return false;
  return true;
}

/** AN-01: the counter at each station equals the payments shown there. */
export function counters(payments: Iterable<LivePayment>): Record<Station, number> {
  const c = Object.fromEntries(STATIONS.map((s) => [s, 0])) as Record<Station, number>;
  for (const p of payments) c[p.station]++;
  return c;
}

/**
 * LM-03: pause, resume and slow motion. Events wait in a queue and come out when a virtual
 * clock reaches the time they arrived; the clock stops while paused and runs at the chosen
 * speed, so paused payments play in order, with their real spacing, after resume.
 */
export class Player {
  private queue: { e: LiveEvent; at: number }[] = [];
  private virtual: number;
  private last: number;
  private playing = true;
  speed = 1;

  constructor(now: number) {
    this.virtual = now;
    this.last = now;
  }

  private advance(now: number) {
    if (this.playing) this.virtual += (now - this.last) * this.speed;
    this.last = now;
  }

  push(e: LiveEvent, now: number) {
    this.advance(now);
    this.queue.push({ e, at: now });
  }

  pause(now: number) {
    this.advance(now);
    this.playing = false;
  }

  resume(now: number) {
    this.advance(now);
    this.playing = true;
  }

  setSpeed(speed: number, now: number) {
    this.advance(now);
    this.speed = speed;
  }

  /**
   * The monitor's own time: it stops while paused and runs at the chosen speed, so fades
   * (LM-04) and slowness (AN-10) are judged in the same time the payments are played in.
   */
  clock(now: number): number {
    this.advance(now);
    return this.virtual;
  }

  /** LM-01 reset: the stream started again from scratch; drop what was waiting. */
  clear() {
    this.queue = [];
  }

  get paused() {
    return !this.playing;
  }

  get waiting() {
    return this.queue.length;
  }

  /**
   * The events whose time has come, in arrival order; none while paused. Once the backlog has
   * played at 1x, the clock catches up with real time, so the monitor is live again; in slow
   * motion the lag is the point and stays.
   */
  due(now: number): LiveEvent[] {
    this.advance(now);
    if (!this.playing) return [];
    let n = 0;
    while (n < this.queue.length && this.queue[n]!.at <= this.virtual) n++;
    const out = this.queue.splice(0, n).map((q) => q.e);
    if (this.queue.length === 0 && this.speed === 1) this.virtual = Math.max(this.virtual, now);
    return out;
  }
}

/** LM-05: payments per second over the last ten seconds. */
export function perSecond(firstSeen: number[], now: number): number {
  return firstSeen.filter((t) => now - t <= 10_000).length / 10;
}
