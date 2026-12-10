// The FacePal button (ADR-0021). The merchant's own server creates the request and reads the
// result with its merchant-v1 credentials; this file calls only the merchant's URLs, hands off
// only to FacePal link hosts, and keeps nothing in cookies or storage.
//
// Ship goods only when your server receives FacePal's signed webhook, never on onComplete alone.

import { qrEncoder, type QrEncoder, type QrMatrix } from "./qr.ts";
import {
  checkRequest,
  isPhone,
  newKey,
  outcomeOf,
  validMoney,
  type Environment,
  type Outcome,
  type PaymentRequest,
  type PaymentResult,
} from "./rules.ts";
import { digits, money, t, type Lang, type TextKey } from "./texts.ts";

export interface ButtonOptions {
  /** POST on the merchant's server: body {order_id, amount, currency} and an Idempotency-Key; answers merchant-v1 PaymentRequest. */
  createUrl: string;
  /** GET on the merchant's server: `?request_id=`; answers merchant-v1 PaymentResult (long-poll). */
  resultUrl: string;
  /** Optional POST on the merchant's server: body {request_id} and an Idempotency-Key. */
  cancelUrl?: string;
  orderId?: string;
  /** What the button shows; the request must be for exactly this. Decimal string, never a number. */
  amount: string;
  currency: string;
  environment?: Environment;
  language?: Lang;
  onComplete?: (r: { requestId: string; paymentId: string; orderId?: string; status: "APPROVED" }) => void;
  onFailure?: (r: { requestId?: string; outcome: Outcome | "UNAVAILABLE"; code?: string }) => void;
  onCancel?: () => void;
  /** For tests and a confirmed PMA encoder. */
  qrEncoder?: QrEncoder;
}

export interface ButtonHandle {
  destroy(): void;
}

const CSS = `
:host{all:initial;font:16px/1.4 system-ui,-apple-system,"Segoe UI",Roboto,"Noto Sans Arabic",sans-serif;color:#14202b}
button,a.primary{font:inherit;cursor:pointer;border-radius:10px}
.pay{background:#14202b;color:#fff;border:0;padding:12px 20px;min-width:220px;min-height:48px;font-weight:600}
.pay:focus-visible,button:focus-visible,a:focus-visible{outline:3px solid #2f7de1;outline-offset:2px}
.back{position:fixed;inset:0;background:rgba(10,16,22,.55);display:flex;align-items:center;justify-content:center;z-index:2147483646}
.box{background:#fff;color:#14202b;border-radius:16px;padding:24px;width:min(360px,calc(100vw - 32px));box-sizing:border-box;text-align:center;position:relative}
.x{position:absolute;top:8px;inset-inline-end:8px;background:none;border:0;font-size:24px;width:44px;height:44px}
h2{font-size:18px;margin:0 0 4px}
.amount{font-size:28px;font-weight:700;margin:0 0 12px;direction:ltr;unicode-bidi:isolate}
canvas{image-rendering:pixelated;width:240px;height:240px;margin:8px auto;display:block}
a.primary,.alt{display:block;margin:12px auto 0;padding:12px;min-height:48px;box-sizing:border-box;text-decoration:none}
a.primary{background:#14202b;color:#fff;font-weight:600}
.alt{background:none;border:1px solid #9aa7b3;color:inherit;width:100%}
.ok{color:#1b7f3b}.bad{color:#b01c1c}.time{color:#4b5a67;font-size:14px}
`;

function sheet(root: ShadowRoot): void {
  try {
    const s = new CSSStyleSheet();
    s.replaceSync(CSS);
    root.adoptedStyleSheets = [s];
  } catch {
    const el = document.createElement("style");
    el.textContent = CSS;
    root.appendChild(el);
  }
}

