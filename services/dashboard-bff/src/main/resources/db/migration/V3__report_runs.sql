-- Report runs (RP-F1, RP-F3 to RP-F5, ADR-0030): what was asked, by whom, and the file exactly as
-- delivered with its SHA-256, so the stored hash can be checked against any copy. Kept 13 months,
-- regulatory reports 10 years (`keep_until`); older rows are removed on the next run.
CREATE TABLE IF NOT EXISTS report_runs (
    id              VARCHAR(40)  PRIMARY KEY,               -- rpr_, from the requester and the Idempotency-Key
    tenant_id       VARCHAR(40)  NOT NULL,
    report_id       VARCHAR(8)   NOT NULL,
    params          TEXT         NOT NULL,                  -- JSON: from, to, time_zone, merchant_id
    requested_by    VARCHAR(80)  NOT NULL,
    requested_name  VARCHAR(120),
    roles           VARCHAR(200) NOT NULL,
    requested_at    TIMESTAMPTZ  NOT NULL,
    row_count       INTEGER      NOT NULL,
    data            TEXT         NOT NULL,                  -- JSON: columns and rows, for the on-screen view
    file_csv        TEXT         NOT NULL,                  -- the CSV as delivered, watermark included
    sha256          VARCHAR(64)  NOT NULL,
    regulatory      BOOLEAN      NOT NULL,
    keep_until      TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS report_runs_user ON report_runs (tenant_id, requested_by, requested_at DESC);
CREATE INDEX IF NOT EXISTS report_runs_keep ON report_runs (keep_until);
