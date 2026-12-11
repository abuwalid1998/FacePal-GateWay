-- Reconciliation (ADR-0034): per bank and business date, the iBURAQ file and the bank's records,
-- FacePal's records from the engine, the run, its breaks and what each run matched.
-- IDs, amounts and codes only: no account, name or IBAN is ever loaded.
CREATE TABLE IF NOT EXISTS recon_files (
    id               VARCHAR(40)  PRIMARY KEY,               -- rcf_
    tenant_id        VARCHAR(40)  NOT NULL,
    business_date    DATE         NOT NULL,
    source           VARCHAR(8)   NOT NULL,                  -- iburaq | bank
    sha256           CHAR(64)     NOT NULL,
    rows_total       INTEGER      NOT NULL,                  -- data rows in the file
    rows_kept        INTEGER      NOT NULL,                  -- FacePal transfers of this bank
    idempotency_key  VARCHAR(255) NOT NULL,
    received_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT recon_files_one UNIQUE (tenant_id, business_date, source)
);

CREATE TABLE IF NOT EXISTS recon_rows (
    file_id        VARCHAR(40)  NOT NULL REFERENCES recon_files (id) ON DELETE CASCADE,
    end_to_end_id  VARCHAR(35)  NOT NULL,
    amount         VARCHAR(15)  NOT NULL,                    -- decimal string, never a float
    currency       CHAR(3)      NOT NULL,
    status         VARCHAR(8)   NOT NULL,                    -- ACSC, RJCT, BOOKED, REJECTED
    reason         VARCHAR(8),
    at             TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (file_id, end_to_end_id)
);

CREATE TABLE IF NOT EXISTS recon_runs (
    id                VARCHAR(40)  PRIMARY KEY,              -- rcr_
    tenant_id         VARCHAR(40)  NOT NULL,
    business_date     DATE         NOT NULL,
    status            VARCHAR(8)   NOT NULL,                 -- RUNNING, MATCHED, BREAKS, FAILED
    attempt           INTEGER      NOT NULL DEFAULT 1,
    facepal_records   INTEGER      NOT NULL DEFAULT 0,
    matched           INTEGER      NOT NULL DEFAULT 0,
    breaks            INTEGER      NOT NULL DEFAULT 0,
    carried           INTEGER      NOT NULL DEFAULT 0,
    error             VARCHAR(200),
    started_at        TIMESTAMPTZ  NOT NULL,
    finished_at       TIMESTAMPTZ,
    CONSTRAINT recon_runs_one UNIQUE (tenant_id, business_date)
);
CREATE INDEX IF NOT EXISTS recon_runs_list ON recon_runs (tenant_id, business_date DESC);

CREATE TABLE IF NOT EXISTS recon_facepal (
    run_id         VARCHAR(40)  NOT NULL REFERENCES recon_runs (id) ON DELETE CASCADE,
    end_to_end_id  VARCHAR(35)  NOT NULL,
    kind           VARCHAR(8)   NOT NULL,                    -- payment | refund
    payment_id     VARCHAR(64)  NOT NULL,
    amount         VARCHAR(15)  NOT NULL,
    currency       CHAR(3)      NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    settled_at     TIMESTAMPTZ,
    PRIMARY KEY (run_id, end_to_end_id)
);

CREATE TABLE IF NOT EXISTS recon_breaks (
    id             VARCHAR(40)  PRIMARY KEY,                 -- rcb_
    run_id         VARCHAR(40)  NOT NULL REFERENCES recon_runs (id) ON DELETE CASCADE,
    tenant_id      VARCHAR(40)  NOT NULL,
    business_date  DATE         NOT NULL,
    end_to_end_id  VARCHAR(35)  NOT NULL,
    record_kind    VARCHAR(8),                               -- payment | refund | NULL (unknown to FacePal)
    payment_id     VARCHAR(64),
    kind           VARCHAR(20)  NOT NULL,                    -- gateway-v1 ReconciliationBreak.kind
    reason         VARCHAR(80)  NOT NULL,                    -- codes only, e.g. iburaq=RJCT bank=BOOKED
    exception_id   VARCHAR(40),                              -- the engine's EX-07
    created_at     TIMESTAMPTZ  NOT NULL,
    CONSTRAINT recon_breaks_one UNIQUE (run_id, end_to_end_id)
);
CREATE INDEX IF NOT EXISTS recon_breaks_list ON recon_breaks (tenant_id, business_date DESC, id);
CREATE INDEX IF NOT EXISTS recon_breaks_e2e ON recon_breaks (tenant_id, end_to_end_id);

-- What each run matched: an end-to-end ID matched for one date is not reported missing on another.
CREATE TABLE IF NOT EXISTS recon_matched (
    tenant_id      VARCHAR(40)  NOT NULL,
    end_to_end_id  VARCHAR(35)  NOT NULL,
    business_date  DATE         NOT NULL,
    run_id         VARCHAR(40)  NOT NULL,
    PRIMARY KEY (tenant_id, end_to_end_id)
);
