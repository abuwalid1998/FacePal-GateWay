-- Flyway migration template. Every table carries tenant_id (ADR-0004). Use prefixed random
-- IDs, never sequences (ADR-0003, ADR-0005). The outbox table is shared by every service
-- that publishes events (stage H).
CREATE TABLE IF NOT EXISTS outbox (
    id            VARCHAR(40)  PRIMARY KEY,
    tenant_id     VARCHAR(40)  NOT NULL,
    aggregate_id  VARCHAR(40)  NOT NULL,
    event_type    VARCHAR(80)  NOT NULL,
    payload       TEXT         NOT NULL,
    traceparent   VARCHAR(55),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
