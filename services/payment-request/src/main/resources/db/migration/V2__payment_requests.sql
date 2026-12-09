-- Payment requests (design 4.8, ADR-0014). One site-wide database: the request is created in
-- the merchant bank's cell and read and approved from the payer bank's cell. Short-lived rows:
-- valid for 120 seconds, kept for reconciliation and disputes.
-- No account reference, nonce-derived secret, face data or card number is stored here.
CREATE TABLE IF NOT EXISTS payment_requests (
    id                 VARCHAR(30)  PRIMARY KEY,
    payment_id         VARCHAR(31)  NOT NULL UNIQUE,
    tenant_id          VARCHAR(40)  NOT NULL,
    status             VARCHAR(20)  NOT NULL,
    merchant_id        VARCHAR(40)  NOT NULL,
    merchant_name      VARCHAR(140) NOT NULL,
    merchant_city      VARCHAR(60),
    category_code      VARCHAR(4),
    terminal_id        VARCHAR(40)  NOT NULL,
    amount             VARCHAR(15)  NOT NULL,
    currency           CHAR(3)      NOT NULL,
    order_reference    VARCHAR(35),
    channel            VARCHAR(20),
    nonce              VARCHAR(22)  NOT NULL UNIQUE,
    issued_at          TIMESTAMPTZ  NOT NULL,
    expires_at         TIMESTAMPTZ  NOT NULL,
    link_url           TEXT         NOT NULL,
    link_jws           TEXT         NOT NULL,
    step_up_required   BOOLEAN      NOT NULL DEFAULT FALSE,
    payer_tenant_id    VARCHAR(40),
    device_id          VARCHAR(30),
    reason_code        VARCHAR(60),
    created_at         TIMESTAMPTZ  NOT NULL,
    updated_at         TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS payment_requests_tenant_created ON payment_requests (tenant_id, created_at);
CREATE INDEX IF NOT EXISTS payment_requests_open ON payment_requests (expires_at) WHERE status = 'CREATED';
