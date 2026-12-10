-- Every assessment the risk engine made (stage S, ADR-0023). A payment can have two: the one
-- that asked for a step-up and the one after it. Scores and reasons only: no FPID, device,
-- account or face data.
CREATE TABLE IF NOT EXISTS risk_assessments (
    id                    VARCHAR(40)  PRIMARY KEY,
    payment_id            VARCHAR(40)  NOT NULL,
    tenant_id             VARCHAR(40)  NOT NULL,
    score                 INTEGER      NOT NULL CHECK (score BETWEEN 0 AND 100),
    band                  VARCHAR(10)  NOT NULL,
    action                VARCHAR(10)  NOT NULL,
    decline_code          VARCHAR(20),
    hold_until            TIMESTAMPTZ,
    device_blocked_until  TIMESTAMPTZ,
    fraud_type            VARCHAR(5),
    model_version         VARCHAR(80)  NOT NULL,
    rules_version         VARCHAR(80)  NOT NULL,
    reasons               TEXT         NOT NULL,
    assessed_at           TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS risk_assessments_payment ON risk_assessments (payment_id, assessed_at);
