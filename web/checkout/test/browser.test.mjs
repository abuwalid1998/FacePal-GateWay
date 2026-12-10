// checkout.js in a real browser (Chromium through Playwright): the built, minified file loaded
// with its SRI hash on a page with a strict content security policy.
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { chromium, devices } from "playwright";
import jsQR from "jsqr";

const dir = new URL("..", import.meta.url).pathname;
const js = readFileSync(dir + "dist/checkout.js");
const sri = readFileSync(dir + "dist/checkout.js.sri", "utf8").trim();
const pageJs = readFileSync(dir + "test/page/page.js");
const ID = "rq_01JF8Q2K9D4X7M5N3P2R6S8T0A";
const PAY = "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A";
const LINK = `https://pay.sandbox.facepal.example/r/${ID}?sig=eyJhbGciOiJFUzI1NiJ9.${"p".repeat(300)}.${"s".repeat(86)}`;

const state = { creates: [], cancels: [], result: "WAITING", fail503: 0 };
let server;
let base;
let browser;

function page(integrity) {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Test shop</title>
<script src="/checkout.js" integrity="${integrity}" crossorigin="anonymous"></script></head>
<body><h1>Basket: ILS 120.00</h1><div id="pay"></div><script src="/page.js"></script></body></html>`;
}

before(async () => {
  server = createServer((req, res) => {
    const u = new URL(req.url, "http://x");
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      const json = (status, o) => {
        res.writeHead(status, { "Content-Type": "application/json" });
        res.end(JSON.stringify(o));
      };
      if (u.pathname === "/" || u.pathname === "/bad-sri") {
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Content-Security-Policy": "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'",
        });
        const wrong = "sha384-" + createHash("sha384").update("something else").digest("base64");
        return res.end(page(u.pathname === "/" ? sri : wrong));
      }
      if (u.pathname === "/checkout.js") {
        res.writeHead(200, { "Content-Type": "text/javascript", "Access-Control-Allow-Origin": "*" });
        return res.end(js);
      }
      if (u.pathname === "/page.js") {
        res.writeHead(200, { "Content-Type": "text/javascript" });
        return res.end(pageJs);
      }
      if (u.pathname === "/create") {
        state.creates.push({ key: req.headers["idempotency-key"], body: JSON.parse(body) });
        if (state.fail503 > 0) {
          state.fail503--;
          return json(503, { code: "UNAVAILABLE" });
        }
        const s = u.searchParams.get("scenario");
        const amount = s === "wrong-amount" ? "1.00" : "120.00";
        const link = s === "foreign-link" ? LINK.replace("pay.sandbox.facepal.example", "pay.evil.test") : LINK;
        return json(201, {
          id: ID, payment_id: PAY, status: "CREATED", amount, currency: "ILS",
          link_url: link, qr_payload: link, ndef_uri: link, expires_at: new Date(Date.now() + 120000).toISOString(),
        });
      }
      if (u.pathname === "/result") {
        assert.equal(u.searchParams.get("request_id"), ID);
        // A short long-poll stand-in.
        return setTimeout(() => json(200, { request_id: ID, payment_id: PAY, status: "CREATED", pos_result: state.result }), 100);
      }
      if (u.pathname === "/cancel") {
        state.cancels.push({ key: req.headers["idempotency-key"], body: JSON.parse(body) });
        return json(200, { request_id: ID, payment_id: PAY, status: "CANCELLED", pos_result: "CANCELLED" });
      }
      res.writeHead(404);
      res.end();
    });
  });
  await new Promise((ok) => server.listen(0, "127.0.0.1", ok));
  base = `http://127.0.0.1:${server.address().port}`;
  browser = await chromium.launch();
});

after(async () => {
  await browser?.close();
  server?.close();
});

function reset() {
  state.creates = [];
  state.cancels = [];
  state.result = "WAITING";
  state.fail503 = 0;
}

async function open(path, options = {}) {
  const ctx = await browser.newContext({ deviceScaleFactor: 1, ...options });
  const p = await ctx.newPage();
  const errors = [];
  p.on("console", (m) => m.type() === "error" && errors.push(m.text()));
  await p.goto(base + path);
  return { p, ctx, errors };
}

const shadow = (p, sel) => p.locator(`[data-facepal] >> ${sel}`);

async function scanCanvas(p) {
  const img = await p.evaluate(() => {
    const c = document.querySelector("[data-facepal]").shadowRoot.querySelector("canvas");
    const d = c.getContext("2d").getImageData(0, 0, c.width, c.height);
    return { w: c.width, h: c.height, data: Array.from(d.data) };
  });
  return jsQR(new Uint8ClampedArray(img.data), img.w, img.h)?.data;
}

