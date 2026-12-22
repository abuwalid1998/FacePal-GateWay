-- The bank calendar this service counts working time with (BR-13, ADR-0070): the newest one two
-- administrators of the bank approved on the dashboard. Without a row, clocks run 24/7.
CREATE TABLE IF NOT EXISTS bank_calendars (
    tenant_id   VARCHAR(40)  PRIMARY KEY,
    approved_at TIMESTAMPTZ  NOT NULL,
    calendar    TEXT         NOT NULL,               -- gateway-v1 BankCalendar, as JSON
    changed_by  VARCHAR(120) NOT NULL,
    approved_by VARCHAR(120) NOT NULL
);
