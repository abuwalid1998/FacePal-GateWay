-- Watchlists (FD-07, ADR-0041): devices, FPIDs and merchants the bank watches; never an account
-- yet. An entry may expire; an expired entry is ignored. Matched at every assessment.
CREATE TABLE IF NOT EXISTS fraud_watchlist (
    tenant_id   VARCHAR(40)  NOT NULL,
    kind        VARCHAR(8)   NOT NULL CHECK (kind IN ('device', 'fpid', 'merchant')),
    value       VARCHAR(80)  NOT NULL,
    expires_at  TIMESTAMPTZ,
    reason      VARCHAR(200),
    added_at    TIMESTAMPTZ  NOT NULL,
    added_by    VARCHAR(64)  NOT NULL,
    PRIMARY KEY (tenant_id, kind, value)
);

-- Rule changes (FD-08). A proposal arrives once a fraud manager approved it in the dashboard.
-- Bank-level settings apply at once as overrides on the bank's tenant file, within FacePal's
-- limits (the same checks as the file, ADR-0023); model-level settings wait for FacePal.
CREATE TABLE IF NOT EXISTS fraud_rule_proposals (
    id              VARCHAR(40)   PRIMARY KEY,
    tenant_id       VARCHAR(40)   NOT NULL,
    rule_id         VARCHAR(60)   NOT NULL,
    proposed_value  VARCHAR(20)   NOT NULL,
    currency        CHAR(3),
    status          VARCHAR(16)   NOT NULL CHECK (status IN ('PROPOSED', 'APPROVED', 'REJECTED', 'AWAITING_FACEPAL')),
    justification   VARCHAR(1000),
    evidence        VARCHAR(1000),
    proposed_by     VARCHAR(64)   NOT NULL,
    approved_by     VARCHAR(64)   NOT NULL,
    created_at      TIMESTAMPTZ   NOT NULL
);
CREATE INDEX IF NOT EXISTS fraud_rule_proposals_tenant ON fraud_rule_proposals (tenant_id, created_at);

CREATE TABLE IF NOT EXISTS fraud_rule_overrides (
    tenant_id    VARCHAR(40)  NOT NULL,
    rule_id      VARCHAR(60)  NOT NULL,
    value        VARCHAR(20)  NOT NULL,
    proposal_id  VARCHAR(40)  NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, rule_id)
);
