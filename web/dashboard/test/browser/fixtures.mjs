// A mocked BFF for browser tests: the built app talks to these answers only.
const at = (ms) => new Date(Date.parse("2027-01-13T08:00:00Z") + ms).toISOString();

export const journey = [
  ["approval.signed", 0, "gateway", "CREATED"],
  ["risk.scored", 0, "gateway", "AUTHORISED"],
  ["payment.submitted_to_bank", 800, "bank", "SUBMITTED"],
  ["bank.accepted", 800, "bank", "SENT"],
  ["iburaq.sent", 800, "iburaq", "SENT"],
  ["iburaq.accepted", 4200, "merchant", "CREDITED"],
  ["merchant.credited", 4200, "settled", "CREDITED"],
].map(([type, ms, station, status], i) => ({ id: `jev_${i}`, type, occurred_at: at(ms), station, status, duration_ms: 0 }));

const payments = [
  ["pay_01JHX4C2Q8", "CREDITED", "87.50", "mer_001", 0],
  ["pay_01JHX4BZ7T", "DECLINED", "1250.00", "mer_002", -60_000],
  ["pay_01JHX4BV1M", "UNKNOWN", "342.10", "mer_001", -120_000],
  ["pay_01JHX4BQ0K", "SENT", "19.99", "mer_017", -125_000],
  ["pay_01JHX4BK6E", "FINAL", "4800.00", "mer_004", -400_000],
].map(([id, status, amount, merchant_id, ms]) => ({ id, end_to_end_id: `E2E${id.slice(-6)}`, status, amount, currency: "ILS", merchant_id, created_at: at(ms) }));

const series = Array.from({ length: 12 }, (_, h) => {
  const count = [3, 1, 0, 2, 8, 21, 34, 41, 38, 29, 17, 9][h];
  return { bucket: new Date(Date.parse("2027-01-13T00:00:00Z") + h * 3_600_000).toISOString(), count, value: `${count * 63}.50` };
});

export function routes(modules = ["overview", "live_monitor", "transactions", "face_recognition", "fraud_centre", "customers", "merchants", "exceptions", "reports", "integrations", "notifications"]) {
  return {
    "/api/me": { user_id: "u_1042", display_name: "Rana Haddad", roles: ["OPS"], modules, csrf_token: "csrf", expires_at: "2027-01-13T16:00:00Z" },
    "/api/stats": { period: "today", totals: { count: 203, approved: 196, declined: 7, value: "12871.50", currency: "ILS" }, series },
    "/api/payments": { items: payments, next_cursor: null, masked: false },
    "/api/payments/pay_01JHX4C2Q8": { ...payments[0], terminal_id: "term_001_01", funding_source_type: "account", station: "settled", masked: false },
    "/api/payments/pay_01JHX4C2Q8/journey": { items: journey, next_cursor: null },
  };
}

/** Serves dist/ with the SPA fallback and answers /api from [answers]. */
export async function serve(answers) {
  const { createServer } = await import("node:http");
  const { readFile } = await import("node:fs/promises");
  const { extname, join, normalize } = await import("node:path");
  const root = new URL("../../dist/", import.meta.url).pathname;
  const types = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".woff2": "font/woff2", ".woff": "font/woff" };
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, "http://x");
    if (url.pathname.startsWith("/api/")) {
      const body = answers[url.pathname];
      res.writeHead(body ? 200 : 404, { "Content-Type": "application/json" });
      return res.end(JSON.stringify(body ?? { code: "NOT_FOUND" }));
    }
    const file = normalize(join(root, url.pathname));
    let data;
    let type = types[extname(file)] ?? "application/octet-stream";
    try {
      if (!file.startsWith(root) || !extname(file)) throw new Error("spa");
      data = await readFile(file);
    } catch {
      data = await readFile(join(root, "index.html"));
      type = "text/html";
    }
    res.writeHead(200, { "Content-Type": type });
    res.end(data);
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => server.close() };
}
