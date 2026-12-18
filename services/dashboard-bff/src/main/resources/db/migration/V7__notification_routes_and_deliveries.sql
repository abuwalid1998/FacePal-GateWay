-- NT-02 and ADR-0046: routes to the bank's email, SMS and chat, kept as whole versions like the
-- bank settings (only ever added to). A route names a recipient, a lowest severity, channels, the
-- bank's own reference (a list or rota name, never a person's address) and a language.
CREATE TABLE IF NOT EXISTS notification_routes (
    tenant_id   VARCHAR(40)  NOT NULL,
    version     INTEGER      NOT NULL,
    routes      TEXT         NOT NULL,
    action_id   VARCHAR(40)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, version)
);

-- The outbox to the bank's relay: one row per message, sent at least once; the ID lets the relay
-- drop a repeat.
CREATE TABLE IF NOT EXISTS notification_deliveries (
    tenant_id        VARCHAR(40)  NOT NULL,
    id               VARCHAR(40)  NOT NULL,
    notification_id  VARCHAR(40)  NOT NULL,
    channel          VARCHAR(10)  NOT NULL CHECK (channel IN ('EMAIL', 'SMS', 'CHAT')),
    reference        VARCHAR(64)  NOT NULL,
    language         VARCHAR(2)   NOT NULL CHECK (language IN ('en', 'ar')),
    status           VARCHAR(10)  NOT NULL CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    attempts         INTEGER      NOT NULL DEFAULT 0,
    next_at          TIMESTAMPTZ  NOT NULL,
    sent_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS notification_deliveries_due ON notification_deliveries (tenant_id, status, next_at);

GRANT SELECT, INSERT ON notification_routes TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON notification_deliveries TO ${app_role};
