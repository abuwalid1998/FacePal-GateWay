# services/notifications (red zone: crypto/ needs the security lead)

Every message that leaves FacePal (stage N, ADR-0018): pushes (FCM, APNs), webhooks to
merchants and bank connectors, and the dashboard's live stream (gateway-v1 `streamEvents`).

- `service.go`: endpoints, push targets, deliveries; `Tick` claims due deliveries (30 s lease),
  sends, retries (webhooks 10 s ... 2 h, nine attempts; pushes 1, 2, 4 s inside 15 s) and on
  failure writes `WEBHOOK_FAILED` / `PUSH_FAILED` to `facepal.notification_dlq.v1` through the
  outbox, with `MERCHANT_NOTIFIED` for merchants, in the same transaction.
- `outbound.go`: SSRF guard (https, public dialled address, no redirects); `fcm.go`, `apns.go`.
- `sse.go`, `kafka.go`: per-bank hub with a 500-event replay buffer; Kafka read from the end,
  no consumer group. `api.go`: internal API, `streamEvents`, `resendMerchantWebhook`.
- `crypto/`: webhook signature, RS256/ES256 JWTs for FCM and APNs, Vault Transit client.
- `migrations/`: embedded SQL, applied at start.

Never log or emit webhook secrets, signatures, push tokens, webhook bodies, URLs or display
lines. Secrets and tokens are stored only Transit-encrypted (key `notifications`, context =
endpoint ID or `push:<device>`). A push carries the request ID and a line without digits.

Commands: `go test ./services/notifications/...` (`FACEPAL_REQUIRE_POSTGRES=1
FACEPAL_REQUIRE_VAULT=1` to refuse skipping), `go run ./services/notifications`. Push
simulator: `sim/push`. End to end: `tests/e2e/run.sh` (`notifications_test.go`).
