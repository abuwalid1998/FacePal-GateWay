import { describe, expect, it } from "vitest";
import { DISPUTE_CHANNELS, DISPUTE_KINDS, DISPUTE_OUTCOMES, disputeParams, outcomeNeeded } from "../src/disputes";
import { proposal, ready, type ExceptionItem } from "../src/exceptions";

const ex = (over: Partial<ExceptionItem> = {}): ExceptionItem => ({
  id: "ex_8",
  type: "EX-08",
  payment_id: "pay_8",
  status: "IN_PROGRESS",
  due_at: "2027-01-15T08:00:00Z",
  allowed_actions: ["request_recall", "request_refund", "update_exception"],
  ...over,
});

describe("disputes", () => {
  it("EX-08 the lists follow gateway-v1", () => {
    expect(DISPUTE_KINDS).toEqual(["unauthorised", "goods_not_received", "other"]);
    expect(DISPUTE_CHANNELS).toEqual(["call_centre", "branch", "bank_app", "written"]);
    expect(DISPUTE_OUTCOMES).toEqual(["recalled", "refunded", "chargeback", "not_upheld", "withdrawn"]);
  });

  it("EX-08 a dispute needs a kind and a channel; a scheme case number only on a card payment", () => {
    expect(disputeParams({ kind: "", channel: "branch", scheme_reference: "" }, false)).toBeNull();
    expect(disputeParams({ kind: "other", channel: "", scheme_reference: "" }, false)).toBeNull();
    expect(disputeParams({ kind: "other", channel: "branch", scheme_reference: "" }, false)).toEqual({ kind: "other", channel: "branch" });
    expect(disputeParams({ kind: "other", channel: "branch", scheme_reference: "CB-1" }, false)).toEqual({ kind: "other", channel: "branch" });
    expect(disputeParams({ kind: "unauthorised", channel: "written", scheme_reference: " CB-2026-0042 " }, true)).toEqual({
      kind: "unauthorised",
      channel: "written",
      scheme_reference: "CB-2026-0042",
    });
    expect(disputeParams({ kind: "unauthorised", channel: "written", scheme_reference: "4111 1111 1111 1111" }, true)).toBeNull();
    expect(disputeParams({ kind: "angry", channel: "written", scheme_reference: "" }, true)).toBeNull();
  });

  it("EX-08 resolving a dispute sends its outcome, and cannot be sent without one", () => {
    expect(outcomeNeeded("resolve", ex())).toBe(true);
    expect(outcomeNeeded("start", ex())).toBe(false);
    expect(outcomeNeeded("resolve", ex({ type: "EX-03" }))).toBe(false);
    expect(proposal("resolve", ex(), "u_sup", { reason: "merchant refunded", outcome: "refunded" }).params).toEqual({ status: "RESOLVED", outcome: "refunded" });
    expect(proposal("resolve", ex({ type: "EX-03" }), "u_sup", { reason: "paid again", outcome: "refunded" }).params).toEqual({ status: "RESOLVED" });
    expect(ready("resolve", { reason: "merchant refunded" }, ex())).toBe(false);
    expect(ready("resolve", { reason: "merchant refunded", outcome: "refunded" }, ex())).toBe(true);
    expect(ready("resolve", { reason: "paid again" }, ex({ type: "EX-03" }))).toBe(true);
  });
});
