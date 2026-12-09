# Stage Q: POS plug-in and web checkout

Status: Not started

Goal: Shops and websites can start FacePal payments

Depends on: M, P

Build: Android POS plug-in: FacePal key, request creation, NFC NDEF presentation, dynamic QR in the PMA format with the "Quick" brand, request to phone number, result screen, slip, refund. checkout.js : button, app hand-off on phones, QR on computers, subresource integrity; target size under 30 KB

Tasks:

- [ ] Q.1 POS plug-in: key, request creation, NFC NDEF, QR behind an interface
- [ ] Q.2 Request to phone number, result screen, slip, refund
- [ ] Q.3 checkout.js under 30 KB with SRI
- [ ] Q.4 Sandbox payments from a test terminal and a test website

Agent prompt:

```text
Read docs/design/customer-journey.md Part B and docs/stages/Q.md. Build pos/ as an Android app using the terminal vendor SDK behind an interface (with an emulator implementation), and web/checkout in TypeScript with no framework. Keep the QR encoder behind an interface until the PMA specification is confirmed.
```

Done when:

- [ ] A test terminal and a test website each complete a sandbox payment with the sample bank app
- [ ] the QR passes the PMA format check once the specification is obtained

Human review: Mobile lead; the acquirer's terminal team

What was built and what changed from the plan:

_Filled in when the stage is done._
