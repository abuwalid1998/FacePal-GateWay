-- Exceptions (BRD "Problem resolution", ADR-0028): raised in the same transaction as the payment
-- change that causes them; one per payment and type. IDs and codes only, never account data.
CREATE TABLE IF NOT EXISTS exceptions (
    id             VARCHAR(40)  PRIMARY KEY,               -- ex_
    tenant_id      VARCHAR(40)  NOT NULL,                  -- the payer's bank
    payment_id     VARCHAR(40)  NOT NULL REFERENCES payments (id),
    type           VARCHAR(5)   NOT NULL,                  -- EX-01 .. EX-10
    status         VARCHAR(20)  NOT NULL,
    owner          VARCHAR(80),                            -- a bank user ID
    reason         VARCHAR(500),
    fixes_applied  VARCHAR(200) NOT NULL DEFAULT '',       -- comma-separated fix names
    raised_at      TIMESTAMPTZ  NOT NULL,
    due_at         TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS exceptions_payment_type ON exceptions (payment_id, type);
CREATE INDEX IF NOT EXISTS exceptions_queue ON exceptions (tenant_id, status, due_at, id);

-- RS-08: every change, with its before and after status, reason, maker and checker.
CREATE TABLE IF NOT EXISTS exception_changes (
    id               VARCHAR(40)  PRIMARY KEY,
    exception_id     VARCHAR(40)  NOT NULL REFERENCES exceptions (id),
    seq              INTEGER      NOT NULL,                -- 1, 2, 3 ... per exception, under its row lock
    at               TIMESTAMPTZ  NOT NULL,
    before_status    VARCHAR(20),
    after_status     VARCHAR(20)  NOT NULL,
    owner            VARCHAR(80),
    fix              VARCHAR(40),
    reason           VARCHAR(500),
    actor_sub        VARCHAR(80),                          -- NULL: raised by the engine
    checker_sub      VARCHAR(80),
    idempotency_key  VARCHAR(80)
);
CREATE UNIQUE INDEX IF NOT EXISTS exception_changes_seq ON exception_changes (exception_id, seq);
CREATE UNIQUE INDEX IF NOT EXISTS exception_changes_key ON exception_changes (exception_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
