-- The table a service that counts working time creates in its own migration (ADR-0070).
CREATE TABLE bank_calendars (
    tenant_id   VARCHAR(40)  PRIMARY KEY,
    approved_at TIMESTAMPTZ  NOT NULL,
    calendar    TEXT         NOT NULL,
    changed_by  VARCHAR(120) NOT NULL,
    approved_by VARCHAR(120) NOT NULL
);
