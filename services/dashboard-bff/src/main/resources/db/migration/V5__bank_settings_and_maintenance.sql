-- AD-07 and ADR-0045: the bank's settings, one row per approved version, never changed once
-- written; a rollback writes the earlier version again as a new one (IN-05's rule).
CREATE TABLE IF NOT EXISTS bank_settings (
    tenant_id          VARCHAR(40)  NOT NULL,
    version            INTEGER      NOT NULL,
    settings           TEXT         NOT NULL,
    rolled_back_from   INTEGER,
    action_id          VARCHAR(40)  NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, version)
);

-- IN-08 and ADR-0045: planned maintenance windows per service. Inside one the dashboard shows
-- MAINTENANCE beside what was measured and raises nothing for that service.
CREATE TABLE IF NOT EXISTS maintenance_windows (
    tenant_id     VARCHAR(40)  NOT NULL,
    id            VARCHAR(40)  NOT NULL,
    service       VARCHAR(30)  NOT NULL,
    starts_at     TIMESTAMPTZ  NOT NULL,
    ends_at       TIMESTAMPTZ  NOT NULL,
    action_id     VARCHAR(40)  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    cancelled_at  TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS maintenance_windows_ends ON maintenance_windows (tenant_id, ends_at);

-- Settings are only ever added to; a window is cancelled in place.
GRANT SELECT, INSERT ON bank_settings TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON maintenance_windows TO ${app_role};
