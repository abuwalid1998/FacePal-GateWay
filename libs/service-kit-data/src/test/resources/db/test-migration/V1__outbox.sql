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
