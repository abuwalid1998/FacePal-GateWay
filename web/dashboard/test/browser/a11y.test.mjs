// Accessibility in a real browser (BRD CM-04, AN-07, AN-08; stage U "accessibility checks
// pass"): axe-core with the WCAG 2.2 A and AA rules on each built page, in English and Arabic,
// keyboard reachability, and no moving elements with reduced motion on.
import { after, before, describe, it } from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { chromium } from "playwright";
import { routes, serve } from "./fixtures.mjs";

const require = createRequire(import.meta.url);
const axeSource = await readFile(require.resolve("axe-core/axe.min.js"), "utf8");
const TAGS = ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"];

let server;
let browser;
before(async () => {
  server = await serve(routes());
  browser = await chromium.launch();
});
after(async () => {
  await browser?.close();
  server?.close();
});

/** NF-12: what the Content Security Policy refused on [page] so far. */
const cspViolations = (page) => page.evaluate(() => window.__csp);

async function open(path, { lang = "en", reducedMotion = "no-preference", waitFor } = {}) {
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, reducedMotion });
  await page.addInitScript((l) => localStorage.setItem("facepal.dashboard.lang", l), lang);
  await page.addInitScript(() => {
    window.__csp = [];
    document.addEventListener("securitypolicyviolation", (e) => window.__csp.push(`${e.violatedDirective} ${e.blockedURI}`));
  });
  await page.goto(server.url + path);
  await page.waitForSelector("main h1");
  // The live monitor holds its stream open, so the network never goes idle there.
  if (waitFor) await page.waitForSelector(waitFor);
  else await page.waitForLoadState("networkidle");
  assert.deepEqual(await cspViolations(page), [], `CSP violations on ${path}`);
  return page;
}

