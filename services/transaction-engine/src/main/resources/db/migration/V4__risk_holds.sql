-- Stage S (ADR-0023): the risk engine's verdict on each payment, kept for the bank's fraud
-- centre. A High payment waits in HELD until the payer's bank decides or the hold runs out
-- (next_action_at, at most 15 minutes, BR-06). Scores only: no features, FPID or face data.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS risk_score INTEGER;
ALTER TABLE payments ADD COLUMN IF NOT EXISTS risk_band VARCHAR(10);
ALTER TABLE payments ADD COLUMN IF NOT EXISTS risk_model_version VARCHAR(80);
CREATE INDEX IF NOT EXISTS payments_held ON payments (tenant_id, created_at) WHERE status = 'HELD';
