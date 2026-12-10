# checkout.js

The FacePal button for any website (stage Q, ADR-0021). It is TypeScript with no framework,
15.9 KB minified (the budget is 30 KB), and is loaded with subresource integrity.

## Add the button
```html
<script src="https://cdn.facepal.example/checkout/1.0.0/checkout.js"
        integrity="sha384-…from dist/checkout.js.sri…"
        crossorigin="anonymous"></script>
<div id="facepal-button"></div>
<script src="/your-page.js"></script>
```
```js
FacePal.button("#facepal-button", {
  createUrl: "/api/facepal/requests",        // your server
  resultUrl: "/api/facepal/result",          // your server
  cancelUrl: "/api/facepal/cancellations",   // optional, your server
  orderId: "ORD-2026-0001",
  amount: "120.00",                          // a decimal string, never a number
  currency: "ILS",
  environment: "sandbox",                    // or "production"
  onComplete: (r) => { /* show "confirming"; ship only on the signed webhook */ },
});
```

Your server does the FacePal calls with your merchant-v1 credentials. No credential ever reaches
the browser.

| Your endpoint | checkout.js sends | Your server does | It answers |
|---|---|---|---|
| `createUrl` | `POST {order_id, amount, currency}` with an `Idempotency-Key` | Looks up the order. Calls `POST /v1/payment-requests` with the order's own amount, `order_reference` and the key, namespaced by order | merchant-v1 `PaymentRequest`, unchanged |
| `resultUrl` | `GET ?request_id=rq_…` | Checks the request is one of its own. Calls `GET /v1/payment-requests/{id}/result?wait=25` | merchant-v1 `PaymentResult`, unchanged |
| `cancelUrl` | `POST {request_id}` with an `Idempotency-Key` | Calls `POST /v1/payment-requests/{id}/cancellations` | merchant-v1 `PaymentResult` |

Mark the order paid only when your server receives FacePal's signed `merchant.credited` or
`payment.final` webhook. Never mark it paid on `onComplete` alone. `examples/checkout-shop` is a
complete sandbox shop that does all of this.

## What it does
- Before it shows anything, it checks three things. If any check fails, it cancels the request
  and offers another way to pay.
  - The request's amount is the one on the button.
  - The link is https, on this environment's FacePal link host, for this request, and carries
    a compact JWS.
  - The QR text is that link.
- Phones get an "Open bank app" link. The bank app claims the link host through App Links or
  Universal Links. A "Show QR code instead" fallback is always offered.
- Computers get the QR, drawn by its own encoder (`src/qr.ts`, behind `QrEncoder`).
- It runs in a shadow root with constructable stylesheets. It works under
  `script-src 'self'; style-src 'self'`, and needs no inline script or style.
- It is in English and Arabic (right to left). It stores nothing in cookies or storage.

## Develop
```bash
npm ci
npm run typecheck && npm test        # QR decoded by jsQR for versions 1-40, rules, words
npm run build                        # dist/checkout.js, dist/checkout.js.sri, dist/manifest.json
npm run check                        # dist/ is what the sources build, under 30 KB
npm run test:browser                 # Chromium: strict CSP, SRI, QR on screen, phone hand-off
```
`dist/` is committed so the published hash is reviewed with the change. Each release is a new
immutable path, `/checkout/<version>/checkout.js`. A published file is never replaced.
