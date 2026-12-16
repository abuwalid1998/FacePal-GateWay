-- NT-01 and ADR-0046: in-app notifications, each for one user or one role family (or, for an
-- escalation, a contact reached only through the bank's channels). The ID is derived from what
-- raised it and who it is for, so raising it twice keeps one row. One acknowledgement counts for
-- the role. Codes and object IDs only: never an amount, a customer identifier or a person's text.
CREATE TABLE IF NOT EXISTS notifications (
    tenant_id        VARCHAR(40)  NOT NULL,
    id               VARCHAR(40)  NOT NULL,
    seq              BIGINT       GENERATED ALWAYS AS IDENTITY,
    code             VARCHAR(40)  NOT NULL,
    severity         VARCHAR(10)  NOT NULL CHECK (severity IN ('CRITICAL', 'HIGH', 'NORMAL')),
    user_id          VARCHAR(64),
    role             VARCHAR(40),
    object_id        VARCHAR(80)  NOT NULL,
    link             VARCHAR(200),
    chain            VARCHAR(100) NOT NULL,
    step             INTEGER      NOT NULL DEFAULT 0,
    ack_due_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    acknowledged_at  TIMESTAMPTZ,
    acknowledged_by  VARCHAR(64),
    resolved_at      TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    CHECK ((user_id IS NULL) <> (role IS NULL))
);
CREATE UNIQUE INDEX IF NOT EXISTS notifications_seq ON notifications (seq);
CREATE INDEX IF NOT EXISTS notifications_user ON notifications (tenant_id, user_id, seq);
CREATE INDEX IF NOT EXISTS notifications_role ON notifications (tenant_id, role, seq);
CREATE INDEX IF NOT EXISTS notifications_chain ON notifications (tenant_id, chain);

-- How far the notifier has read the audit log; it starts at the end, never replaying history.
CREATE TABLE IF NOT EXISTS notify_cursor (
    tenant_id   VARCHAR(40)  PRIMARY KEY,
    position    BIGINT       NOT NULL,
    read_at     TIMESTAMPTZ  NOT NULL
);

GRANT SELECT, INSERT, UPDATE ON notifications, notify_cursor TO ${app_role};
