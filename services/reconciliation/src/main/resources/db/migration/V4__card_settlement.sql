-- ADR-0078: a card run beside the bank run of the same day. An acquirer that is late must not
-- hold up the iBURAQ match, so each rail has its own run, attempts and breaks.
ALTER TABLE recon_runs ADD COLUMN IF NOT EXISTS rail VARCHAR(8) NOT NULL DEFAULT 'bank';
ALTER TABLE recon_runs DROP CONSTRAINT IF EXISTS recon_runs_one;
CREATE UNIQUE INDEX IF NOT EXISTS recon_runs_one_per_rail ON recon_runs (tenant_id, business_date, rail);
