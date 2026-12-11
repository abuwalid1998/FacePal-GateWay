import { describe, expect, it } from "vitest";
import { canSelect, due, dueText, fixesFor, proposal, ready, type ActionView, type ExceptionItem } from "../src/exceptions";
import { i18n } from "../src/i18n";

const ex = (over: Partial<ExceptionItem> = {}): ExceptionItem => ({
  id: "ex_1",
  type: "EX-02",
  payment_id: "pay_1",
  status: "OPEN",
  due_at: "2027-01-13T08:30:00Z",
  amount: "87.50",
  currency: "ILS",
  allowed_actions: ["retry_technical_reject", "update_exception"],
  ...over,
});

const act = (id: string, action: string, may = true): ActionView => ({
  id,
  action,
  target: "pay_1",
  params: {},
  reason: "r",
  maker_id: "u_ops",
  maker_role: "OPS",
  status: "PENDING",
  checkers: ["SUP"],
  moves_money: true,
  created_at: "2027-01-13T08:00:00Z",
  may_decide: may,
});

const { t } = i18n("en");
const at = Date.parse("2027-01-13T08:00:00Z");

describe("exceptions", () => {
  it("RS-02 the countdown says how long is left, or how long it is overdue", () => {
    expect(due("2027-01-13T08:30:00Z", at)).toEqual({ ms: 1_800_000, breached: false });
    expect(dueText(t, "2027-01-13T08:30:00Z", at)).toBe("due in 30 min");
    expect(dueText(t, "2027-01-13T06:55:00Z", at)).toBe("overdue by 1 h 5 min");
    expect(dueText(t, "2027-01-16T10:00:00Z", at)).toBe("due in 3 d 2 h");
  });

  it("RS-03 buttons come only from what the BFF allowed, and none once closed", () => {
    expect(fixesFor(ex(), "u_ops")).toEqual(["retry_technical_reject", "assign", "start", "resolve"]);
    expect(fixesFor(ex({ owner: "u_ops", status: "IN_PROGRESS" }), "u_ops")).toEqual(["retry_technical_reject", "resolve"]);
    expect(fixesFor(ex({ allowed_actions: [] }), "u_ops")).toEqual([]);
    expect(fixesFor(ex({ status: "WRITTEN_OFF" }), "u_ops")).toEqual([]);
  });

  it("RS-04 RS-08 a fix goes to the payment or the exception, always with a reason", () => {
    expect(proposal("retry_technical_reject", ex(), "u_ops", { reason: " bank fixed its timeout " })).toEqual({
      action: "retry_technical_reject",
      target: "pay_1",
      params: {},
      reason: "bank fixed its timeout",
    });
    expect(proposal("resolve", ex(), "u_ops", { reason: "customer paid again" }).params).toEqual({ status: "RESOLVED" });
    expect(proposal("assign", ex(), "u_ops", { reason: "mine" })).toMatchObject({ action: "update_exception", target: "ex_1", params: { owner: "u_ops" } });
    expect(proposal("request_refund", ex(), "u_ops", { reason: "dispute" }).params).toEqual({ amount: "87.50", currency: "ILS" });
    expect(ready("resolve", { reason: "  " })).toBe(false);
    expect(ready("request_recall", { reason: "duplicate" })).toBe(false);
    expect(ready("request_recall", { reason: "duplicate", reason_code: "DUPL" })).toBe(true);
    expect(ready("request_refund", { reason: "dispute", amount: "87.5" })).toBe(false);
    expect(ready("request_refund", { reason: "dispute", amount: "20.00" })).toBe(true);
  });

  it("RS-05 bulk approval selects one type of action, up to 50, and only what the reader may decide", () => {
    const a = act("a", "request_recall");
    expect(canSelect([], a)).toBe(true);
    expect(canSelect([a], act("b", "request_recall"))).toBe(true);
    expect(canSelect([a], act("c", "request_refund"))).toBe(false);
    expect(canSelect([], act("d", "request_recall", false))).toBe(false);
    const fifty = Array.from({ length: 50 }, (_, i) => act(`x${i}`, "request_recall"));
    expect(canSelect(fifty, act("y", "request_recall"))).toBe(false);
    expect(canSelect(fifty, fifty[3]!)).toBe(true);
  });
});
