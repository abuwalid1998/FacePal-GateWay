-- Fraud cases (FD-04 to FD-06, FD-10, ADR-0041): 1 to 500 payments, the parties linked to them
-- (FPID, device, merchant: never a name or an account), and a timeline of entries. Notes and
-- task texts may name the customer: they stay here, never in events or logs. Evidence is a
-- reference to the bank's own document store with its SHA-256, never the file.
CREATE TABLE IF NOT EXISTS fraud_cases (
    id              VARCHAR(40)  PRIMARY KEY,
    tenant_id       VARCHAR(40)  NOT NULL,
    title           VARCHAR(120),
    status          VARCHAR(16)  NOT NULL CHECK (status IN ('OPEN', 'INVESTIGATING', 'CONFIRMED_FRAUD', 'CLOSED')),
    closure_reason  VARCHAR(24),
    approver        VARCHAR(64),
    created_by      VARCHAR(64)  NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,
    closed_at       TIMESTAMPTZ,
    referred_at     TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS fraud_cases_list ON fraud_cases (tenant_id, updated_at, id);

CREATE TABLE IF NOT EXISTS fraud_case_payments (
    case_id     VARCHAR(40) NOT NULL,
    payment_id  VARCHAR(40) NOT NULL,
    PRIMARY KEY (case_id, payment_id)
);

CREATE TABLE IF NOT EXISTS fraud_case_parties (
    case_id  VARCHAR(40) NOT NULL,
    kind     VARCHAR(8)  NOT NULL CHECK (kind IN ('fpid', 'device', 'merchant')),
    value    VARCHAR(80) NOT NULL,
    PRIMARY KEY (case_id, kind, value)
);

CREATE TABLE IF NOT EXISTS fraud_case_entries (
    id                  VARCHAR(40)   PRIMARY KEY,
    case_id             VARCHAR(40)   NOT NULL,
    kind                VARCHAR(10)   NOT NULL
        CHECK (kind IN ('created', 'note', 'task', 'task_done', 'evidence', 'link', 'status', 'referral')),
    at                  TIMESTAMPTZ   NOT NULL,
    actor               VARCHAR(64)   NOT NULL,
    text                VARCHAR(1000),
    task_id             VARCHAR(40),
    status              VARCHAR(16),
    evidence_name       VARCHAR(120),
    evidence_reference  VARCHAR(200),
    evidence_sha256     CHAR(64),
    linked              TEXT          -- JSON: the payment IDs and parties a link entry added
);
CREATE INDEX IF NOT EXISTS fraud_case_entries_case ON fraud_case_entries (case_id, at, id);
