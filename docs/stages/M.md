# Stage M: Merchant API and checkout service

Status: Not started

Goal: Merchants and terminals can create, track and refund payments

Depends on: L

Build: Merchant API from merchant-v1.yaml : create request, result long-poll, cancel, refund; HMAC- SHA256 signed webhooks with timestamp and 5- minute window; merchant and terminal registry; merchant sandbox keys

Tasks:

- [ ] M.1 Merchant API from merchant-v1.yaml
- [ ] M.2 Result long-poll, cancel, refund
- [ ] M.3 HMAC-SHA256 webhooks with timestamp and 5-minute window
- [ ] M.4 Merchant and terminal registry, sandbox keys
- [ ] M.5 examples/webhook-receiver

Agent prompt:

```text
Read contracts/openapi/merchant-v1.yaml and docs/stages/M.md. Build services/merchant-api from the Kotlin template. Webhook signatures use HMAC-SHA256 over timestamp + body with secrets from Vault. Ship a sample receiver in examples/webhook-receiver that verifies signatures and rejects old ones.
```

Done when:

- [ ] A test merchant creates a request, receives a signed payment.final webhook and refunds it
- [ ] webhooks older than 5 minutes are rejected by the sample receiver

Human review: Backend lead

What was built and what changed from the plan:

_Filled in when the stage is done._
