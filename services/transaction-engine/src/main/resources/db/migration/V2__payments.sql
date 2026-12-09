-- Payments and their transitions (design 4.5, ADR-0006, ADR-0016).
CREATE TABLE IF NOT EXISTS payments (
    id                  VARCHAR(40)  PRIMARY KEY,           -- pay_, shares its ULID with the request
    request_id          VARCHAR(40)  NOT NULL UNIQUE,
    tenant_id           VARCHAR(40)  NOT NULL,              -- the payer's bank (the bank that moves the money)
    merchant_tenant_id  VARCHAR(40)  NOT NULL,
    merchant_id         VARCHAR(40)  NOT NULL,
    terminal_id         VARCHAR(40)  NOT NULL,
    order_reference     VARCHAR(35),
    amount              VARCHAR(15)  NOT NULL,              -- decimal string, never a float
    currency            CHAR(3)      NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    end_to_end_id       VARCHAR(35)  NOT NULL UNIQUE,
    -- The payer's account reference as Vault Transit ciphertext (context: payment ID), needed
    -- only until the bank has the instruction; cleared once the payment is SENT or terminal.
    source_ref_enc      TEXT,
    device_id           VARCHAR(40),
    step_up_confirmed   BOOLEAN      NOT NULL,
    reason_code         VARCHAR(40),
    submit_attempts     INTEGER      NOT NULL DEFAULT 0,
    sent_at             TIMESTAMPTZ,
    inquiries           INTEGER      NOT NULL DEFAULT 0,
    exception_raised    BOOLEAN      NOT NULL DEFAULT FALSE,
    next_action_at      TIMESTAMPTZ,                        -- when the worker must look again; NULL = nothing to do
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS payments_due ON payments (next_action_at) WHERE next_action_at IS NOT NULL;

-- Every transition, for audit and for the "every transition is tested" claim in production data.
CREATE TABLE IF NOT EXISTS payment_transitions (
    id           VARCHAR(40)  PRIMARY KEY,
    payment_id   VARCHAR(40)  NOT NULL REFERENCES payments (id),
    seq          INTEGER      NOT NULL,                     -- 1, 2, 3 ... per payment, under the payment's row lock
    tenant_id    VARCHAR(40)  NOT NULL,
    from_status  VARCHAR(16),
    to_status    VARCHAR(16)  NOT NULL,
    reason_code  VARCHAR(40),
    at           TIMESTAMPTZ  NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS payment_transitions_seq ON payment_transitions (payment_id, seq);
