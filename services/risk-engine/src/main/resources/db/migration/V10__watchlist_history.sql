-- What left a bank's watchlist (RP-18, ADR-0069): the list is replaced whole, so an entry a change
-- dropped is kept here with who removed it and when. Never matched at assessment.
CREATE TABLE IF NOT EXISTS fraud_watchlist_removed (
    tenant_id   VARCHAR(40)  NOT NULL,
    kind        VARCHAR(8)   NOT NULL CHECK (kind IN ('device', 'fpid', 'merchant')),
    value       VARCHAR(80)  NOT NULL,
    expires_at  TIMESTAMPTZ,
    reason      VARCHAR(200),
    added_at    TIMESTAMPTZ  NOT NULL,
    added_by    VARCHAR(64)  NOT NULL,
    removed_at  TIMESTAMPTZ  NOT NULL,
    removed_by  VARCHAR(64)  NOT NULL,
    PRIMARY KEY (tenant_id, kind, value, removed_at)
);