function el<K extends keyof HTMLElementTagNameMap>(tag: K, cls?: string, text?: string): HTMLElementTagNameMap[K] {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

export function drawQr(canvas: HTMLCanvasElement, m: QrMatrix): void {
  const scale = Math.max(2, Math.floor(480 / (m.size + 8)));
  const side = (m.size + 8) * scale;
  canvas.width = canvas.height = side;
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  ctx.fillStyle = "#fff";
  ctx.fillRect(0, 0, side, side);
  ctx.fillStyle = "#000";
  for (let y = 0; y < m.size; y++) {
    for (let x = 0; x < m.size; x++) if (m.get(x, y)) ctx.fillRect((x + 4) * scale, (y + 4) * scale, scale, scale);
  }
}

class Flow {
  private readonly o: ButtonOptions;
  private readonly lang: Lang;
  private readonly env: Environment;
  private readonly host: HTMLElement;
  private readonly root: ShadowRoot;
  private readonly payButton: HTMLButtonElement;
  private dialog: HTMLElement | null = null;
  private body: HTMLElement | null = null;
  private timer = 0;
  private run = 0;
  private request: PaymentRequest | null = null;
  private done = false;

  constructor(target: Element, o: ButtonOptions) {
    this.o = o;
    this.lang = o.language ?? (document.documentElement.lang.startsWith("ar") ? "ar" : "en");
    this.env = o.environment ?? "production";
    this.host = el("span");
    this.host.setAttribute("data-facepal", "");
    this.root = this.host.attachShadow({ mode: "open" });
    sheet(this.root);
    this.payButton = el("button", "pay", t(this.lang, "button"));
    this.payButton.type = "button";
    this.payButton.setAttribute("part", "button");
    this.payButton.setAttribute("aria-label", `${t(this.lang, "button")} ${money(this.lang, o.amount, o.currency)}`);
    this.payButton.addEventListener("click", () => void this.start());
    this.root.appendChild(this.payButton);
    target.appendChild(this.host);
  }

  destroy(): void {
    this.close(false);
    this.host.remove();
  }

  private async start(): Promise<void> {
    const run = ++this.run;
    this.done = false;
    this.request = null;
    this.open();
    this.say("preparing");
    const key = newKey();
    const body = JSON.stringify({ order_id: this.o.orderId, amount: this.o.amount, currency: this.o.currency });
    let answer: unknown;
    try {
      answer = await this.send("POST", this.o.createUrl, body, key, 3);
    } catch {
      return this.fail(run, "UNAVAILABLE", "NETWORK");
    }
    if (run !== this.run) return;
    const problem = checkRequest(answer, this.o.amount, this.o.currency, this.env);
    if (problem) {
      const id = (answer as { id?: unknown } | null)?.id;
      if (typeof id === "string") this.cancelAtMerchant(id);
      return this.fail(run, "UNAVAILABLE", problem);
    }
    const r = answer as PaymentRequest;
    this.request = r;
    const phone = isPhone({
      userAgent: navigator.userAgent,
      userAgentData: (navigator as unknown as { userAgentData?: { mobile?: boolean } }).userAgentData,
      maxTouchPoints: navigator.maxTouchPoints,
    });
    if (phone) this.showOpen(r);
    else this.showQr(r);
    this.countdown(r);
    void this.poll(run, r);
  }

  private showOpen(r: PaymentRequest): void {
    const b = this.clearBody();
    b.appendChild(el("p", "", t(this.lang, "open")));
    const a = el("a", "primary", t(this.lang, "openButton"));
    a.href = r.link_url;
    a.rel = "noopener";
    a.setAttribute("data-facepal-open", "");
    b.appendChild(a);
    const alt = el("button", "alt", t(this.lang, "showQr"));
    alt.type = "button";
    alt.addEventListener("click", () => this.showQr(r));
    b.appendChild(alt);
    b.appendChild(el("p", "time"));
    a.focus();
  }

  private showQr(r: PaymentRequest): void {
    const b = this.clearBody();
    b.appendChild(el("p", "", t(this.lang, "scan")));
    const c = el("canvas");
    c.setAttribute("role", "img");
    c.setAttribute("aria-label", t(this.lang, "qrLabel"));
    c.setAttribute("data-facepal-qr", "");
    drawQr(c, (this.o.qrEncoder ?? qrEncoder).encode(r.qr_payload));
    b.appendChild(c);
    b.appendChild(el("p", "time"));
  }

  private countdown(r: PaymentRequest): void {
    const end = Date.parse(r.expires_at);
    const tick = () => {
      const s = Math.max(0, Math.round((end - Date.now()) / 1000));
      const p = this.body?.querySelector(".time");
      if (p) p.textContent = t(this.lang, "timeLeft", { s: digits(this.lang, String(s)) });
    };
    tick();
    window.clearInterval(this.timer);
    this.timer = window.setInterval(tick, 1000);
  }

  private async poll(run: number, r: PaymentRequest): Promise<void> {
    // Waits past the 120 s for a bank still deciding; the merchant's server long-polls FacePal.
    const giveUp = Date.parse(r.expires_at) + 90_000;
    const url = this.o.resultUrl + (this.o.resultUrl.includes("?") ? "&" : "?") + "request_id=" + encodeURIComponent(r.id);
    while (run === this.run && !this.done) {
      let res: PaymentResult | null = null;
      try {
        res = (await this.send("GET", url, null, null, 1, 40_000)) as PaymentResult;
      } catch {
        res = null;
      }
      if (run !== this.run || this.done) return;
      const outcome = res && res.request_id === r.id ? outcomeOf(String(res.pos_result)) : null;
      if (outcome) return this.finish(run, r, outcome, res!.payment_id);
      if (res?.pos_result === "PENDING") this.say("pending", true);
      if (Date.now() > giveUp) return this.finish(run, r, "EXPIRED", r.payment_id);
      if (!res) await new Promise((ok) => setTimeout(ok, 2000));
    }
  }

  private finish(run: number, r: PaymentRequest, outcome: Outcome, paymentId: string): void {
    if (run !== this.run) return;
    this.done = true;
    window.clearInterval(this.timer);
    this.say(outcome, false, outcome === "APPROVED" ? "ok" : "bad");
    if (outcome === "APPROVED") {
      this.o.onComplete?.({ requestId: r.id, paymentId, orderId: this.o.orderId, status: "APPROVED" });
    } else {
      this.retryButton();
      this.o.onFailure?.({ requestId: r.id, outcome });
    }
  }

  private fail(run: number, outcome: "UNAVAILABLE", code: string): void {
    if (run !== this.run) return;
    this.done = true;
    window.clearInterval(this.timer);
    this.say("unavailable", false, "bad");
    this.retryButton();
    this.o.onFailure?.({ outcome, code });
  }

  private retryButton(): void {
    const b = el("button", "alt", t(this.lang, "retry"));
    b.type = "button";
    b.addEventListener("click", () => void this.start());
    this.body?.appendChild(b);
  }

  private open(): void {
    if (this.dialog) return;
    const back = el("div", "back");
    const box = el("div", "box");
    box.setAttribute("role", "dialog");
    box.setAttribute("aria-modal", "true");
    box.setAttribute("aria-labelledby", "fp-title");
    box.dir = this.lang === "ar" ? "rtl" : "ltr";
    box.lang = this.lang;
    const x = el("button", "x", "×");
    x.type = "button";
    x.setAttribute("aria-label", t(this.lang, "close"));
    x.addEventListener("click", () => this.close(true));
    const h = el("h2", "", t(this.lang, "button"));
    h.id = "fp-title";
    h.tabIndex = -1;
    box.append(x, h, el("p", "amount", money(this.lang, this.o.amount, this.o.currency)));
    this.body = el("div");
    this.body.setAttribute("aria-live", "polite");
    box.appendChild(this.body);
    back.appendChild(box);
    back.addEventListener("keydown", (e) => {
      if (e.key === "Escape") this.close(true);
    });
    this.root.appendChild(back);
    this.dialog = back;
    h.focus();
  }

  private close(byShopper: boolean): void {
    const pending = !this.done && this.request;
    this.run++;
    window.clearInterval(this.timer);
    this.dialog?.remove();
    this.dialog = this.body = null;
    if (byShopper) {
      if (pending && this.request) this.cancelAtMerchant(this.request.id);
      this.payButton.focus();
      if (!this.done) this.o.onCancel?.();
    }
  }

  private cancelAtMerchant(id: string): void {
    if (!this.o.cancelUrl) return;
    void this.send("POST", this.o.cancelUrl, JSON.stringify({ request_id: id }), newKey(), 2).catch(() => undefined);
  }

  private clearBody(): HTMLElement {
    const b = this.body as HTMLElement;
    b.replaceChildren();
    return b;
  }

  private say(key: TextKey, keep = false, cls = ""): void {
    if (!this.body) return;
    if (keep) {
      let p = this.body.querySelector<HTMLElement>("[data-facepal-status]");
      if (!p) {
        p = el("p");
        p.setAttribute("data-facepal-status", "");
        this.body.appendChild(p);
      }
      p.textContent = t(this.lang, key);
      return;
    }
    const b = this.clearBody();
    const p = el("p", cls, t(this.lang, key));
    p.setAttribute("data-facepal-status", key);
    b.appendChild(p);
  }

  /** JSON over fetch to the merchant's own server, with the same Idempotency-Key on every attempt. */
  private async send(method: string, url: string, body: string | null, key: string | null, attempts: number, timeout = 15_000): Promise<unknown> {
    let last: unknown = null;
    for (let i = 0; i < attempts; i++) {
      const ctl = new AbortController();
      const timer = setTimeout(() => ctl.abort(), timeout);
      try {
        const headers: Record<string, string> = { Accept: "application/json" };
        if (body !== null) headers["Content-Type"] = "application/json";
        if (key) headers["Idempotency-Key"] = key;
        const res = await fetch(url, { method, headers, body, credentials: "same-origin", signal: ctl.signal, cache: "no-store" });
        if (res.ok) return await res.json();
        last = new Error(String(res.status));
        if (res.status < 500 && res.status !== 429) throw last;
      } catch (e) {
        last = e;
        if (e instanceof Error && /^4\d\d$/.test(e.message) && e.message !== "429") throw e;
      } finally {
        clearTimeout(timer);
      }
      if (i + 1 < attempts) await new Promise((ok) => setTimeout(ok, 1000 * (i + 1)));
    }
    throw last;
  }
}

/** `FacePal.button("#facepal-button", {...})` as in the solution overview, with the merchant's URLs. */
export function button(target: string | Element, o: ButtonOptions): ButtonHandle {
  const node = typeof target === "string" ? document.querySelector(target) : target;
  if (!node) throw new Error("FacePal: no element " + String(target));
  if (!o || typeof o.createUrl !== "string" || typeof o.resultUrl !== "string") throw new Error("FacePal: createUrl and resultUrl are needed");
  if (!validMoney(o.amount, o.currency)) throw new Error("FacePal: amount is a decimal string like \"120.00\" and currency an ISO 4217 code");
  const flow = new Flow(node, o);
  return { destroy: () => flow.destroy() };
}
