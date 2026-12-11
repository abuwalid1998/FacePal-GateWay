-- Integration status (BRD IN-01 to IN-03, ADR-0029): heartbeats, the state of each connection
-- per bank, and incidents. Codes and numbers only; never a payment or account field.
CREATE TABLE IF NOT EXISTS integration_checks (
    tenant_id   VARCHAR(40)  NOT NULL,
    service     VARCHAR(20)  NOT NULL,                     -- connector
    at          TIMESTAMPTZ  NOT NULL,
    ok          BOOLEAN      NOT NULL,
    latency_ms  INTEGER      NOT NULL
);
CREATE INDEX IF NOT EXISTS integration_checks_recent ON integration_checks (tenant_id, service, at);

CREATE TABLE IF NOT EXISTS integration_status (
    tenant_id        VARCHAR(40)  NOT NULL,
    service          VARCHAR(20)  NOT NULL,                -- connector, iburaq
    state            VARCHAR(12)  NOT NULL,                -- OPERATIONAL, DEGRADED, DOWN, MAINTENANCE
    state_reason     VARCHAR(20),
    since            TIMESTAMPTZ  NOT NULL,
    last_success_at  TIMESTAMPTZ,
    latency_ms_p95   INTEGER,
    error_rate       VARCHAR(6)   NOT NULL,                -- decimal string, "0.0000" to "1.0000"
    answers          INTEGER      NOT NULL,
    unknown_count    INTEGER,
    checked_at       TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, service)
);

-- IN-03: one row per time a service left OPERATIONAL; at most one open per bank and service.
CREATE TABLE IF NOT EXISTS integration_incidents (
    id          VARCHAR(40)  PRIMARY KEY,                  -- inc_
    tenant_id   VARCHAR(40)  NOT NULL,
    service     VARCHAR(20)  NOT NULL,
    state       VARCHAR(12)  NOT NULL,                     -- the current state while open
    reason      VARCHAR(20),
    started_at  TIMESTAMPTZ  NOT NULL,
    ended_at    TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS integration_incidents_open ON integration_incidents (tenant_id, service) WHERE ended_at IS NULL;

-- The iBURAQ signals read recent answers and waiting payments per bank.
CREATE INDEX IF NOT EXISTS payment_transitions_answers ON payment_transitions (tenant_id, to_status, at);
CREATE INDEX IF NOT EXISTS payments_unknown ON payments (tenant_id) WHERE status = 'UNKNOWN';
CREATE INDEX IF NOT EXISTS payments_sent ON payments (tenant_id, sent_at) WHERE status = 'SENT';
