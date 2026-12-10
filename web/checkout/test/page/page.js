// The test merchant page's own script (no inline script: the page runs under a strict CSP).
const q = new URLSearchParams(location.search);
window.events = [];
window.FacePal.button("#pay", {
  createUrl: "/create?scenario=" + (q.get("scenario") || "ok"),
  resultUrl: "/result",
  cancelUrl: "/cancel",
  orderId: "ORD-2026-0001",
  amount: "120.00",
  currency: "ILS",
  environment: "sandbox",
  language: q.get("lang") || undefined,
  onComplete: (r) => window.events.push(["complete", r]),
  onFailure: (r) => window.events.push(["failure", r]),
  onCancel: () => window.events.push(["cancel"]),
});
