// The test website end to end (Q.4, make e2e): a shopper on a computer opens the sandbox shop,
// presses the FacePal button and holds up a phone to the QR. Driven by tests/e2e: this script
// prints "LINK <url>" (the QR decoded from the screen), the Go test approves on the simulated
// phone, and the script prints "PAID" once the page says the shop's webhook marked the order paid.
//   node test/e2e-shop.mjs http://127.0.0.1:PORT
import { chromium } from "playwright";
import jsQR from "jsqr";

const base = process.argv[2];
const browser = await chromium.launch();
try {
  const page = await browser.newPage({ deviceScaleFactor: 1 });
  const errors = [];
  page.on("console", (m) => m.type() === "error" && errors.push(m.text()));
  await page.goto(base + "/");
  await page.locator("[data-facepal] >> button.pay").click();
  await page.locator("[data-facepal] >> canvas[data-facepal-qr]").waitFor({ timeout: 30_000 });
  const img = await page.evaluate(() => {
    const c = document.querySelector("[data-facepal]").shadowRoot.querySelector("canvas");
    return { w: c.width, h: c.height, data: Array.from(c.getContext("2d").getImageData(0, 0, c.width, c.height).data) };
  });
  const link = jsQR(new Uint8ClampedArray(img.data), img.w, img.h)?.data;
  if (!link) throw new Error("the QR on the page did not decode");
  console.log("LINK " + link);
  await page.locator('#state[data-paid="true"]').waitFor({ timeout: 120_000 });
  if (errors.length) throw new Error("console errors: " + errors.join("; "));
  console.log("PAID");
} finally {
  await browser.close();
}
