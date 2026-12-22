-- TX-06 (ADR-0076): the approval the customer's phone signed, kept with the payment so its signature
-- can be checked again. It names the payer's account, so it is encrypted through Vault Transit,
-- bound to the payment ID. Payments from before this table have none.
CREATE TABLE IF NOT EXISTS payment_approvals (
    payment_id    VARCHAR(40)  PRIMARY KEY REFERENCES payments (id),
    tenant_id     VARCHAR(40)  NOT NULL,
    approval_enc  TEXT         NOT NULL,
    attestation   VARCHAR(20)  NOT NULL,              -- passed, failed or not_available, as judged then
    created_at    TIMESTAMPTZ  NOT NULL
);
