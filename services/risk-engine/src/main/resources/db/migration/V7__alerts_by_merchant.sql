-- ME-02 (ADR-0044): a merchant's detail lists the bank's alerts on that merchant's payments.
CREATE INDEX IF NOT EXISTS fraud_alerts_by_merchant ON fraud_alerts (tenant_id, merchant_id, priority, created_at, id);
