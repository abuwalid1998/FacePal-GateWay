-- Customer disputes (BRD EX-08, ADR-0063): the dispute an EX-08 exception carries, opened by a
-- person. Codes only: the staff note is the first change's reason in exception_changes.
CREATE TABLE IF NOT EXISTS disputes (
    exception_id      VARCHAR(40)  PRIMARY KEY REFERENCES exceptions (id),
    tenant_id         VARCHAR(40)  NOT NULL,                  -- the payer's bank
    payment_id        VARCHAR(40)  NOT NULL REFERENCES payments (id),
    kind              VARCHAR(20)  NOT NULL,                  -- unauthorised, goods_not_received, other
    channel           VARCHAR(20)  NOT NULL,                  -- call_centre, branch, bank_app, written
    scheme_reference  VARCHAR(40),                            -- the card scheme's case number, card payments only
    outcome           VARCHAR(20),                            -- set when resolved; NULL when open or written off
    opened_at         TIMESTAMPTZ  NOT NULL,
    closed_at         TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS disputes_payment ON disputes (payment_id);
-- RP-29 counts the disputes opened in a period.
CREATE INDEX IF NOT EXISTS disputes_opened ON disputes (tenant_id, opened_at);
