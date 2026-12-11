-- The dashboard's search and stats over the payer's bank's payments (ADR-0027), newest first.
CREATE INDEX IF NOT EXISTS payments_tenant_created ON payments (tenant_id, created_at DESC, id DESC);
