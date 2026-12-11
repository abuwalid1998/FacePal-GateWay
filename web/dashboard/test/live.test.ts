import { describe, expect, it } from "vitest";
import { BAND_FROM, Player, acknowledge, apply, counters, matches, needsAcknowledging, perSecond, shownState, stationOf, sweep, type LiveEvent, type LiveView } from "../src/live";

const ev = (n: number, type: string, payment: string, extra: Partial<LiveEvent> = {}): LiveEvent => ({
  id: `evt_${n}`,
  type,
  payment_id: payment,
  occurred_at: new Date(1_800_000_000_000 + n).toISOString(),
  amount: "87.50",
  currency: "ILS",
  merchant_id: "mer_001",
  ...extra,
});

const run = (events: LiveEvent[], now = 0): LiveView => events.reduce<LiveView>((v, e) => apply(v, e, now), new Map());

describe("live monitor", () => {
  it("LM-01 an event puts its payment at the BRD station, whatever the engine called it", () => {
    expect(stationOf(ev(1, "payment.submitted.to.bank", "p", { station: "bank" }))).toBe("bank");
    expect(stationOf(ev(1, "payment.declined", "p", { station: "risk" }))).toBe("gateway");
    expect(stationOf(ev(1, "payment.held", "p", { station: "risk" }))).toBe("gateway");
    expect(stationOf(ev(1, "iburaq.status.unknown", "p", { station: "iburaq" }))).toBe("iburaq");
    expect(stationOf(ev(1, "iburaq.accepted", "p", { station: "iburaq" }))).toBe("merchant");
    expect(stationOf(ev(1, "merchant.notified", "p"))).toBe("settled");
    expect(stationOf(ev(1, "face_check.started", "p"))).toBe("customer_phone");
  });

  it("AN-01 counters equal the number of payments at each station", () => {
    const v = run([ev(1, "payment.submitted.to.bank", "a"), ev(2, "payment.submitted.to.bank", "b"), ev(3, "bank.accepted", "a"), ev(4, "iburaq.status.unknown", "c", { status: "UNKNOWN" })]);
    expect(counters(v.values())).toEqual({ customer_phone: 0, gateway: 0, bank: 2, iburaq: 1, merchant: 0, settled: 0 });
  });

  it("LM-04 completed payments fade after 3 seconds; failed, blocked and unknown stay until acknowledged", () => {
    let v = run([
      ev(1, "iburaq.accepted", "done", { status: "CREDITED" }),
      ev(2, "payment.declined", "blocked", { status: "DECLINED", reason_code: "RISK_CRITICAL", station: "risk" }),
      ev(3, "payment.declined", "failed", { status: "DECLINED", reason_code: "AM04", station: "bank" }),
      ev(4, "iburaq.status.unknown", "unknown", { status: "UNKNOWN" }),
    ]);
    expect([...v.values()].map((p) => [p.id, p.state])).toEqual([
      ["done", "completed"],
      ["blocked", "blocked"],
      ["failed", "failed"],
      ["unknown", "unknown"],
    ]);
    v = sweep(v, 2999);
    expect(v.has("done")).toBe(true);
    v = sweep(v, 3000);
    expect(v.has("done")).toBe(false);
    v = sweep(v, 3_600_000);
    expect([...v.keys()]).toEqual(["blocked", "failed", "unknown"]);
    expect([...v.values()].every(needsAcknowledging)).toBe(true);
    v = acknowledge(v, "failed");
    expect([...v.keys()]).toEqual(["blocked", "unknown"]);
  });

  it("a late event never moves a finished payment back", () => {
    const v = run([ev(2, "payment.declined", "x", { status: "DECLINED", station: "bank" }), ev(1, "bank.accepted", "x")]);
    expect(v.get("x")?.state).toBe("failed");
  });

  it("AN-10 a payment longer at its station than the threshold shows as slow", () => {
    const v = run([ev(1, "payment.submitted.to.bank", "a")], 0);
    expect(shownState(v.get("a")!, 1000)).toBe("in_progress");
    expect(shownState(v.get("a")!, 1001)).toBe("slow");
    expect(shownState(v.get("a")!, 1001, { bank: 5000 })).toBe("in_progress");
  });

  it("LM-02 filters by state, merchant and amount, with decimal amounts", () => {
    const v = run([ev(1, "bank.accepted", "a", { amount: "100.00" }), ev(2, "bank.accepted", "b", { amount: "99.99", merchant_id: "mer_002" })]);
    const shown = (f: Parameters<typeof matches>[1]) => [...v.values()].filter((p) => matches(p, f, 0)).map((p) => p.id);
    expect(shown({ amountMin: "100.00" })).toEqual(["a"]);
    expect(shown({ amountMax: "99.99" })).toEqual(["b"]);
    expect(shown({ merchant: "mer_002" })).toEqual(["b"]);
    expect(shown({ state: "in_progress" })).toEqual(["a", "b"]);
    expect(shown({ state: "failed" })).toEqual([]);
  });

  it("LM-03 paused payments queue and play in order on resume, with their real spacing", () => {
    const p = new Player(0);
    p.push(ev(1, "x", "a"), 0);
    expect(p.due(0).map((e) => e.id)).toEqual(["evt_1"]); // live at 1x
    p.pause(100);
    p.push(ev(2, "x", "a"), 200);
    p.push(ev(3, "x", "b"), 700);
    expect(p.due(5000)).toEqual([]);
    expect(p.waiting).toBe(2);
    p.resume(5000); // the clock is at 100: events at 200 and 700 play 100 ms and 600 ms later
    expect(p.due(5099)).toEqual([]);
    expect(p.due(5100).map((e) => e.id)).toEqual(["evt_2"]);
    expect(p.due(5599)).toEqual([]);
    expect(p.due(5600).map((e) => e.id)).toEqual(["evt_3"]);
    p.push(ev(4, "x", "c"), 5700); // the backlog has played: live again
    expect(p.due(5700).map((e) => e.id)).toEqual(["evt_4"]);
  });

  it("LM-03 at 0.25x the same events take four times as long", () => {
    const p = new Player(0);
    p.setSpeed(0.25, 0);
    p.push(ev(1, "x", "a"), 100);
    expect(p.due(100)).toEqual([]);
    expect(p.due(399)).toEqual([]);
    expect(p.due(400).map((e) => e.id)).toEqual(["evt_1"]);
  });

  it("LM-03 the monitor's clock stops while paused, so nothing fades or turns slow", () => {
    const p = new Player(1000);
    p.pause(1000);
    expect(p.clock(60_000)).toBe(1000);
    p.resume(60_000);
    p.setSpeed(0.5, 60_000);
    expect(p.clock(62_000)).toBe(2000);
  });

  it("LM-05 payments per second over the last ten seconds", () => {
    expect(perSecond([0, 1000, 9000, 20_000], 20_000)).toBe(0.1);
    expect(perSecond([15_000, 16_000, 17_000, 20_000], 20_000)).toBe(0.4);
  });

  it("AN-06 the band threshold is 200 payments", () => {
    expect(BAND_FROM).toBe(200);
  });
});
