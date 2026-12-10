# ADR-0021: POS plug-in and web checkout

- Status: proposed (mobile lead; the acquirer's terminal team reviews the POS plug-in)
- Date: 2026-12-10
- Deciders: mobile lead, solution architect, security lead
- Stage: Q

## Context
Stage Q gives shops and websites a way to start FacePal payments (docs/stages/Q.md). The
merchant API (stage M, merchant-v1) already creates requests. Each request comes back with a
signed link, `qr_payload` and `ndef_uri`. The API also offers long-polling for results,
cancellation and refunds. The stage prompt asks for three things:
- `pos/` as an Android app, with the terminal vendor's SDK behind an interface and an emulator
  implementation;
- `web/checkout` in TypeScript with no framework, under 30 KB, with subresource integrity;
- the QR encoder behind an interface until the PMA "Quick" specification is confirmed.

Several choices were left open:
- how a terminal presents the link over NFC;
- how a terminal and a web page prove who they are;
- how a web page learns the result without merchant credentials;
- where the checkout file is served from, given that its hash is pinned.

## Options considered
1. NFC presentation: (a) the vendor's own "show NDEF" call where the reader has one; (b) host
   card emulation of an NFC Forum Type 4 tag answered by our own code; (c) both, behind
   `NfcPresenter`.
2. POS logic: (a) in the Android app; (b) in a plain-JVM core with the app as a thin shell.
3. The terminal's identity: (a) an OAuth client secret on the terminal; (b) a client certificate
   (mTLS) whose key is in the terminal's key store, which the cell router already maps to
   `X-FacePal-Caller: mtls`.
4. Where the browser gets its request and result: (a) checkout.js calls the merchant API with a
   publishable key; (b) checkout.js calls two URLs on the merchant's own server, which calls the
   merchant API with its credentials.
5. The browser's QR encoder: (a) a bundled library; (b) our own encoder behind `QrEncoder`.
6. Phone or computer: (a) user-agent sniffing only; (b) User-Agent Client Hints `mobile`, else
   the user agent, plus a coarse pointer.
7. The CDN path: (a) one moving `/v1/checkout.js`, as the solution overview's snippet shows;
   (b) immutable versioned files, `/checkout/<version>/checkout.js`, each with its own published
   SRI hash.

## Decision
1. **(c)**. `NfcPresenter` is the vendor seam. The emulator terminal and the Android app use
   our `Type4Tag`, which is read-only:
   - it answers SELECT of the NDEF application, the capability container and the NDEF file,
     and READ BINARY;
   - it refuses writes;
   - it registers in the HCE category "other", so it is never mistaken for a payment card.

   The tag holds one URI record with the signed link and no Android Application Record. Each
   bank's app claims the link host, so the tag never names an app.
2. **(b)**. `pos/core` holds the sale, the result mapping, the tag, the QR, the slip, refunds and
   the merchant API client, all unit-tested without a device. `pos/app` adds Android screens,
   HCE and the Keystore-held client certificate. `pos/test-terminal` runs the same core on the
   command line for Q.4 and `make e2e`.
3. **(b)**, the client certificate (mTLS). A terminal may create requests only for itself
   (`TERMINAL_MISMATCH`, stage M). There is no secret on the till to copy.
   - Production terminals are registered by the acquirer's terminal management.
   - For sandbox test terminals, merchant-api gains
     `POST /internal/v1/sandbox/terminals/{terminalId}/certificates`. It is in-cell only, takes
     sandbox banks only, and refuses a subject that already belongs to another terminal. It is
     not part of merchant-v1, so `contracts/` does not change.
4. **(b)**. No merchant credential ever reaches a browser. The merchant's server owns the
   amount, so a shopper who edits the page cannot change the price. The design's
   `FacePal.button(selector, {...})` keeps its shape, with these differences:
   - It takes `createUrl` and `resultUrl` instead of `merchantId`. The merchant is known from
     its credentials, and merchant-v1 never takes a merchant ID.
   - `amount` and `currency` are what the button shows. checkout.js refuses a request whose
     amount differs.
   - The browser sends an `Idempotency-Key` to `createUrl`, made once per button press and
     reused on retry. The merchant's server passes it on.
   - Goods ship on the signed webhook only, never on `onComplete`.
5. **(b)**. The encoder writes byte mode with error correction M, versions 1 to 40 and the
   best of the eight masks. Its tests decode every symbol with an independent decoder (jsQR).
   - This keeps the file under the 30 KB budget.
   - The QR text is still the gateway's `qr_payload`, used as given. Both the till
     (`QrPayloadCheck`) and the browser accept only the signed link until the PMA
     specification is obtained.
6. **(b)**. Phones get a hand-off to the signed link, which opens the bank app through App
   Links or Universal Links. Computers get the QR. Both show the amount and the time left, and
   a phone can always choose to show the QR instead.
7. **(b)**. With SRI, a file that changes under a fixed URL breaks every page that pins it.
   `/checkout/<version>/checkout.js` never changes. The release publishes its sha384 hash in
   `dist/checkout.js.sri` and `dist/manifest.json`.

## Consequences
- The till never trusts the API answer blindly. Before it presents anything, it checks:
  - the amount is the one the cashier typed;
  - the link is https on a FacePal link host, for the request it just created, and carries a
    compact JWS;
  - the QR text is that link.

  If any check fails, the till cancels the request and shows "Use another method".
- The result screen always ends in Approved, Declined, Use another method, Pending, Cancelled
  or Expired:
  - one Idempotency-Key per sale covers every retry;
  - a cashier's cancel that loses the race to an approval shows the approval;
  - Pending becomes the result after 60 seconds, so the screen never spins.
- Slips print the shop, the amount, the result, the request ID, the payment ID and the iBURAQ
  reference, in English or Arabic. They never print the customer's number, account or name.
- A request to a phone number carries the number to FacePal as `payer_alias`. The till shows
  it masked, and it is never printed or logged.
- checkout.js does the following:
  - runs in a shadow root with constructable stylesheets, so it needs no inline styles or
    scripts and works under a strict content security policy;
  - stores nothing in cookies or local storage;
  - calls only the merchant's two URLs;
  - hands off only to FacePal link hosts.
- The build fails if `checkout.js` reaches 30 KB.
- Open: when the PMA "Quick" specification arrives, the QR payload format and its check
  change on both sides together. A new `QrPayloadCheck` and the same check in checkout.js will
  make "the QR passes the PMA format check" (Q.md) a test.
