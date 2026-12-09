# ADR-0018: Notification service: one way out for pushes, webhooks and the live stream

- Status: proposed (solution architect and security lead: red zone)
- Date: 2026-12-09
- Deciders: solution architect, security lead, backend lead
- Stage: N

## Context
Stage N asks for one service through which every message leaves FacePal: pushes that wake the
bank app (FCM, APNs), webhooks to merchants and to bank connectors, and the dashboard's live
stream (gateway-v1 `streamEvents`), with retries, a dead-letter topic and delivery records.
Stage M left merchant webhooks inside the merchant API (ADR-0017), which therefore held the
webhook secrets. The tech stack lists Kafka and Redis for this layer; no dead-letter topic
existed in contracts/events; no one owned gateway-v1 `streamEvents` or `resendMerchantWebhook`.

## Options considered
1. Delivery state: (a) Redis lists and sorted sets; (b) PostgreSQL / YugabyteDB, the same
   outbox and idempotency patterns as the Kotlin services (ADR-0013).
2. How events reach the service: (a) it consumes Kafka topics and decides what to send;
   (b) the service that knows the fact hands it over on an internal HTTP API with the event ID
   as Idempotency-Key, retrying until accepted.
3. Who holds webhook secrets: (a) each caller (merchant API, connector) and signs; (b) the
   notification service only, Transit-encrypted, registered with the endpoint.
4. The live stream: (a) a consumer group per replica with offsets; (b) every replica reads the
   event topics from their end with no group and keeps a small per-bank replay buffer.

## Decision
1b. Deliveries are durable, transactional and few (one per event per target); a lost Redis
   entry would be a lost webhook. Tables `endpoints`, `push_targets`, `deliveries`,
   `idempotency_keys` and `outbox`, migrated at start. Workers claim due rows with
   `FOR UPDATE SKIP LOCKED` and a 30 s lease, so replicas share the work and a dead replica's
   claims come back. Redis is not used. This departs from the tech stack's list for this layer.
2b. `POST /internal/v1/webhooks` {id, endpoint, type, payment_id, body} and
   `POST /internal/v1/pushes` {id, device_id, request_id, display}, answered 202 with a
   delivery ID; one delivery per (channel, event ID, target), so a repeat returns the first
   delivery and a repeat with another body is 409 `EVENT_CONFLICT`. The merchant API keeps a
   hand-off queue (`webhook_deliveries`: PENDING → HANDED_OFF, or REFUSED on 400/404/409),
   retried 1 s × 2ⁿ up to 5 minutes and never dropped. A Kafka consumer would need a second
   copy of every rule that turns a fact into a webhook.
3b. `PUT /internal/v1/endpoints/{merchant:<id>|bank:<tenant>}` {tenant_id, url, secret}.
   Secrets are encrypted with `transit/keys/notifications` (derived, context = endpoint ID);
   push tokens with the same key, context `push:<device>`. The merchant API generates the secret
   for sandbox keys, registers it inside its transaction (if the notification service refuses
   or is away, nothing is kept and the same Idempotency-Key can be retried), shows it once and
   keeps nothing: `merchants.webhook_secret_enc` is dropped, and with it the merchant API's
   Transit key, Vault token and internet egress. An endpoint belongs to one bank; a PUT from
   another bank is 409.
4b. `GET /v1/events/stream` (SSE) for the bank in `X-FacePal-Tenant`. Each replica reads
   payment, approval, bank, iBURAQ, merchant, exception, recall/refund and fraud topics from
   the end (franz-go, no consumer group: every replica must see every event) and keeps the last
   500 events per bank. `Last-Event-ID` replays from the buffer; an ID no longer there sends
   `event: reset` so the dashboard reloads its lists. A heartbeat comment every 10 s; each
   response ends after 25 s, under the edge's 35 s timeout, and the browser reconnects with
   `Last-Event-ID`. A subscriber that cannot keep up is dropped, never slows the others.

Also decided:
- Push payload: `request_id` and a display line only. A display line with two or more digits
  in a row (any script, with separators) is refused with 400 `DISPLAY_NOT_ALLOWED`: amounts
  never travel through Google or Apple. FCM HTTP v1 with a service-account assertion (RS256)
  exchanged for an access token, cached, refreshed once on 401. APNs over HTTP/2 with an ES256
  provider token renewed every 50 minutes, refreshed once on `ExpiredProviderToken`.
- Push retries: after 1 s, 2 s and 4 s, inside a 15 s window; after that the POS has fallen back
  to tap or QR (customer journey), so the delivery is FAILED. An unregistered token deletes the
  push target and fails at once.
- Webhook retries keep ADR-0017's schedule (10 s ... 2 h, nine attempts) and signature
  (`FacePal-Signature: t=..,v1=..`, signed at each send). Bank-connector endpoints (`bank:`)
  take event types shaped like `bank.payment_status`; merchant endpoints only merchant-v1's
  types. A body is at most 64 KiB.
- SSRF: https only, no user information, and the address actually dialled must be public
  (checked in the dialer's `Control` hook after DNS, so a name that changes between check and
  connect is caught); no redirects. `WEBHOOKS_ALLOW_LOCAL=true` lifts this for local runs only.
- Dead letters: `facepal.notification_dlq.v1` (`contracts/events/notification_dlq.avsc`, key =
  endpoint or device ID), types `WEBHOOK_FAILED` and `PUSH_FAILED`, written through the outbox
  in the transaction that marks the delivery FAILED. They carry IDs, counts and a reason code,
  never the body, URL, secret, token or display line. `MERCHANT_NOTIFIED` (facepal.merchant.v1)
  now comes from here, in the same transaction.
- gateway-v1 `streamEvents` and `resendMerchantWebhook` are owned by `notifications` in the
  cell router's owners.yaml. A resend copies the latest merchant webhook of the payment as a new
  delivery; 409 `DELIVERY_IN_PROGRESS` while one is pending. The router now refuses an
  owners.yaml entry that names an operation the contract does not have (it found the outbound
  `receivePaymentEvent`, removed).
- The outbox connector template pins `StringConverter` for key and value: events are the JSON
  text written to the outbox, whatever the Connect cluster's default converter is. The stream
  also accepts a JSON string wrapping the event.
- Delivery records: `GET /internal/v1/deliveries/{id}` (status, attempts, last status and
  reason, never the body).

## Consequences
- Sandbox merchants must issue sandbox keys again after this change: their stored secrets are
  dropped by the merchant API's V3 migration and the notification service never had them.
- The merchant API now depends on the notification service to issue keys (503
  `NOTIFICATIONS_UNAVAILABLE` while it is away) and to deliver; facts wait in its queue.
- Each replica of the notification service holds a Kafka connection per topic set and up to 500
  events per bank in memory; a replica started after an event cannot replay it.
- The Kafka adapter is tested through the record decoding and the hub, not against a broker:
  the in-memory broker (kfake) needs Go 1.26 and the CI runs Go 1.24, and the local stack needs
  Docker. The e2e run has no Kafka.

## Follow-ups
- Stage P (SDK): the phone registers its push token. The FPID vault has no lookup by device
  yet, so `PUT /internal/v1/push-targets/{device}` is called by tests only.
- Stage Q (POS): payment-request asks for the push when the cashier picks `pos_push`, which
  needs alias → device resolution; payment-request is not yet allowed to call this service.
- Stage S/U: bank connectors and the dashboard register `bank:` endpoints.
- A Kafka test against a real broker once the CI has one.
