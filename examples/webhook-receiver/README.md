# Webhook receiver example

A minimal merchant endpoint for FacePal webhooks (merchant-v1 `receivePaymentEvent`, ADR-0017).
Copy the checks; they are the part that matters.

1. Read the raw body (at most 64 KiB) and check `FacePal-Signature` **before** parsing it:
   `t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`, compared in constant time.
2. Refuse signatures more than five minutes from your clock. The time is inside the MAC, so an
   old delivery cannot be replayed with a fresh time.
3. Act once per event `id`. FacePal retries for about four hours (10 s, 30 s, 1 m, 5 m, 15 m,
   30 m, 1 h, 2 h), so duplicates arrive. Store the id in the same transaction as the effect.
4. Answer 2xx only after the event is stored. Any other answer, or no answer within 10 s, is retried.
5. Amounts are decimal strings with an ISO 4217 currency. Never parse them into floats.

Events: `merchant.credited` (the money is in your account: hand over the goods),
`payment.final` (reconciled; arrives after stage V), `bank.rejected`, `iburaq.rejected`,
`payment.cancelled`, `payment.expired`, `refund.created` (`refund_id`; `amount` is the refund's).

Run it with the secret from your sandbox keys:

    FACEPAL_WEBHOOK_SECRET=whsec_... ADDR=:8080 go run ./examples/webhook-receiver

Tests: `go test ./examples/webhook-receiver/...`