test("a computer shows the QR, which scans to the signed link, and the approval completes", async () => {
  reset();
  const { p, ctx, errors } = await open("/");
  const pay = shadow(p, "button.pay");
  assert.equal(await pay.textContent(), "Pay with FacePal");
  // The stylesheet applies under a CSP without 'unsafe-inline'.
  assert.equal(await pay.evaluate((b) => getComputedStyle(b).backgroundColor), "rgb(20, 32, 43)");
  await pay.click();
  await shadow(p, "canvas[data-facepal-qr]").waitFor();
  assert.equal(await scanCanvas(p), LINK);
  assert.equal(state.creates.length, 1);
  assert.match(state.creates[0].key, /^fp-[0-9a-f]{32}$/);
  assert.deepEqual(state.creates[0].body, { order_id: "ORD-2026-0001", amount: "120.00", currency: "ILS" });
  assert.match(await shadow(p, ".time").textContent(), /Time left: 1[12][0-9] s/);
  state.result = "APPROVED";
  await shadow(p, '[data-facepal-status="APPROVED"]').waitFor();
  const events = await p.evaluate(() => window.events);
  assert.deepEqual(events, [["complete", { requestId: ID, paymentId: PAY, orderId: "ORD-2026-0001", status: "APPROVED" }]]);
  assert.deepEqual(errors, []);
  await ctx.close();
});

test("a phone gets a link that opens the bank app, and can show the QR instead", async () => {
  reset();
  const { p, ctx } = await open("/", { ...devices["Pixel 7"] });
  await shadow(p, "button.pay").click();
  const a = shadow(p, "a[data-facepal-open]");
  await a.waitFor();
  assert.equal(await a.getAttribute("href"), LINK);
  assert.equal(await shadow(p, "canvas").count(), 0);
  await shadow(p, "button.alt").click();
  await shadow(p, "canvas[data-facepal-qr]").waitFor();
  assert.equal(await scanCanvas(p), LINK);
  await ctx.close();
});

test("a request for another amount or a foreign link is never shown, and is cancelled", async () => {
  for (const scenario of ["wrong-amount", "foreign-link"]) {
    reset();
    const { p, ctx } = await open("/?scenario=" + scenario);
    await shadow(p, "button.pay").click();
    await shadow(p, '[data-facepal-status="unavailable"]').waitFor();
    assert.equal(await shadow(p, "canvas").count(), 0);
    assert.equal(await shadow(p, "a[data-facepal-open]").count(), 0);
    await p.waitForFunction(() => window.events.length > 0);
    const [[kind, r]] = await p.evaluate(() => window.events);
    assert.equal(kind, "failure");
    assert.equal(r.code, scenario === "wrong-amount" ? "AMOUNT_MISMATCH" : "LINK_REFUSED");
    for (let i = 0; i < 20 && state.cancels.length === 0; i++) await new Promise((ok) => setTimeout(ok, 50));
    assert.equal(state.cancels[0]?.body.request_id, ID);
    await ctx.close();
  }
});

test("a lost create is retried with the same Idempotency-Key", async () => {
  reset();
  state.fail503 = 1;
  const { p, ctx } = await open("/");
  await shadow(p, "button.pay").click();
  await shadow(p, "canvas[data-facepal-qr]").waitFor();
  assert.equal(state.creates.length, 2);
  assert.equal(state.creates[0].key, state.creates[1].key);
  await ctx.close();
});

test("closing cancels the request at the merchant and tells the page", async () => {
  reset();
  const { p, ctx } = await open("/");
  await shadow(p, "button.pay").click();
  await shadow(p, "canvas[data-facepal-qr]").waitFor();
  await shadow(p, "button.x").click();
  await p.waitForFunction(() => window.events.length > 0);
  assert.deepEqual(await p.evaluate(() => window.events), [["cancel"]]);
  for (let i = 0; i < 20 && state.cancels.length === 0; i++) await new Promise((ok) => setTimeout(ok, 50));
  assert.equal(state.cancels[0].body.request_id, ID);
  assert.equal(await shadow(p, "[role=dialog]").count(), 0);
  await ctx.close();
});

test("Arabic pages get Arabic words, right to left", async () => {
  reset();
  const { p, ctx } = await open("/?lang=ar");
  assert.equal(await shadow(p, "button.pay").textContent(), "ادفع عبر فيس بال");
  await shadow(p, "button.pay").click();
  const box = shadow(p, "[role=dialog]");
  await box.waitFor();
  assert.equal(await box.getAttribute("dir"), "rtl");
  assert.equal(await shadow(p, ".amount").textContent(), "١٢٠٫٠٠ ILS");
  await ctx.close();
});

test("a script that does not match its integrity hash never runs", async () => {
  const { p, ctx } = await open("/bad-sri");
  assert.equal(await p.evaluate(() => typeof window.FacePal), "undefined");
  await ctx.close();
});
