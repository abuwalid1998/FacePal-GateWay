import { test } from "node:test";
import assert from "node:assert/strict";
import { checkRequest, isPhone, linkOk, newKey, outcomeOf } from "../src/rules.ts";
import { money, TEXTS } from "../src/texts.ts";

const id = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A";
const link = `https://pay.sandbox.facepal.example/r/${id}?sig=aaa.bbb.ccc`;
const req = { id, payment_id: "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", amount: "120.00", currency: "ILS", link_url: link, qr_payload: link, expires_at: "2026-12-10T15:44:05Z" };

test("only this environment's link host and this request's path are handed off", () => {
  assert.ok(linkOk(link, id, "sandbox"));
  assert.ok(!linkOk(link, id, "production"));
  for (const bad of [
    link.replace("https:", "http:"),
    link.replace("pay.sandbox.facepal.example", "pay.sandbox.facepal.example.evil.test"),
    link.replace("https://", "https://user@"),
    link.replace(".example/", ".example:444/"),
    link + "#x",
    link + "&next=https://evil.test",
    link.replace("aaa.bbb.ccc", "aaa.bbb"),
    link.replace(id, "rq_01JF8Q2K9D4X7M5N3P2R6S8T0B"),
    "javascript:alert(1)",
  ]) {
    assert.ok(!linkOk(bad, id, "sandbox"), bad);
  }
});

test("a request is shown only for the button's amount with the signed link as QR text", () => {
  assert.equal(checkRequest(req, "120.00", "ILS", "sandbox"), null);
  assert.equal(checkRequest({ ...req, amount: "1.00" }, "120.00", "ILS", "sandbox"), "AMOUNT_MISMATCH");
  assert.equal(checkRequest({ ...req, currency: "JOD" }, "120.00", "ILS", "sandbox"), "AMOUNT_MISMATCH");
  assert.equal(checkRequest({ ...req, link_url: "https://evil.test/r/" + id + "?sig=a.b.c" }, "120.00", "ILS", "sandbox"), "LINK_REFUSED");
  assert.equal(checkRequest({ ...req, qr_payload: "000201010212" }, "120.00", "ILS", "sandbox"), "QR_REFUSED");
  assert.equal(checkRequest({ ...req, id: "rq_x" }, "120.00", "ILS", "sandbox"), "ANSWER_INVALID");
  assert.equal(checkRequest({ ...req, expires_at: "soon" }, "120.00", "ILS", "sandbox"), "ANSWER_INVALID");
  assert.equal(checkRequest(null, "120.00", "ILS", "sandbox"), "ANSWER_INVALID");
});

test("waiting and pending keep the wait going; anything unknown asks for another method", () => {
  assert.equal(outcomeOf("WAITING"), null);
  assert.equal(outcomeOf("PENDING"), null);
  assert.equal(outcomeOf("APPROVED"), "APPROVED");
  assert.equal(outcomeOf("EXPIRED"), "EXPIRED");
  assert.equal(outcomeOf("SOMETHING_NEW"), "USE_ANOTHER_METHOD");
});

test("phones and tablets get the hand-off, computers the QR", () => {
  assert.ok(isPhone({ userAgent: "Mozilla/5.0 (Linux; Android 14; Pixel 8) Mobile Safari/537.36" }));
  assert.ok(isPhone({ userAgent: "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)" }));
  assert.ok(isPhone({ userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)", maxTouchPoints: 5 }));
  assert.ok(isPhone({ userAgent: "x", userAgentData: { mobile: true } }));
  assert.ok(!isPhone({ userAgent: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)", maxTouchPoints: 0 }));
  assert.ok(!isPhone({ userAgent: "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", userAgentData: { mobile: false } }));
});

test("keys are random and fit an Idempotency-Key", () => {
  const a = newKey();
  assert.match(a, /^fp-[0-9a-f]{32}$/);
  assert.notEqual(a, newKey());
});

test("every word has an Arabic version, and money is never a float", () => {
  assert.deepEqual(Object.keys(TEXTS.ar).sort(), Object.keys(TEXTS.en).sort());
  assert.equal(money("en", "120.00", "ILS"), "ILS 120.00");
  assert.equal(money("ar", "120.00", "ILS"), "١٢٠٫٠٠ ILS");
});
