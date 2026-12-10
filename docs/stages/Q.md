# Stage Q: POS plug-in and web checkout

Status: Built, awaiting review

Goal: Shops and websites can start FacePal payments

Depends on: M, P

Build: Android POS plug-in: FacePal key, request creation, NFC NDEF presentation, dynamic QR in the PMA format with the "Quick" brand, request to phone number, result screen, slip, refund. checkout.js : button, app hand-off on phones, QR on computers, subresource integrity; target size under 30 KB

Tasks:

- [x] Q.1 POS plug-in: key, request creation, NFC NDEF, QR behind an interface
- [x] Q.2 Request to phone number, result screen, slip, refund
- [x] Q.3 checkout.js under 30 KB with SRI
- [x] Q.4 Sandbox payments from a test terminal and a test website

Agent prompt:

```text
Read docs/design/customer-journey.md Part B and docs/stages/Q.md. Build pos/ as an Android app using the terminal vendor SDK behind an interface (with an emulator implementation), and web/checkout in TypeScript with no framework. Keep the QR encoder behind an interface until the PMA specification is confirmed.
```

Done when:

- [ ] A test terminal and a test website each complete a sandbox payment with the sample bank app
- [ ] the QR passes the PMA format check once the specification is obtained

Human review: Mobile lead; the acquirer's terminal team

What was built and what changed from the plan:

Built in two parts: the POS plug-in (part 1) and checkout.js with the test website and the
sandbox runs (part 2). Decisions are in ADR-0021.

- Q.1 (`pos/`, its own Gradle build like `sdk/android`):
  - `pos/core` is plain JVM and holds every rule; `pos/app` is the Android shell.
  - The vendor's SDK sits behind `Terminal` (`NfcPresenter`, `CustomerDisplay`, `Printer`),
    bound by class name (`-Ppos.vendorTerminal`). The emulator implementation is
    `EmulatorTerminal` (JVM) and `AndroidTerminal` (HCE, the till's screen, the slip on screen).
  - NFC: a read-only NFC Forum Type 4 tag (`Type4Tag`). It holds one NDEF URI record with the
    signed link and no Android Application Record, and registers in the HCE category "other".
  - The QR: `QrEncoder` (ZXing, level M) turns the gateway's `qr_payload` into modules.
    `QrPayloadCheck` accepts only the signed link until the PMA "Quick" specification is
    confirmed.
  - The terminal proves who it is with its client certificate from the Android Keystore
    (mTLS). It creates requests for itself only.
- Q.2:
  - Request to phone number: the cashier types the number. It is normalised to E.164, sent as
    `payer_alias` with channel `pos_push`, and shown masked. It is never printed or logged.
  - Result screen: Approved, Declined, Use another method, Pending, Cancelled or Expired.
    - One Idempotency-Key per sale covers every retry.
    - The till checks the amount, the link and the QR before showing anything, and cancels
      the request if one fails.
    - A cashier's cancel that loses the race to an approval shows the approval.
    - Pending becomes the result after 60 seconds, so the screen never spins.
  - Slips: 32 columns, English or Arabic. They carry the shop, terminal, local time, amount,
    result, order, request ID, payment ID and iBURAQ reference. They never carry the
    customer's number, account or name.
  - Refunds: `RefundDesk`, one key per confirmed refund, with its own slip.
- Q.3 (`web/checkout`):
  - TypeScript with no framework or runtime dependency. 15.9 KB minified (7.0 KB gzip); the
    build fails at 30 KB.
  - The sha384 SRI hash is in `dist/checkout.js.sri` and `dist/manifest.json`. Each version has
    an immutable path, `/checkout/<version>/checkout.js`.
  - `dist/` is committed, and `npm run check` proves it is what the sources build.
  - `FacePal.button(selector, {createUrl, resultUrl, cancelUrl, orderId, amount, currency, ...})`
    keeps the solution overview's shape. The merchant's own server makes the merchant-v1 calls,
    so no credential reaches the browser. The design snippet's `merchantId` is not needed: the
    credential names the merchant.
  - Phones get "Open bank app" (App Links / Universal Links) with a QR fallback; computers get
    the QR. The QR comes from its own encoder (byte mode, level M, versions 1 to 40), and every
    version is decoded back by jsQR.
  - Shadow DOM with constructable stylesheets: it works under `script-src 'self';
    style-src 'self'`. English and Arabic (RTL). Nothing is stored.
- Q.4:
  - The test terminal is `pos/test-terminal`: the POS core on the command line, with JSON
    events. Its tag is read back with real Type 4 commands, as a phone reads it.
  - The test website is `examples/checkout-shop`:
    - the order's amount comes from the server;
    - the browser's key is namespaced per order;
    - the page follows only its own requests;
    - an order is paid only by a signed webhook for its amount.
  - `tests/e2e/pos_checkout_test.go` runs both against the whole local stack. In each, the
    simulated bank app (the e2e phone that signs as the SDK does) approves:
    - the link it read from the terminal's tag;
    - the link it decoded from the QR on the shop's page in Chromium.

    The till's payment is then refunded from the test terminal.
  - Merchant-api gained `POST /internal/v1/sandbox/terminals/{terminalId}/certificates`
    (in-cell, sandbox banks only) to register a test terminal. The terminal mTLS path had no
    test until now.
- Fixed on the way:
  - The Android SDK and sample app used `Theme.DeviceDefault.DayNight`, which needs API 29,
    with minSdk 28. A values-v29 style now picks it, with a light theme below. Android lint
    found this on the POS app.
  - The e2e stack used `LINK_BASE=http://127.0.0.1:...`. It now uses the sandbox link host,
    which the till and checkout.js require.
- Checks run: POS core 33 tests, ktlint, Android lint (no findings), app and test APKs built;
  merchant-api 11 tests; checkout.js typecheck, 11 unit tests, 7 Chromium tests, build check;
  shop 6 Go tests; end to end: `tests/e2e/run.sh` passes, 9 tests in 34 s, including TestTestTerminalSandboxPayment and TestTestWebsiteSandboxPayment.
- Open:
  - The QR's PMA format check waits for the specification (done-when 2). The payload format
    and its check will change on the till and in checkout.js together.
  - Request to phone, server side: the till sends `payer_alias`, but FacePal does not yet push
    to the customer's bank app (ADR-0018 follow-up). Matching a number to a device needs an
    alias directory, and its owner is not decided: a lookup at the customer's bank through the
    connector, or aliases held by FacePal. This needs a decision with data protection before
    it is built.
  - "With the sample bank app": the e2e phone signs exactly as the SDK does. The Android sample
    app itself still needs a device or emulator (stage P's open item), and so does the POS
    app's instrumented test.
  - A vendor terminal binding (printer, the vendor's NFC call) comes from the acquirer's
    terminal team.
