CREATE TABLE outbox (
    id            VARCHAR(40)  PRIMARY KEY,
    topic         VARCHAR(80)  NOT NULL,
    tenant_id     VARCHAR(40)  NOT NULL,
    aggregate_id  VARCHAR(40)  NOT NULL,
    event_type    VARCHAR(80)  NOT NULL,
    payload       TEXT         NOT NULL,
    traceparent   VARCHAR(55),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS idempotency_keys (
    scope        VARCHAR(80)  NOT NULL,
    idem_key     VARCHAR(255) NOT NULL,
    tenant_id    VARCHAR(40)  NOT NULL,
    fingerprint  VARCHAR(64)  NOT NULL,
    status       INTEGER,
    body         TEXT,
    created_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (scope, idem_key)
);
