# Stage N: Notification service

Status: Built, awaiting review

Goal: Every message that leaves FacePal goes through one service

Depends on: H, L

Build: Go service for push through FCM and APNs (wake- up with request ID only), webhooks to merchants and bank connectors, server-sent events for the dashboard; retries with back-off; delivery records

Tasks:

- [x] N.1 Push through FCM and APNs (request ID and display string only)
- [x] N.2 Webhooks to merchants and bank connectors
- [x] N.3 SSE for the dashboard
- [x] N.4 Retries with back-off, dead-letter topic, delivery records

Agent prompt:

```text
Read docs/stages/N.md and contracts/events/. Build services/notifications in Go. Push payloads carry only the request ID and a display string, never amounts or account data. Add retry with exponential back-off, a dead-letter topic and an SSE endpoint for the dashboard.
```

Done when:

- [x] A push reaches a test phone within 2 seconds in sandbox
- [x] a failed webhook retries and lands in the dead-letter topic after the last attempt

Human review: Backend lead

What was built and what changed from the plan:

- `services/notifications` (Go, from the Go template): PostgreSQL / YugabyteDB through pgx with
  embedded migrations, outbox and idempotency tables; Vault Transit for secrets and tokens;
  FCM and APNs clients; the SSE hub and its Kafka feed. 19 tests (real PostgreSQL and Vault),
  plus `sim/push`, an FCM and APNs simulator that checks the provider credentials and refuses a
  push carrying anything but the request ID and a display line.
- N.1: `PUT /internal/v1/push-targets/{dev_...}` registers an FCM or APNs token (Transit,
  context `push:<device>`); `POST /internal/v1/pushes` sends `request_id` and a display line.
  A line with digits in it is refused (400 `DISPLAY_NOT_ALLOWED`). Retries after 1, 2 and 4 s
  inside 15 s, then FAILED; an unregistered token removes the target. FCM HTTP v1 (RS256
  assertion, cached token, one refresh on 401); APNs over HTTP/2 (ES256 provider token,
  renewed every 50 minutes).
- N.2: `PUT /internal/v1/endpoints/{merchant:<id>|bank:<tenant>}` registers a URL and its
  secret; `POST /internal/v1/webhooks` delivers, signed as in ADR-0017 at each attempt. The
  merchant API now only hands events over (retried until accepted) and registers the endpoint
  when it issues sandbox keys; it no longer stores secrets or reaches the internet. SSRF guard:
  https only, the dialled address must be public, no redirects.
- N.3: gateway-v1 `streamEvents` (`GET /v1/events/stream`) for the caller's bank: Kafka topics
  read from the end by every replica, a 500-event replay buffer per bank (`Last-Event-ID`,
  `event: reset` when too old), heartbeat every 10 s, responses end after 25 s, slow
  subscribers dropped. gateway-v1 `resendMerchantWebhook` copies the latest merchant webhook of
  a payment as a new delivery. The cell router sends both operations to `notifications`.
- N.4: one delivery record per event and target (`GET /internal/v1/deliveries/{id}`); webhook
  retries 10 s to 2 h, nine attempts; then FAILED, a `WEBHOOK_FAILED` (or `PUSH_FAILED`) event on
  the new `facepal.notification_dlq.v1` topic and, for merchants, `MERCHANT_NOTIFIED`, both in
  the transaction that records the failure. A 30 s lease lets replicas share the work.
- Proof: `tests/e2e/notifications_test.go` registers an Android and an iPhone test phone and
  sends each an approval push: both reach the push simulator's inbox in milliseconds (the bar is
  2 s) with only the request ID and the line; a line with an amount is refused. The stage M
  checkout now gets its signed webhook from the notification service.
  `TestAFailingWebhookIsRetriedThenDeadLettered` runs a webhook to a failing receiver through
  all nine attempts and checks the dead-letter event against `notification_dlq.avsc`.
- Changed from the plan (ADR-0018): PostgreSQL instead of Redis for delivery state; services
  hand events over by HTTP instead of the notification service consuming Kafka; the webhook
  secret moved from the merchant API to the notification service, so sandbox merchants issue
  keys again; the outbox connector now pins string converters. The SSE stream is tested
  against the hub and record decoding, not a broker (the in-memory broker needs Go 1.26; the
  e2e run has no Kafka).
- Fixed on the way: the cell router's owners.yaml listed `receivePaymentEvent`, an outbound
  webhook the router never serves; the router now refuses entries the contract does not have.
- Open: the phone registers its own push token in stage P; payment-request asks for pushes
  (`pos_push`, alias → device) in stage Q; bank connectors and the dashboard register `bank:`
  endpoints in stages S/U.
