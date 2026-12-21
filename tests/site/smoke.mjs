// Drives site/ in Chromium (ADR-0065): phone, tablet and desktop widths, light and dark, and with
// reduced motion. Fails on a console error, on sideways scrolling, or when the scroll-driven
// figures do not move. Outside requests (fonts) are blocked so the run is hermetic.
// SITE_SHOTS=<dir> also saves screenshots and lets the fonts load.
import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");

const root = fileURLToPath(new URL("../../site/", import.meta.url));
const types = { ".html": "text/html", ".css": "text/css", ".js": "text/javascript", ".svg": "image/svg+xml" };
const server = createServer(async (req, res) => {
  const path = normalize(decodeURIComponent(new URL(req.url, "http://x").pathname)).replace(/^([/\\])+/, "");
  try {
    const body = await readFile(join(root, path || "index.html"));
    res.writeHead(200, { "content-type": types[extname(path || "index.html")] || "application/octet-stream" });
    res.end(body);
  } catch {
    res.writeHead(404);
    res.end();
  }
});
await new Promise((ok) => server.listen(0, "127.0.0.1", ok));
const base = `http://127.0.0.1:${server.address().port}/`;
const shots = process.env.SITE_SHOTS;

const failures = [];
const fail = (where, what) => failures.push(`${where}: ${what}`);
const browser = await chromium.launch();

