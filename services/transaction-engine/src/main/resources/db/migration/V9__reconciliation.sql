-- Reconciliation reads (ADR-0034): a bank's payments by the time they were sent, those still
-- CREDITED (not yet reconciled), and the refunds a merchant's bank sent.
CREATE INDEX IF NOT EXISTS payments_tenant_sent ON payments (tenant_id, sent_at) WHERE sent_at IS NOT NULL;
CREATE INDEX IF NOT EXISTS payments_tenant_credited ON payments (tenant_id) WHERE status = 'CREDITED';
CREATE INDEX IF NOT EXISTS refunds_merchant_tenant_created ON refunds (merchant_tenant_id, created_at);
