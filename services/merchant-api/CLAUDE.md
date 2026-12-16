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
- `dashboard/MerchantDirectory.kt` and `api/GatewayMerchantController.kt` (ADR-0044): the bank
  dashboard's Merchants under `/internal/gateway/v1/merchants`, reached only through gateway-api
  (the cell router never routes `/internal`), for the merchants of the bank in `X-FacePal-Tenant`.
  The list and detail carry the category code, fee plan, onboarding date and the account's last
  four characters (`…0001`), never the IBAN; the detail adds the last 30 days' counts by status,
  the last 20 refunds (`merchant_refunds`, from REFUND_CREATED facts) and the suspensions.
  Suspending (Idempotency-Key) and reinstating need a checker who is not the maker. A suspension
  sets `merchants.status` SUSPENDED, so `caller()` refuses the merchant's next call, and cancels
  its waiting requests at the payment request service (`payment.cancelled`); what cannot be
  cancelled then is retried by the worker's sweep. Approved payments run to their end.
- `api/SandboxController.kt`: sandbox keys for merchants of synthetic banks, shown once; the
  webhook secret is registered at the notification service and not kept here.

Never log webhook secrets, client secrets or account references, and never keep or return an IBAN.

Commands: `./gradlew :services:merchant-api:test` (needs PostgreSQL), `:bootRun`. End to end:
`tests/e2e/run.sh` (`merchant_test.go`).
