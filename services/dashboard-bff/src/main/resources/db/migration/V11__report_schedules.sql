-- RP-F2 (ADR-0074): reports that run by themselves. A row is claimed by one replica at a time
-- (`claimed_until`), and its run's ID comes from the schedule and the due time, so a crash between
-- the run and the update never makes a second run.
CREATE TABLE IF NOT EXISTS report_schedules (
    tenant_id      VARCHAR(40)  NOT NULL,
    id             VARCHAR(40)  NOT NULL,
    owner_id       VARCHAR(80)  NOT NULL,
    report_id      VARCHAR(8)   NOT NULL,
    definition     TEXT         NOT NULL,                   -- JSON: when, period, file, recipients
    status         VARCHAR(10)  NOT NULL DEFAULT 'ACTIVE',  -- ACTIVE, STOPPED or DELETED
    stop_reason    VARCHAR(60),
    next_at        TIMESTAMPTZ  NOT NULL,                   -- the due time, also while it is being retried
    retry_at       TIMESTAMPTZ  NOT NULL,
    attempts       INTEGER      NOT NULL DEFAULT 0,
    claimed_until  TIMESTAMPTZ,
    last_due_at    TIMESTAMPTZ,
    last_run_id    VARCHAR(40),
    last_outcome   VARCHAR(60),
    created_at     TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS report_schedules_due ON report_schedules (tenant_id, status, retry_at);

-- The roles a scheduled run was made for: whoever holds one may open it, if the policy still lets them.
CREATE TABLE IF NOT EXISTS report_run_readers (
    run_id  VARCHAR(40) NOT NULL REFERENCES report_runs (id) ON DELETE CASCADE,
    role    VARCHAR(40) NOT NULL,
    PRIMARY KEY (run_id, role)
);

-- Files for the bank's SFTP server, each sent until the server has it or a day has passed.
CREATE TABLE IF NOT EXISTS report_deliveries (
    run_id      VARCHAR(40)  NOT NULL REFERENCES report_runs (id) ON DELETE CASCADE,
    tenant_id   VARCHAR(40)  NOT NULL,
    owner_id    VARCHAR(80)  NOT NULL,
    format      VARCHAR(4)   NOT NULL,
    language    VARCHAR(2)   NOT NULL,
    status      VARCHAR(10)  NOT NULL DEFAULT 'PENDING',    -- PENDING, SENT or FAILED
    attempts    INTEGER      NOT NULL DEFAULT 0,
    next_at     TIMESTAMPTZ  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    sent_at     TIMESTAMPTZ,
    PRIMARY KEY (run_id, format, language)
);
CREATE INDEX IF NOT EXISTS report_deliveries_due ON report_deliveries (tenant_id, status, next_at);

GRANT SELECT, INSERT, UPDATE ON report_schedules, report_deliveries TO ${app_role};
GRANT SELECT, INSERT ON report_run_readers TO ${app_role};
