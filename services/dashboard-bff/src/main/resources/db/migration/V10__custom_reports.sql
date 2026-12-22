-- RP-F6 (ADR-0073): a user's own reports, each a catalogue report with chosen columns, filters and
-- grouping. Never changed: deleting hides it, and the runs made from it keep the definition they used.
CREATE TABLE IF NOT EXISTS custom_reports (
    tenant_id   VARCHAR(40)  NOT NULL,
    id          VARCHAR(40)  NOT NULL,
    owner_id    VARCHAR(80)  NOT NULL,
    report_id   VARCHAR(8)   NOT NULL,
    name        VARCHAR(60)  NOT NULL,
    definition  TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    deleted_at  TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS custom_reports_owner ON custom_reports (tenant_id, owner_id, created_at DESC);
GRANT SELECT, INSERT, UPDATE ON custom_reports TO ${app_role};
