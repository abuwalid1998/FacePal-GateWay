-- Fees and the bank's revenue share (stage V, ADR-0036): one row per payment, written in the
-- transaction that moves it to FINAL. Decimal strings, like payments.amount; never floats.
-- IDs, plan names, rates and amounts only: no account data.
CREATE TABLE IF NOT EXISTS payment_fees (
    payment_id          VARCHAR(40)  PRIMARY KEY REFERENCES payments (id),
    tenant_id           VARCHAR(40)  NOT NULL,              -- the payer's bank: earns the share
    merchant_tenant_id  VARCHAR(40)  NOT NULL,
    merchant_id         VARCHAR(40)  NOT NULL,
    amount              VARCHAR(15)  NOT NULL,              -- the payment's amount
    currency            CHAR(3)      NOT NULL,
    fee_plan            VARCHAR(40)  NOT NULL,              -- the plan billed
    rate_percent        VARCHAR(6)   NOT NULL,
    fee                 VARCHAR(15)  NOT NULL,
    share_percent       VARCHAR(6)   NOT NULL,
    revenue_share       VARCHAR(15)  NOT NULL,
    bank_fee_plan       VARCHAR(40),                        -- the plan the merchant's bank lists
    status              VARCHAR(12)  NOT NULL,              -- BILLED, MISMATCH, ADJUSTED
    billed_at           TIMESTAMPTZ  NOT NULL,
    adjusted_at         TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS payment_fees_merchant_billed ON payment_fees (merchant_id, billed_at);
CREATE INDEX IF NOT EXISTS payment_fees_tenant_billed ON payment_fees (tenant_id, billed_at);