async function axe(page) {
  // Through the DevTools protocol: the page itself allows no inline script (NF-12).
  await page.evaluate(axeSource);
  const result = await page.evaluate((tags) => window.axe.run(document, { runOnly: { type: "tag", values: tags } }), TAGS);
  return result.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target.join(" ")).join(", ")}`);
}

describe("accessibility", () => {
  for (const lang of ["en", "ar"]) {
    for (const path of ["/overview", "/transactions", "/transactions/pay_01JHX4C2Q8", "/fraud"]) {
      it(`CM-04 ${path} in ${lang} has no WCAG 2.2 AA violations`, async () => {
        const page = await open(path, { lang });
        assert.deepEqual(await axe(page), []);
        assert.equal(await page.evaluate(() => document.documentElement.dir), lang === "ar" ? "rtl" : "ltr");
        await page.close();
      });
    }
  }

  for (const lang of ["en", "ar"]) {
    for (const [path, waitFor] of [
      ["/exceptions", "table.data tbody tr"],
      ["/exceptions/ex_03", ".detail .fix-buttons"],
      ["/exceptions/approvals", ".inbox li"],
      ["/exceptions/reconciliation", ".detail table.data tbody tr"],
      ["/integrations", ".mw-list tbody tr"],
      ["/reports?report=RP-01", ".run-form"],
      ["/reports?report=RP-01&build=1", ".builder"],
      ["/reports?report=RP-01&schedule=1", ".schedule .check-list"],
      ["/face-checks/fc_01JHX4BZ7T", ".fc-steps li"],
      ["/face-checks/fraud", ".ff-counts li"],
      ["/face-checks/stats", ".fc-rates"],
      ["/fraud/alerts/fa_01", ".fd-risk li"],
      ["/fraud/holds", ".fd-holds tbody tr"],
      ["/fraud/cases/fcs_01", ".fd-timeline li"],
      ["/fraud/watchlists", ".fd-watch tbody tr"],
      ["/fraud/rules", ".fd-rules tbody tr"],
      ["/fraud/stats", ".fd-figures"],
      ["/customers/fp_01JHX4C9ZD", ".cu-device"],
      ["/customers/fp_01JHX4C9ZD/payments", ".cu-payments tbody tr"],
      ["/customers/fp_01JHX4C9ZD/face-checks", ".cu-checks tbody tr"],
      ["/merchants", ".me-list tbody tr"],
      ["/merchants/mer_001", ".me-counts tbody tr"],
      ["/merchants/mer_001/payments", ".me-payments tbody tr"],
      ["/administration", ".ad-users tbody tr"],
      ["/administration/roles", ".ad-matrix tbody tr"],
      ["/administration/audit", ".ad-audit tbody tr"],
      ["/administration/settings", ".nt-routes tbody tr"],
      ["/notifications", ".nt-list li"],
      ["/reports/runs/rpr_0123456789abcdef01234567", "table.report-table tbody tr"],
    ]) {
      it(`CM-04 ${path} in ${lang} has no WCAG 2.2 AA violations`, async () => {
        const page = await open(path, { lang, waitFor });
        assert.deepEqual(await axe(page), []);
        await page.close();
      });
    }
  }

  for (const lang of ["en", "ar"]) {
    it(`TX-05 TX-06 the open messages and evidence pass in ${lang}, and are reached by keyboard`, async () => {
      const page = await open("/transactions/pay_01JHX4C2Q8", { lang, waitFor: ".pp" });
      for (const section of [0, 1]) {
        await page.locator(".pp").nth(section).locator(".section-head button").focus();
        await page.keyboard.press("Enter");
      }
      await page.locator(".pp-verdict.invalid").waitFor();
      await page.locator(".pp summary").first().focus();
      await page.keyboard.press("Enter");
      assert.equal(await page.locator(".pp-tree").first().isVisible(), true);
      assert.deepEqual(await axe(page), []);
      await page.locator(".pp details button").first().click();
      await page.locator(".pp-xml").first().waitFor();
      assert.deepEqual(await axe(page), []);
      if (process.env.SHOTS) await page.locator(".detail").screenshot({ path: `${process.env.SHOTS}/proof-${lang}.png` });
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`IN-04 IN-05 the connection settings, their form with errors and the test pass in ${lang}`, async () => {
      const page = await open("/integrations", { lang, waitFor: ".cs-history li" });
      await page.locator(".cs .filter-actions button.quiet").click();
      await page.locator(".cs-test .good").waitFor();
      assert.deepEqual(await axe(page), []);
      if (process.env.SHOTS) await page.locator(".cs").screenshot({ path: `${process.env.SHOTS}/settings-${lang}.png` });
      await page.locator(".cs .filter-actions button").first().focus();
      await page.keyboard.press("Enter");
      const form = page.locator(".cs form");
      await form.locator("input").nth(1).fill("x");
      await form.locator('button[type="submit"]').click();
      await form.locator(".field-error").first().waitFor();
      assert.deepEqual(await axe(page), []);
      if (process.env.SHOTS) await form.screenshot({ path: `${process.env.SHOTS}/settings-form-${lang}.png` });
      await page.close();
    });
  }

  it("RP-F3 printed, a report hides the menu and repeats the watermark at the foot of every page", async () => {
    const page = await open("/reports/runs/rpr_0123456789abcdef01234567", { waitFor: "table.report-table tbody tr" });
    await page.emulateMedia({ media: "print" });
    assert.equal(await page.locator("nav.menu").isVisible(), false);
    assert.equal(await page.locator(".report-tools").isVisible(), false);
    const mark = page.locator(".report-watermark-print");
    assert.equal(await mark.isVisible(), true);
    assert.equal(await mark.evaluate((el) => getComputedStyle(el).position), "fixed");
    assert.match(await mark.textContent(), /Requested by Rana Haddad \(u_1042\)/);
    assert.equal(await page.locator(".report-table thead").evaluate((el) => getComputedStyle(el).display), "table-header-group");
    const pdf = await page.pdf({ format: "A4" });
    const pages = (pdf.toString("latin1").match(/\/Type\s*\/Page[^s]/g) ?? []).length;
    assert.ok(pages > 1, `the 40 rows print over ${pages} page(s)`);
    await page.close();
  });

  it("CM-04 RS-08 an open fix form with its reason error passes too, and is reached by keyboard", async () => {
    const page = await open("/exceptions/ex_03", { waitFor: ".detail .fix-buttons" });
    await page.getByRole("button", { name: "Request a refund" }).focus();
    await page.keyboard.press("Enter");
    await page.getByRole("button", { name: "Send" }).click();
    await page.getByText("Give a reason before sending.").waitFor();
    assert.equal(await page.getByLabel("Amount to refund (ILS)").inputValue(), "4800.00");
    assert.deepEqual(await axe(page), []);
    await page.close();
  });

  for (const lang of ["en", "ar"]) {
    it(`IN-04 the open rollout form with its errors passes in ${lang}, and is reached by keyboard`, async () => {
      const page = await open("/integrations", { lang, waitFor: ".in-rollout dl" });
      await page.locator(".in-rollout .section-head button").focus();
      await page.keyboard.press("Enter");
      const form = page.locator(".in-rollout form");
      await form.waitFor();
      await form.locator('input[type="number"]').fill("250");
      await form.locator('input[type="text"]').fill("Staff");
      await form.locator('button[type="submit"]').click();
      await form.locator(".field-error").nth(1).waitFor();
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`IN-05 the rollout history and an open rollback form pass in ${lang}, and are reached by keyboard`, async () => {
      const page = await open("/integrations", { lang, waitFor: ".in-history tbody tr" });
      await page.locator(".in-history tbody tr").nth(1).locator("button").focus();
      await page.keyboard.press("Enter");
      const form = page.locator(".in-history form");
      await form.waitFor();
      await form.locator('button[type="submit"]').click();
      await form.locator(".field-error").first().waitFor();
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`IN-09 the phones reached by the rollout pass in ${lang}, with the old SDK marked in words`, async () => {
      const page = await open("/integrations", { lang, waitFor: ".in-devices table" });
      assert.equal(await page.locator(".in-devices table").count(), 2);
      assert.equal(await page.locator(".in-devices .below-min").count(), 1);
      assert.match(await page.locator(".devices-reached").innerText(), lang === "en" ? /70 of 120 phones \(58\.3%\) hold change 3/ : /70/);
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`EX-08 the open dispute form on a payment passes in ${lang}, with its missing fields named`, async () => {
      const page = await open("/transactions/pay_01JHX4C2Q8", { lang, waitFor: ".detail h2" });
      await page.getByRole("button", { name: lang === "en" ? "Open a dispute" : "فتح نزاع" }).click();
      const form = page.locator(".detail form.fd-form");
      await form.locator('button[type="submit"]').click();
      await form.locator(".field-error").first().waitFor();
      assert.equal(await form.locator("select").count(), 2);
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`TX-02 TX-08 the open column chooser and a large export's approval form pass in ${lang}`, async () => {
      const page = await open("/transactions", { lang, waitFor: ".list-tools" });
      await page.route("**/api/payments/export?*", (r) => r.fulfill({ status: 409, json: { code: "EXPORT_NEEDS_APPROVAL" } }));
      await page.locator(".column-chooser summary").click();
      await page.locator(".column-chooser input").nth(5).check();
      assert.equal(await page.locator("table thead th").count(), 6);
      await page.getByRole("button", { name: lang === "en" ? "Export CSV" : "صدّر CSV" }).click();
      await page.locator(".list-tools form.fd-form").waitFor();
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  for (const lang of ["en", "ar"]) {
    it(`TX-07 the notes on a payment and the open form pass in ${lang}`, async () => {
      const page = await open("/transactions/pay_01JHX4C2Q8", { lang, waitFor: ".payment-notes li" });
      assert.equal(await page.locator(".payment-notes li").count(), 2);
      await page.locator(".payment-notes > button").click();
      await page.locator('.payment-notes form button[type="submit"]').click();
      await page.locator(".payment-notes .field-error").waitFor();
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  it("IN-01 every page carries the health strip, naming what is not operational", async () => {
    const page = await open("/transactions", { waitFor: ".health-strip" });
    assert.match(await page.locator(".health-strip").innerText(), /iBURAQ instant payments: Degraded, over 5% of payments rejected/);
    await page.close();
  });

  it("RS-02 the overview's needs-attention panel lists the exception past its service level first", async () => {
    const page = await open("/overview", { waitFor: ".ov-attention li" });
    assert.match(await page.locator(".ov-attention li").first().innerText(), /EX-02[\s\S]*overdue by 2\d min/);
    await page.close();
  });

  for (const lang of ["en", "ar"]) {
    it(`CM-04 /live in ${lang}, with payments at every kind of station, has no WCAG 2.2 AA violations`, async () => {
      const page = await open("/live", { lang, waitFor: ".attention li" });
      assert.equal(await page.locator(".live-dot").count(), 9);
      assert.deepEqual(await axe(page), []);
      await page.close();
    });
  }

  it("AN-05 a live dot is reached with Tab and opens its payment with Enter", async () => {
    const page = await open("/live", { waitFor: ".live-dot" });
    const first = page.locator(".live-dot").first();
    await first.focus();
    const name = await first.getAttribute("aria-label");
    assert.match(name, /^pay_…D006, .*, Blocked$/);
    await page.keyboard.press("Enter");
    await page.waitForURL(/\/transactions\/pay_01JHX4D006$/);
    await page.close();
  });

  it("AN-08 with reduced motion the live monitor is a table and nothing moves", async () => {
    const page = await open("/live", { reducedMotion: "reduce", waitFor: ".live-table tbody tr" });
    assert.equal(await page.locator(".live-dot").count(), 0);
    assert.equal(await page.locator(".live-table tbody tr").count(), 9);
    assert.equal(await page.evaluate(() => document.getAnimations().length), 0);
    assert.deepEqual(await axe(page), []);
    await page.close();
  });

  it("CM-04 the trend's table view passes too", async () => {
    const page = await open("/overview");
    await page.getByRole("button", { name: "Show as table" }).click();
    assert.deepEqual(await axe(page), []);
    await page.close();
  });

  it("CM-04 the first Tab reaches 'Skip to content', which moves focus to the page", async () => {
    const page = await open("/overview");
    await page.keyboard.press("Tab");
    assert.equal(await page.evaluate(() => document.activeElement?.textContent), "Skip to content");
    await page.keyboard.press("Enter");
    assert.equal(await page.evaluate(() => document.activeElement?.id), "main");
    await page.close();
  });

  it("AN-05 the replay works from the keyboard alone", async () => {
    const page = await open("/transactions/pay_01JHX4C2Q8");
    await page.getByRole("button", { name: "Previous event" }).focus();
    await page.keyboard.press("Enter");
    assert.equal(await page.locator("output.clock").textContent(), "800 ms");
    await page.keyboard.press("Enter");
    assert.equal(await page.locator("output.clock").textContent(), "0 ms");
    await page.close();
  });

  it("AN-02 a replay at 1x of a 4.2-second payment takes 4.2 seconds", async () => {
    const page = await open("/transactions/pay_01JHX4C2Q8");
    const started = Date.now();
    await page.getByRole("button", { name: "Play" }).click();
    await page.getByRole("button", { name: "Play" }).waitFor({ timeout: 10_000 });
    const took = Date.now() - started;
    assert.ok(took >= 4100 && took < 5500, `replay took ${took} ms`);
    assert.deepEqual(await cspViolations(page), [], "NF-12 the animation keeps to the CSP");
    await page.close();
  });

  it("AN-08 with reduced motion there are no moving elements, only the step list", async () => {
    const page = await open("/transactions/pay_01JHX4C2Q8", { reducedMotion: "reduce" });
    assert.equal(await page.locator(".dot").count(), 0);
    assert.equal(await page.getByRole("list", { name: "Journey steps" }).getByRole("listitem").count(), 6);
    assert.equal(await page.evaluate(() => document.getAnimations().length), 0);
    assert.deepEqual(await axe(page), []);
    await page.close();
  });

  it("FD-01 AN-08 the unassigned P1 pulses, and with reduced motion it stays marked but still", async () => {
    const moving = await open("/fraud", { waitFor: ".fd-queue tr.fd-flash" });
    assert.equal(await moving.locator(".fd-queue tr.fd-flash").count(), 1);
    assert.ok((await moving.evaluate(() => document.getAnimations().length)) > 0);
    await moving.close();
    const still = await open("/fraud", { reducedMotion: "reduce", waitFor: ".fd-queue tr.fd-flash" });
    assert.equal(await still.evaluate(() => document.getAnimations().length), 0);
    assert.match(await still.locator(".fd-p1-banner").innerText(), /1 priority 1 alerts have nobody on them/);
    assert.deepEqual(await axe(still), []);
    await still.close();
  });

  it("CM-04 FD-06 the closing form, with its errors, passes and is reached by keyboard", async () => {
    const page = await open("/fraud/cases/fcs_01", { waitFor: ".fd-timeline li" });
    await page.getByRole("button", { name: "Close the case" }).focus();
    await page.keyboard.press("Enter");
    await page.getByRole("button", { name: "Send for approval" }).click();
    await page.getByText("Choose a closure reason.").waitFor();
    assert.deepEqual(await axe(page), []);
    await page.close();
  });
});
