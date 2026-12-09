-- Flyway migration template. Every table carries tenant_id (ADR-0004). Use prefixed random
-- IDs, never sequences (ADR-0003, ADR-0005).
-- The outbox: written in the same transaction as the state change (libs/service-kit-data
-- Outbox), published to Kafka by Debezium's outbox event router (ADR-0013).
CREATE TABLE IF NOT EXISTS outbox (
    id            VARCHAR(40)  PRIMARY KEY,
    topic         VARCHAR(80)  NOT NULL,
    tenant_id     VARCHAR(40)  NOT NULL,
    aggregate_id  VARCHAR(40)  NOT NULL,
    event_type    VARCHAR(80)  NOT NULL,
    payload       TEXT         NOT NULL,
    traceparent   VARCHAR(55),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS outbox_created ON outbox (created_at);
