# Stage M: Merchant API and checkout service

Status: Built, awaiting review

Goal: Merchants and terminals can create, track and refund payments

Depends on: L

Build: Merchant API from merchant-v1.yaml : create request, result long-poll, cancel, refund; HMAC- SHA256 signed webhooks with timestamp and 5- minute window; merchant and terminal registry; merchant sandbox keys

Tasks:

- [x] M.1 Merchant API from merchant-v1.yaml
- [x] M.2 Result long-poll, cancel, refund
- [x] M.3 HMAC-SHA256 webhooks with timestamp and 5-minute window
- [x] M.4 Merchant and terminal registry, sandbox keys
- [x] M.5 examples/webhook-receiver

Agent prompt:

```text
Read contracts/openapi/merchant-v1.yaml and docs/stages/M.md. Build services/merchant-api from the Kotlin template. Webhook signatures use HMAC-SHA256 over timestamp + body with secrets from Vault. Ship a sample receiver in examples/webhook-receiver that verifies signatures and rejects old ones.
```

Done when:

- [x] A test merchant creates a request, receives a signed payment.final webhook and refunds it
  (signed `merchant.credited`: payment.final needs reconciliation, stage V; see below)
- [x] webhooks older than 5 minutes are rejected by the sample receiver

Human review: Backend lead; security lead for the red zones (merchant-api crypto/, cell-router,
contracts, transaction-engine, platform/security)

What was built and what changed from the plan:

- `services/merchant-api` (from the Kotlin template): merchant and terminal registry, merchant-v1
  endpoints, the engine's payment facts, webhooks, sandbox keys. 14 tests (PostgreSQL and Vault).
- M.1: create goes to payment-request for the registered merchant and one of its active
  terminals; a terminal's certificate may create only for itself (403 `TERMINAL_MISMATCH`). Every merchant Idempotency-Key is scoped
  by merchant before it reaches another service.
- M.2: long-poll `GET .../result?wait=0..30` answers as soon as a fact for the request commits
  (virtual threads, one-second database re-check across replicas); cancel goes to
  payment-request; refunds go to the transaction engine (`POST /internal/v1/refunds`), which
  instructs the bank with `original_end_to_end_id`. Partial refunds; REFUNDED once refunds
  equal the amount; over-refund refused (422), refund of a payment that is not credited refused
  (409). The bank simulator now refunds through iBURAQ.
- M.3: `FacePal-Signature: t=..,v1=..` (HMAC-SHA256 over `t + "." + body`), signed at each
  send; retries 10 s to 2 h, nine attempts, then FAILED and a `MERCHANT_NOTIFIED` event. The
  secret is `whsec_` + 256 bits, Transit-encrypted. Webhook URLs must be public HTTPS (checked
  when set and before each send; no redirects); the chart's new `allowInternetHttps` opens only
  public 443.
- M.4: merchants and terminals seeded from `sim/seed/data/merchants.yaml` in the sandbox;
  `POST /internal/v1/sandbox/merchants/{id}/keys` registers the OAuth client
  `mer.<bank>.<merchant>` and a webhook secret, shown once. The cell router maps `mer.` clients
  to their bank with the new caller class `merchant` (merchant-v1 only).
- M.5: `examples/webhook-receiver` (Go): constant-time signature check, five-minute window,
  64 KiB body limit, act once per event id, 5xx when storing fails so FacePal retries.
- Proof: `tests/e2e/merchant_test.go` issues sandbox keys, creates 87.50 ILS through
  merchant-v1, a scripted phone approves, the long-poll and a `merchant.credited` webhook
  (verified by the example receiver's code: Kotlin signs, Go checks) agree, then a full refund
  returns both balances to where they were and a further refund is refused.
- The engine pushes a fact for every transition and new refund to the merchant API
  (`merchant_notifications`, written in the transition's transaction, retried until accepted).
- Changed from the plan (ADR-0017): the proof shows `merchant.credited`, not `payment.final`,
  because payments reach FINAL only through reconciliation (stage V); `refund_id` added to
  WebhookEvent and the error responses the service gives added to merchant-v1 (backward
  compatible); webhook delivery stays in the merchant API until stage N.
- Fixed on the way: two cell-router lint findings in `jwt.go` (unchecked `Body.Close`, an
  embedded-field selector).
- Open: the IdP does not yet register `mer.` clients (sandbox keys give the client ID and the
  webhook secret, not an OAuth client secret); facts and refunds across cells (a merchant's
  bank and the payer's bank in different cells); merchant onboarding beyond the sandbox seed.
