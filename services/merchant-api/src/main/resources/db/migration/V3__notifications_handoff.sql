-- Stage N (ADR-0018): the notification service holds webhook endpoints and secrets and delivers.
-- This service only hands events over. webhook_deliveries.status is now
--   PENDING     not yet accepted by the notification service (retried, never given up)
--   HANDED_OFF  accepted; delivery, retries and dead-lettering are the notification service's
--   REFUSED     refused (400/404/409): a bug or an endpoint registered before stage N; logged
-- Rows DELIVERED or FAILED before stage N keep their status.
ALTER TABLE merchants DROP COLUMN webhook_secret_enc;
