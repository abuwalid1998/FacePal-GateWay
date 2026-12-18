-- The remaining dashboard reports (ADR-0050).
-- RP-07: the channel a payment came through (pos_nfc_qr, pos_push, online), passed at hand-over
-- by payment requests. Payments handed over before this, or with a channel the engine does not
-- know, have none and are reported as unknown.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS channel VARCHAR(12);
-- RP-25: who approved a refund made from the dashboard (a bank user ID, as in recalls). A
-- merchant's own refund through the merchant API has none.
ALTER TABLE refunds ADD COLUMN IF NOT EXISTS checker_sub VARCHAR(80);
