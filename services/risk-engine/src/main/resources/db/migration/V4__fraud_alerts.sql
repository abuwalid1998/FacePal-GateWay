-- The Fraud centre's alert queue (ADR-0041, FD-01, FD-09). One row per alert the risk engine
-- raises; the dashboard works it through gateway-v1. The note is free text kept here only,
-- never written to an event or a log. Amounts are decimals, never floats.
CREATE TABLE IF NOT EXISTS fraud_alerts (
    id               VARCHAR(40)   PRIMARY KEY,
    tenant_id        VARCHAR(40)   NOT NULL,
    type             VARCHAR(30)   NOT NULL CHECK (type IN ('RISK_HIGH', 'RISK_CRITICAL', 'FACE_CHECKS_REPEATED', 'WATCHLIST_HIT')),
    priority         VARCHAR(2)    NOT NULL CHECK (priority IN ('P1', 'P2')),
    status           VARCHAR(20)   NOT NULL CHECK (status IN ('NEW', 'IN_REVIEW', 'ESCALATED', 'CLOSED_FRAUD', 'CLOSED_GENUINE')),
    payment_id       VARCHAR(40),
    device_id        VARCHAR(80),
    fpid             VARCHAR(80),
    merchant_id      VARCHAR(40),
    score            INTEGER,
    band             VARCHAR(10),
    action           VARCHAR(10),
    fraud_type       VARCHAR(5),
    watchlist_kind   VARCHAR(10),
    amount           NUMERIC(17, 2),
    currency         CHAR(3),
    assignee         VARCHAR(64),
    note             VARCHAR(500),
    case_id          VARCHAR(40),
    created_at       TIMESTAMPTZ   NOT NULL,
    ack_due_at       TIMESTAMPTZ   NOT NULL,
    resolve_due_at   TIMESTAMPTZ   NOT NULL,
    acknowledged_at  TIMESTAMPTZ,
    escalated_at     TIMESTAMPTZ,
    escalated_to     VARCHAR(15)   CHECK (escalated_to IN ('FRM', 'HEAD_OF_RISK')),
    closed_at        TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ   NOT NULL
);
-- The queue: open alerts by priority, oldest first.
CREATE INDEX IF NOT EXISTS fraud_alerts_queue ON fraud_alerts (tenant_id, priority, created_at, id) WHERE closed_at IS NULL;
CREATE INDEX IF NOT EXISTS fraud_alerts_period ON fraud_alerts (tenant_id, created_at);
CREATE INDEX IF NOT EXISTS fraud_alerts_payment ON fraud_alerts (payment_id);

-- The amount, currency and merchant of each assessment, for cases and the report draft (FD-04, FD-10).
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS amount NUMERIC(17, 2);
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS currency CHAR(3);
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS merchant_id VARCHAR(40);
