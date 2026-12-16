-- The bank dashboard's Merchants module (stage U part 5d, ADR-0044).

-- From the merchants file (onboarding later): the card scheme category code, the fee plan, the
-- settlement account's last four characters (the IBAN itself is never kept here) and when the
-- merchant joined.
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS category_code VARCHAR(4);
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS fee_plan VARCHAR(40);
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS account_last4 VARCHAR(4);
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS onboarded_at TIMESTAMPTZ;
UPDATE merchants SET onboarded_at = created_at WHERE onboarded_at IS NULL;

-- ME-03: who suspended (maker and checker) and who lifted it (maker and checker). merchants.status
-- is SUSPENDED while one is active, and caller() refuses the merchant's credentials then.
CREATE TABLE IF NOT EXISTS merchant_suspensions (
    id                VARCHAR(40)  PRIMARY KEY,                -- sus_
    merchant_id       VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    tenant_id         VARCHAR(40)  NOT NULL,
    reason            VARCHAR(500) NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL,
    created_by        VARCHAR(64)  NOT NULL,                   -- the dashboard user's subject
    approved_by       VARCHAR(64)  NOT NULL,
    lifted_at         TIMESTAMPTZ,
    lifted_by         VARCHAR(64),
    lift_approved_by  VARCHAR(64)
);
CREATE UNIQUE INDEX IF NOT EXISTS merchant_suspensions_one_active ON merchant_suspensions (merchant_id) WHERE lifted_at IS NULL;

-- ME-02: refunds, recorded from the engine's REFUND_CREATED facts.
CREATE TABLE IF NOT EXISTS merchant_refunds (
    refund_id    VARCHAR(40)  PRIMARY KEY,
    payment_id   VARCHAR(40)  NOT NULL,
    merchant_id  VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    amount       VARCHAR(15)  NOT NULL,                        -- decimal string, never a float
    currency     CHAR(3)      NOT NULL,
    status       VARCHAR(16),
    created_at   TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS merchant_refunds_by_merchant ON merchant_refunds (merchant_id, created_at DESC);

CREATE INDEX IF NOT EXISTS merchant_requests_by_merchant ON merchant_requests (merchant_id, created_at DESC, request_id DESC);