async function open(viewport, colorScheme, reducedMotion) {
  const context = await browser.newContext({ viewport, colorScheme, reducedMotion, deviceScaleFactor: shots ? 2 : 1 });
  const page = await context.newPage();
  const errors = [];
  page.on("console", (m) => { if (m.type() === "error" && !/net::ERR_FAILED|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  page.on("pageerror", (e) => errors.push(String(e)));
  await page.route("**/*", (route) => {
    const url = route.request().url();
    if (url.startsWith(base) || (shots && /fonts\.(googleapis|gstatic)\.com/.test(url))) return route.continue();
    return route.abort();
  });
  await page.goto(base, { waitUntil: shots ? "networkidle" : "load" });
  return { context, page, errors };
}

const overflow = (page) => page.evaluate(() => {
  document.body.style.overflowX = "visible";
  const wide = document.documentElement.scrollWidth - window.innerWidth;
  document.body.style.overflowX = "";
  return wide;
});

async function scrollTo(page, selector, fraction) {
  await page.evaluate(([sel, f]) => {
    const el = document.querySelector(sel);
    const top = el.getBoundingClientRect().top + window.scrollY;
    const bar = document.querySelector(".bar").offsetHeight;
    const span = el.offsetHeight - window.innerHeight + bar;
    window.scrollTo(0, top - bar + Math.max(0, span) * f);
  }, [selector, fraction]);
  await page.waitForTimeout(450);
}

const sizes = [
  ["phone", { width: 390, height: 844 }],
  ["tablet", { width: 820, height: 1180 }],
  ["desktop", { width: 1440, height: 900 }],
];

for (const [name, viewport] of sizes) {
  for (const scheme of ["light", "dark"]) {
    const where = `${name} ${scheme}`;
    const { context, page, errors } = await open(viewport, scheme, "no-preference");
    if (!(await page.evaluate(() => document.documentElement.classList.contains("motion")))) fail(where, "motion is off");
    if (shots) {
      await page.waitForTimeout(1900);
      await page.screenshot({ path: `${shots}/${name}-${scheme}-hero.png` });
    }

    // The face becomes a signature as the hero scrolls.
    await scrollTo(page, ".hero", 0.9);
    if ((await page.getAttribute(".hero", "data-phase")) !== "wire") fail(where, "hero did not turn into a signature");

    // The journey moves through its steps.
    const seenSteps = new Set();
    for (const f of [0.02, 0.4, 0.98]) {
      await scrollTo(page, "#journey", f);
      seenSteps.add(await page.evaluate(() => [...document.querySelectorAll("#journey .steps > li")].findIndex((li) => li.classList.contains("on"))));
      if (shots && f === 0.4) await page.screenshot({ path: `${shots}/${name}-${scheme}-journey.png` });
    }
    if (seenSteps.size !== 3 || seenSteps.has(-1)) fail(where, `journey steps ${[...seenSteps]}`);

    // The packet travels the solution design and one stop is shown at a time.
    const packets = new Set();
    for (const f of [0.03, 0.33, 0.66, 0.97]) {
      await scrollTo(page, "#design", f);
      const state = await page.evaluate(() => ({
        on: document.querySelectorAll("#design .stops > li.on").length,
        packet: document.querySelector("#design .packet").getAttribute("transform"),
        wires: document.querySelectorAll("#design .wires path").length,
      }));
      if (state.on !== 1) fail(where, `design shows ${state.on} stops at ${f}`);
      if (state.wires < 15) fail(where, `design has ${state.wires} wires`);
      packets.add(state.packet);
      if (shots && f === 0.66) await page.screenshot({ path: `${shots}/${name}-${scheme}-design.png` });
    }
    if (packets.size < 4) fail(where, "the packet did not move");

    await scrollTo(page, "#states", 0.6);
    if (shots) await page.screenshot({ path: `${shots}/${name}-${scheme}-states.png` });
    if ((await page.locator("#states .state.lit").count()) < 2) fail(where, "the state walk shows no route");

    await page.locator("#risk").scrollIntoViewIfNeeded();
    await page.evaluate(() => window.scrollBy(0, 200));
    await page.waitForTimeout(400);
    if ((await page.textContent("#risk .score")) === "0") fail(where, "risk gauge did not move");
    if (shots) await page.screenshot({ path: `${shots}/${name}-${scheme}-risk.png` });

    for (const id of ["#facereader", "#trust", "#targets", "#build", "#founder"]) {
      await page.locator(id).scrollIntoViewIfNeeded();
      await page.waitForTimeout(900);
      if (shots) await page.screenshot({ path: `${shots}/${name}-${scheme}-${id.slice(1)}.png` });
    }
    // The calculator bills in whole agorot, half to even (ADR-0036): 250.00 at 0.75% is 1.875.
    await page.locator(".calc").scrollIntoViewIfNeeded();
    const preset = await page.evaluate(() => [...document.querySelectorAll("[data-out]")].map((d) => d.textContent).join(" "));
    if (preset !== "0.88 ILS 0.18 ILS 0.70 ILS") fail(where, `calculator starts at ${preset}`);
    await page.fill(".calc input[name=amount]", "250.00");
    await page.selectOption(".calc select[name=plan]", "0.75");
    const fee = await page.evaluate(() => [...document.querySelectorAll("[data-out]")].map((d) => d.textContent).join(" "));
    if (fee !== "1.88 ILS 0.38 ILS 1.50 ILS") fail(where, `calculator gives ${fee}`);
    await page.fill(".calc input[name=amount]", "1e3");
    if (!(await page.textContent("#calc-error")) || (await page.getAttribute(".calc input[name=amount]", "aria-invalid")) !== "true") fail(where, "calculator took 1e3");

    // Apply: the tabs switch panels, and the form refuses to write an email without a name.
    await page.click("#tab-merchant");
    if (await page.isVisible("#track-bank") || !(await page.isVisible("#track-merchant"))) fail(where, "apply tabs did not switch");
    if ((await page.inputValue(".apply-form select[name=role]")) !== "Online merchant") fail(where, "the tab did not pick the role");
    const posts = [];
    let deliver = true;
    await page.route("https://formsubmit.co/**", (route) => {
      posts.push({ url: route.request().url(), body: route.request().postDataJSON() });
      return deliver
        ? route.fulfill({ status: 200, contentType: "application/json", body: '{"success":"true","message":"The form was submitted successfully."}' })
        : route.fulfill({ status: 200, contentType: "application/json", body: '{"success":"false","message":"This form needs Activation."}' });
    });
    await page.click(".apply-form button[type=submit]");
    if (!(await page.textContent(".apply-form .form-error"))) fail(where, "the empty application was not stopped");
    if (posts.length) fail(where, "the empty application was sent");

    // A complete application is emailed with every detail (ADR-0067).
    await page.fill(".apply-form input[name=organisation]", "Test Bank");
    await page.fill(".apply-form input[name=name]", "Test Person");
    await page.fill(".apply-form input[name=email]", "test@example.com");
    await page.fill(".apply-form input[name=volume]", "1000");
    await page.fill(".apply-form textarea[name=message]", "A pilot, please.");
    await page.click(".apply-form button[type=submit]");
    await page.waitForSelector(".apply-form .form-done:not(:empty)", { timeout: 3000 }).catch(() => {});
    const sent = posts[0];
    if (!sent) fail(where, "the application was not sent");
    else {
      if (sent.url !== "https://formsubmit.co/ajax/c4ae08260362d69ae877e8f5db4a0e93") fail(where, `sent to ${sent.url}`);
      const want = { "Applying as": "Online merchant", Organisation: "Test Bank", Name: "Test Person", email: "test@example.com", "Payments a month": "1000", Message: "A pilot, please.", _template: "table" };
      for (const [k, v] of Object.entries(want)) if (sent.body[k] !== v) fail(where, `the email's ${k} is ${sent.body[k]}`);
      if (!/^FacePal application: Online merchant, Test Bank$/.test(sent.body._subject)) fail(where, `subject ${sent.body._subject}`);
    }
    if (!/Thank you, Test Person/.test(await page.textContent(".apply-form .form-done"))) fail(where, "no thank-you after sending");
    if (await page.inputValue(".apply-form input[name=name]")) fail(where, "the form was not cleared after sending");

    // When delivery fails, the reader is offered their own email app with the same details.
    deliver = false;
    await page.fill(".apply-form input[name=organisation]", "Test Bank");
    await page.fill(".apply-form input[name=name]", "Test Person");
    await page.fill(".apply-form input[name=email]", "test@example.com");
    await page.click(".apply-form button[type=submit]");
    await page.waitForSelector(".apply-form .form-error a", { timeout: 3000 }).catch(() => {});
    const fallback = await page.getAttribute(".apply-form .form-error a", "href").catch(() => null);
    if (!fallback || !fallback.startsWith("mailto:amjadkhaliliah1998@gmail.com?subject=") || !fallback.includes("Test%20Person")) fail(where, `no email fallback: ${fallback}`);
    await page.unroute("https://formsubmit.co/**");

    // The code examples switch with the arrow keys.
    await page.focus("#snip-web");
    await page.keyboard.press("ArrowRight");
    if (!(await page.isVisible("#code-android")) || (await page.getAttribute("#snip-android", "aria-selected")) !== "true") fail(where, "code tabs ignore the arrow keys");

    // The background field draws and answers the pointer; cards light up under it.
    const field = await page.evaluate(() => {
      const c = document.querySelector(".field");
      return { shown: getComputedStyle(c).display !== "none", w: c.width, h: c.height };
    });
    if (!field.shown || field.w < 100 || field.h < 100) fail(where, `background field ${JSON.stringify(field)}`);
    await page.mouse.move(viewport.width / 2, viewport.height / 2);
    await page.mouse.down();
    await page.mouse.up();
    await page.waitForTimeout(200);
    const lit = await page.evaluate(() => {
      const c = document.querySelector(".field");
      const d = c.getContext("2d").getImageData(0, 0, c.width, c.height).data;
      let n = 0;
      for (let i = 3; i < d.length; i += 4) if (d[i] > 0) n++;
      return n;
    });
    if (!lit) fail(where, "the background field drew nothing");
    if (name === "desktop") {
      await page.locator(".plans > li").first().scrollIntoViewIfNeeded();
      await page.waitForTimeout(1200);
      const box = await page.locator(".plans > li").first().boundingBox();
      await page.mouse.move(box.x + box.width * 0.8, box.y + box.height * 0.3);
      await page.waitForTimeout(150);
      const card = await page.evaluate(() => {
        const s = getComputedStyle(document.querySelector(".plans > li"));
        return { spot: s.getPropertyValue("--spot").trim(), ry: s.getPropertyValue("--ry").trim() };
      });
      if (card.spot !== "1" || !card.ry || card.ry === "0deg") fail(where, `plan card did not follow the pointer ${JSON.stringify(card)}`);
      if (shots) await page.screenshot({ path: `${shots}/${name}-${scheme}-plans-hover.png` });
    }

    const wide = await overflow(page);
    if (wide > 0) fail(where, `page is ${wide}px wider than the screen`);

    // The theme button changes what is shown and remembers it.
    const before = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
    await page.click(".theme");
    await page.waitForTimeout(500);
    const after = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
    if (before === after) fail(where, "theme button changed nothing");
    if (!(await page.evaluate(() => localStorage.getItem("facepal-theme")))) fail(where, "theme not remembered");

    if (errors.length) fail(where, errors.join(" | "));
    await context.close();
  }
}

// Reduced motion: nothing pinned, every step and stop readable, figures in their final state.
{
  const { context, page, errors } = await open({ width: 1440, height: 900 }, "light", "reduce");
  const state = await page.evaluate(() => ({
    motion: document.documentElement.classList.contains("motion"),
    pinned: getComputedStyle(document.querySelector("#design .pin")).position,
    stops: [...document.querySelectorAll("#design .stops > li")].filter((li) => getComputedStyle(li).visibility === "visible" && getComputedStyle(li).opacity === "1").length,
    total: document.querySelectorAll("#design .stops > li").length,
    checks: getComputedStyle(document.querySelector(".checks li"), "::before").content,
    field: getComputedStyle(document.querySelector(".field")).display,
  }));
  if (state.field !== "none") fail("reduced motion", "the background field is shown");
  if (state.motion) fail("reduced motion", "motion class set");
  if (state.pinned === "sticky") fail("reduced motion", "design is pinned");
  if (state.stops !== state.total) fail("reduced motion", `${state.stops} of ${state.total} stops visible`);
  if (!state.checks.includes("✓")) fail("reduced motion", "trust checks not in their final state");
  if (await overflow(page) > 0) fail("reduced motion", "sideways scrolling");
  if (shots) await page.screenshot({ path: `${shots}/reduced-motion-full.png`, fullPage: true });
  if (errors.length) fail("reduced motion", errors.join(" | "));
  await context.close();
}

await browser.close();
server.close();
if (failures.length) {
  console.error(failures.join("\n"));
  process.exit(1);
}
console.log("site smoke: 6 size and theme runs and the reduced-motion run passed");
