-- Refunds of credited payments and the queue of facts for the merchant API (stage M, ADR-0017).
CREATE TABLE IF NOT EXISTS refunds (
    id                  VARCHAR(40)  PRIMARY KEY,           -- rf_
    payment_id          VARCHAR(40)  NOT NULL REFERENCES payments (id),
    tenant_id           VARCHAR(40)  NOT NULL,              -- the payer's bank, as for the payment
    merchant_tenant_id  VARCHAR(40)  NOT NULL,              -- the merchant's bank: it sends the money back
    amount              VARCHAR(15)  NOT NULL,              -- decimal string, never a float
    currency            CHAR(3)      NOT NULL,
    reason              VARCHAR(140),
    status              VARCHAR(16)  NOT NULL,              -- PENDING, SENT, COMPLETED, FAILED
    end_to_end_id       VARCHAR(35)  NOT NULL UNIQUE,       -- the refund's own iBURAQ transfer
    reason_code         VARCHAR(40),
    submit_attempts     INTEGER      NOT NULL DEFAULT 0,
    inquiries           INTEGER      NOT NULL DEFAULT 0,
    next_action_at      TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS refunds_payment ON refunds (payment_id);
CREATE INDEX IF NOT EXISTS refunds_due ON refunds (next_action_at) WHERE next_action_at IS NOT NULL;

-- Written in the transaction of each change the merchant can see; a worker posts each one to
-- the merchant API (Idempotency-Key = id) and deletes it once accepted.
CREATE TABLE IF NOT EXISTS merchant_notifications (
    id               VARCHAR(40)  PRIMARY KEY,              -- ntf_
    payment_id       VARCHAR(40)  NOT NULL,
    seq              INTEGER      NOT NULL,                 -- the payment's transition number: delivery order
    payload          TEXT         NOT NULL,                 -- IDs, status and amounts only
    attempts         INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ  NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS merchant_notifications_due ON merchant_notifications (next_attempt_at);
