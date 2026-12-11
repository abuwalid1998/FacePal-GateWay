import { describe, expect, it } from "vitest";
import { journeyState, maskId, positionAt, stationTimes, stepBack, stepForward, timeline, type JourneyEvent } from "../src/journey";

// The engine's journey for a 4.2-second payment (ADR-0027 mapping).
const at = (ms: number) => new Date(Date.parse("2027-01-13T08:00:00Z") + ms).toISOString();
const credited: JourneyEvent[] = [
  { id: "1", type: "approval.signed", occurred_at: at(0), station: "gateway", status: "CREATED" },
  { id: "2", type: "risk.scored", occurred_at: at(0), station: "gateway", status: "AUTHORISED" },
  { id: "3", type: "payment.submitted_to_bank", occurred_at: at(800), station: "bank", status: "SUBMITTED" },
  { id: "4", type: "bank.accepted", occurred_at: at(800), station: "bank", status: "SENT" },
  { id: "5", type: "iburaq.sent", occurred_at: at(800), station: "iburaq", status: "SENT" },
  { id: "6", type: "iburaq.accepted", occurred_at: at(4200), station: "merchant", status: "CREDITED" },
  { id: "7", type: "merchant.credited", occurred_at: at(4200), station: "settled", status: "CREDITED" },
];

describe("journey", () => {
  it("AN-02 replay of a 4.2-second payment lasts 4.2 seconds at 1x", () => {
    const tl = timeline(credited);
    expect(tl.total).toBe(4200);
    expect(positionAt(tl, 0)).toBe(1); // at the gateway
    expect(positionAt(tl, 400)).toBeCloseTo(1.5); // halfway to the bank
    expect(positionAt(tl, 4200)).toBe(5); // settled
    expect(positionAt(tl, 9999)).toBe(5);
  });

  it("AN-03 badge values equal event time differences", () => {
    const times = stationTimes(credited);
    expect(times.map((s) => [s.station, s.ms])).toEqual([
      ["customer_phone", null],
      ["gateway", 800],
      ["bank", 0],
      ["iburaq", 3400],
      ["merchant", 0],
      ["settled", 0],
    ]);
    expect(times.reduce((a, s) => a + (s.ms ?? 0), 0)).toBe(4200);
  });

  it("AN-04 stepping lands exactly on each event", () => {
    const tl = timeline(credited);
    expect(stepForward(tl, 0)).toBe(800);
    expect(stepForward(tl, 800)).toBe(4200);
    expect(stepForward(tl, 4200)).toBe(4200);
    expect(stepBack(tl, 4200)).toBe(800);
    expect(stepBack(tl, 800)).toBe(0);
    expect(stepBack(tl, 100)).toBe(0);
  });

  it("AN-10 a station over its threshold is slow, and the bank may set its own", () => {
    expect(stationTimes(credited).find((s) => s.station === "gateway")?.slow).toBe(true); // 800 ms > 300 ms
    expect(stationTimes(credited, { gateway: 1000 }).find((s) => s.station === "gateway")?.slow).toBe(false);
    const moving = credited.slice(0, 5);
    expect(journeyState(moving)).toBe("slow");
    expect(journeyState(moving, undefined, { gateway: 1000, iburaq: 5000 })).toBe("in_progress");
  });

  it("states: completed, blocked at the gateway, failed at the bank, unknown, held", () => {
    expect(journeyState(credited)).toBe("completed");
    const blocked: JourneyEvent[] = [
      credited[0]!,
      { id: "9", type: "payment.declined", occurred_at: at(5), station: "gateway", status: "DECLINED" },
    ];
    expect(journeyState(blocked, "RISK_CRITICAL")).toBe("blocked");
    const bankDeclined: JourneyEvent[] = [
      ...credited.slice(0, 3),
      { id: "9", type: "payment.declined", occurred_at: at(900), station: "bank", status: "DECLINED" },
    ];
    expect(journeyState(bankDeclined, "AM04")).toBe("failed");
    expect(journeyState([...credited.slice(0, 5), { id: "9", type: "iburaq.status_unknown", occurred_at: at(9000), station: "iburaq", status: "UNKNOWN" }])).toBe(
      "unknown",
    );
    expect(journeyState([credited[0]!, { id: "9", type: "risk.held", occurred_at: at(1), station: "gateway", status: "HELD" }])).toBe("held");
  });

  it("AN-09 the animation shows a masked payment ID", () => {
    expect(maskId("pay_01JF8Q2K9D4X7M5N3P2R6S8T0B")).toBe("pay_…8T0B");
    expect(maskId("pay_12")).toBe("pay_12");
  });
});
