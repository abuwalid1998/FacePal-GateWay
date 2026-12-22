-- Accounts on a watchlist (FD-07, ADR-0079): a fingerprint of the bank's reference, never the
-- reference. An alert it raised keeps the fingerprint, for RP-18's hits.
ALTER TABLE fraud_watchlist DROP CONSTRAINT IF EXISTS fraud_watchlist_kind_check;
ALTER TABLE fraud_watchlist ADD CONSTRAINT fraud_watchlist_kind_check CHECK (kind IN ('device', 'fpid', 'merchant', 'account'));
ALTER TABLE fraud_watchlist_removed DROP CONSTRAINT IF EXISTS fraud_watchlist_removed_kind_check;
ALTER TABLE fraud_watchlist_removed ADD CONSTRAINT fraud_watchlist_removed_kind_check
    CHECK (kind IN ('device', 'fpid', 'merchant', 'account'));
ALTER TABLE fraud_alerts ADD COLUMN IF NOT EXISTS account_fingerprint VARCHAR(44);

-- FacePal's answer to a model-level rule change (FD-08, ADR-0079), from the bank's tenant file.
ALTER TABLE fraud_rule_proposals ADD COLUMN IF NOT EXISTS decided_at TIMESTAMPTZ;
