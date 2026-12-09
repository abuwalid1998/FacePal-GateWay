-- Notification service (stage N, ADR-0018). Every statement is idempotent: replicas may start
-- together and YugabyteDB has no advisory lock to serialise them.
CREATE TABLE IF NOT EXISTS outbox (
    id            VARCHAR(40)  PRIMARY KEY,
    topic         VARCHAR(80)  NOT NULL,
    tenant_id     VARCHAR(40)  NOT NULL,
    aggregate_id  VARCHAR(80)  NOT NULL,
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

-- Webhook endpoints: "merchant:<id>" or "bank:<tenant>". The secret is Transit-encrypted with
-- the endpoint ID as context; it is never returned or logged.
CREATE TABLE IF NOT EXISTS endpoints (
    id          VARCHAR(80)  PRIMARY KEY,
    kind        VARCHAR(16)  NOT NULL,
    tenant_id   VARCHAR(40)  NOT NULL,
    url         TEXT         NOT NULL,
    secret_enc  TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL
);

-- Push tokens per device, Transit-encrypted with "push:<device>" as context.
CREATE TABLE IF NOT EXISTS push_targets (
    device_id   VARCHAR(40)  PRIMARY KEY,
    tenant_id   VARCHAR(40)  NOT NULL,
    platform    VARCHAR(8)   NOT NULL,
    token_enc   TEXT         NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL
);

-- One row per message to deliver, and its record once delivered or failed (N.4).
CREATE TABLE IF NOT EXISTS deliveries (
    id               VARCHAR(40)  PRIMARY KEY,
    channel          VARCHAR(8)   NOT NULL,   -- webhook, push
    event_id         VARCHAR(80)  NOT NULL,   -- the caller's ID: webhook event ID or push ID
    target           VARCHAR(80)  NOT NULL,   -- endpoint ID or device ID
    tenant_id        VARCHAR(40)  NOT NULL,
    payment_id       VARCHAR(40),
    event_type       VARCHAR(40)  NOT NULL,
    body             TEXT         NOT NULL,
    status           VARCHAR(12)  NOT NULL,   -- PENDING, DELIVERED, FAILED
    attempts         INTEGER      NOT NULL DEFAULT 0,
    last_status      INTEGER,
    last_error       VARCHAR(80),
    resend_of        VARCHAR(40),
    next_attempt_at  TIMESTAMPTZ,
    give_up_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS deliveries_event ON deliveries (channel, event_id, target) WHERE resend_of IS NULL;
CREATE INDEX IF NOT EXISTS deliveries_due ON deliveries (channel, next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS deliveries_payment ON deliveries (payment_id, created_at);
