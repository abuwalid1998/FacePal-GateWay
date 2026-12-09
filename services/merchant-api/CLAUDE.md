# services/merchant-api (red zone: crypto/ needs the security lead)

merchant-v1 for merchants' servers and terminals (stage M, ADR-0017). The cell router has
checked the credential; `registry/Registry.kt` turns `X-FacePal-Client` into a merchant (and
terminal, for mTLS) of the bank in `X-FacePal-Tenant`.

- `payments/MerchantPayments.kt`: create (via payment-request), long-poll result, cancel, refund
  (via the transaction engine), and the engine's facts (`POST /internal/v1/payment-events`),
  applied once per fact ID and only to a newer `seq`.
- `webhooks/Webhooks.kt`: one delivery per event, signed at send time, retried 10 s to 2 h, nine
  attempts; FAILED after that. `HttpWebhookSender` refuses non-HTTPS and private addresses.
- `crypto/WebhookSignature.kt`: `t=<unix>,v1=<hex HMAC-SHA256>`, five-minute window.
- `api/SandboxController.kt`: sandbox keys for merchants of synthetic banks, shown once.

Never log webhook secrets, signatures, client secrets or account references. The webhook secret
is stored only Transit-encrypted (key `merchant-api`, context = merchant ID).

Commands: `./gradlew :services:merchant-api:test` (needs PostgreSQL and Vault, see
libs/crypto-kit test fixtures), `:bootRun`. End to end: `tests/e2e/run.sh` (`merchant_test.go`).
