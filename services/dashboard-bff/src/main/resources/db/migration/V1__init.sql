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

-- The first answer to each write, for Idempotency-Key repeats (libs/service-kit-data
-- IdempotentResponses). Rows older than 24 hours may be deleted.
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

-- Sign-in in progress (code flow with PKCE, ADR-0026). Only hashes of the state are stored; a row
-- is used once and is refused after 10 minutes.
CREATE TABLE IF NOT EXISTS login_requests (
    state_hash   VARCHAR(64)  PRIMARY KEY,
    nonce        VARCHAR(64)  NOT NULL,
    verifier     VARCHAR(128) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL
);

-- Dashboard sessions (AD-04): 15 minutes idle, 8 hours at most, one live session per user. The
-- cookie carries a random token; only its SHA-256 is stored.
CREATE TABLE IF NOT EXISTS sessions (
    id_hash       VARCHAR(64)  PRIMARY KEY,
    tenant_id     VARCHAR(40)  NOT NULL,
    user_id       VARCHAR(80)  NOT NULL,
    display_name  VARCHAR(120),
    roles         TEXT         NOT NULL,
    elevated      BOOLEAN      NOT NULL DEFAULT false,
    csrf          VARCHAR(64)  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL,
    last_seen_at  TIMESTAMPTZ  NOT NULL,
    expires_at    TIMESTAMPTZ  NOT NULL,
    ended_at      TIMESTAMPTZ,
    end_reason    VARCHAR(20)
);
CREATE INDEX IF NOT EXISTS sessions_user ON sessions (tenant_id, user_id) WHERE ended_at IS NULL;

-- Maker-checker (BR-09). An action waits as PENDING until a checker decides or it expires; the
-- action ID is the Idempotency-Key sent to the gateway, so running it twice changes nothing.
CREATE TABLE IF NOT EXISTS actions (
    id             VARCHAR(40)  PRIMARY KEY,
    tenant_id      VARCHAR(40)  NOT NULL,
    action         VARCHAR(40)  NOT NULL,
    target         VARCHAR(120) NOT NULL,
    params         TEXT         NOT NULL,
    reason         VARCHAR(500) NOT NULL,
    maker_id       VARCHAR(80)  NOT NULL,
    maker_role     VARCHAR(40)  NOT NULL,
    checkers       TEXT         NOT NULL,
    moves_money    BOOLEAN      NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    expires_at     TIMESTAMPTZ,
    checker_id     VARCHAR(80),
    checker_role   VARCHAR(40),
    decision_note  VARCHAR(500),
    decided_at     TIMESTAMPTZ,
    result_status  INTEGER,
    result_code    VARCHAR(80),
    attempts       INTEGER      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS actions_status ON actions (tenant_id, status, created_at);

-- Roles a bank cloned from a standard role (AD-03). The policy refuses forbidden grants when the
-- role is defined and again on every decision.
CREATE TABLE IF NOT EXISTS custom_roles (
    tenant_id   VARCHAR(40)  NOT NULL,
    name        VARCHAR(40)  NOT NULL,
    base        VARCHAR(8)   NOT NULL,
    grants      TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, name)
);

-- The audit log (BRD 'Audit', NF-12): append only, each entry chained to the one before by
-- SHA-256, so an edit that slips past the trigger breaks GET /api/audit/verify. Entries carry
-- IDs and codes, never customer data.
CREATE TABLE IF NOT EXISTS audit_log (
    tenant_id  VARCHAR(40)  NOT NULL,
    position   BIGINT       NOT NULL,
    id         VARCHAR(40)  NOT NULL,
    at         TIMESTAMPTZ  NOT NULL,
    user_id    VARCHAR(80)  NOT NULL,
    roles      VARCHAR(200) NOT NULL,
    event      VARCHAR(40)  NOT NULL,
    object     VARCHAR(160) NOT NULL,
    outcome    VARCHAR(40)  NOT NULL,
    unmasked   BOOLEAN      NOT NULL,
    trace_id   VARCHAR(32),
    prev_hash  VARCHAR(64)  NOT NULL,
    hash       VARCHAR(64)  NOT NULL,
    PRIMARY KEY (tenant_id, position)
);
CREATE INDEX IF NOT EXISTS audit_log_at ON audit_log (tenant_id, at);

-- The chain's last position and hash per tenant, locked while an entry is appended.
CREATE TABLE IF NOT EXISTS audit_head (
    tenant_id  VARCHAR(40)  PRIMARY KEY,
    position   BIGINT       NOT NULL,
    hash       VARCHAR(64)  NOT NULL
);

CREATE OR REPLACE FUNCTION audit_log_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'audit_log is append only';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS audit_log_no_change ON audit_log;
CREATE TRIGGER audit_log_no_change BEFORE UPDATE OR DELETE ON audit_log
    FOR EACH ROW EXECUTE FUNCTION audit_log_append_only();
DROP TRIGGER IF EXISTS audit_log_no_truncate ON audit_log;
CREATE TRIGGER audit_log_no_truncate BEFORE TRUNCATE ON audit_log
    FOR EACH STATEMENT EXECUTE FUNCTION audit_log_append_only();
