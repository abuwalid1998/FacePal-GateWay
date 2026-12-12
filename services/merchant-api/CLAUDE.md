# services/merchant-api

merchant-v1 for merchants' servers and terminals (stage M, ADR-0017). The cell router has
checked the credential; `registry/Registry.kt` turns `X-FacePal-Client` into a merchant (and
terminal, for mTLS) of the bank in `X-FacePal-Tenant`.

- `payments/MerchantPayments.kt`: create (via payment-request), long-poll result, cancel, refund
  (via the transaction engine), and the engine's facts (`POST /internal/v1/payment-events`),
  applied once per fact ID and only to a newer `seq`. FINAL facts carry FacePal's fee, which the
  `payment.final` webhook passes on (ADR-0036).
- `webhooks/Webhooks.kt`: one event per fact, handed to the notification service (ADR-0018)
  with the event ID as Idempotency-Key, retried until accepted. The notification service signs,
  delivers, retries and dead-letters; it holds the endpoint and the secret.
- `api/SandboxController.kt`: sandbox keys for merchants of synthetic banks, shown once; the
  webhook secret is registered at the notification service and not kept here.

Never log webhook secrets, client secrets or account references.

Commands: `./gradlew :services:merchant-api:test` (needs PostgreSQL), `:bootRun`. End to end:
`tests/e2e/run.sh` (`merchant_test.go`).
