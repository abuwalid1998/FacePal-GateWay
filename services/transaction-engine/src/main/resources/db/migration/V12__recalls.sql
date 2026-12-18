-- Recalls (camt.056) the bank's dashboard asks for (RS-06, ADR-0047). The payer's bank sends the
-- camt.056 and returns iBURAQ's camt.029; the engine asks again with the same key until the answer
-- is final or 7 days have passed. IDs and codes only, never account data.
CREATE TABLE IF NOT EXISTS recalls (
    id              VARCHAR(40)  PRIMARY KEY,               -- rc_
    payment_id      VARCHAR(40)  NOT NULL REFERENCES payments (id),
    tenant_id       VARCHAR(40)  NOT NULL,                  -- the payer's bank: it sends the camt.056
    reason_code     VARCHAR(4)   NOT NULL,                  -- DUPL, FRAD, TECH, CUST, AM09
    status          VARCHAR(16)  NOT NULL,                  -- REQUESTED, ACCEPTED, REJECTED, EXPIRED
    answer_code     VARCHAR(40),                            -- the bank's or the creditor bank's reason
    maker_sub       VARCHAR(80)  NOT NULL,                  -- bank user IDs, as in exception_changes
    checker_sub     VARCHAR(80)  NOT NULL,
    attempts        INTEGER      NOT NULL DEFAULT 0,
    next_action_at  TIMESTAMPTZ,
    requested_at    TIMESTAMPTZ  NOT NULL,
    answered_at     TIMESTAMPTZ,
    updated_at      TIMESTAMPTZ  NOT NULL
);
-- One open recall per payment at a time.
CREATE UNIQUE INDEX IF NOT EXISTS recalls_open ON recalls (payment_id) WHERE status = 'REQUESTED';
CREATE INDEX IF NOT EXISTS recalls_payment ON recalls (payment_id);
CREATE INDEX IF NOT EXISTS recalls_due ON recalls (next_action_at) WHERE next_action_at IS NOT NULL;
