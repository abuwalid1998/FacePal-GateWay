-- FPID records, accounts, devices and consents (design 4.9, ADR-0015).
-- Reference fields hold Vault Transit ciphertext ("vault:v1:..."), bound to tenant and FPID by
-- the derived key's context. Plaintext references never reach this database; the dump test in
-- FieldEncryptionTest checks that.

CREATE TABLE IF NOT EXISTS fpids (
    id                 VARCHAR(40)  PRIMARY KEY,
    tenant_id          VARCHAR(40)  NOT NULL,
    status             VARCHAR(16)  NOT NULL,           -- ACTIVE, SWITCHED_OFF
    customer_ref_enc   TEXT,                            -- the bank's customer reference, encrypted
    customer_ref_hmac  VARCHAR(80),                     -- keyed hash for "one FPID per customer"
    per_payment        VARCHAR(15)  NOT NULL,           -- money: decimal strings, never floats
    per_day            VARCHAR(15)  NOT NULL,
    limit_currency     CHAR(3)      NOT NULL,
    idplus_verified_at TIMESTAMPTZ  NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL,
    updated_at         TIMESTAMPTZ  NOT NULL,
    switched_off_at    TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS fpids_customer ON fpids (tenant_id, customer_ref_hmac) WHERE customer_ref_hmac IS NOT NULL;

CREATE TABLE IF NOT EXISTS accounts (
    id             VARCHAR(40)  PRIMARY KEY,
    fpid           VARCHAR(40)  NOT NULL REFERENCES fpids (id),
    tenant_id      VARCHAR(40)  NOT NULL,
    type           VARCHAR(20)  NOT NULL,               -- iburaq_alias, account_token, network_token, wallet
    reference_enc  TEXT         NOT NULL,
    label          VARCHAR(40),
    is_default     BOOLEAN      NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS accounts_fpid ON accounts (fpid);

CREATE TABLE IF NOT EXISTS devices (
    id                 VARCHAR(40)  PRIMARY KEY,
    key_id             VARCHAR(64)  NOT NULL UNIQUE,    -- RFC 7638 thumbprint of the public key
    fpid               VARCHAR(40)  NOT NULL REFERENCES fpids (id),
    tenant_id          VARCHAR(40)  NOT NULL,
    status             VARCHAR(16)  NOT NULL,           -- ACTIVE, REVOKED, SUSPENDED
    platform           VARCHAR(10)  NOT NULL,
    model              VARCHAR(64)  NOT NULL,
    os_version         VARCHAR(20)  NOT NULL,
    sdk_version        VARCHAR(20)  NOT NULL,
    key_storage        VARCHAR(20),
    public_jwk         TEXT         NOT NULL,           -- public key only (kty, crv, x, y)
    attestation_type   VARCHAR(20)  NOT NULL,
    attestation_sha256 CHAR(64)     NOT NULL,           -- digest of the token, not the token
    created_at         TIMESTAMPTZ  NOT NULL,
    revoked_at         TIMESTAMPTZ,
    revoke_reason      VARCHAR(30)
);
CREATE INDEX IF NOT EXISTS devices_fpid ON devices (fpid);

CREATE TABLE IF NOT EXISTS consents (
    id               VARCHAR(40)  PRIMARY KEY,
    fpid             VARCHAR(40)  NOT NULL REFERENCES fpids (id),
    tenant_id        VARCHAR(40)  NOT NULL,
    device_id        VARCHAR(40)  NOT NULL,
    accepted_at      TIMESTAMPTZ  NOT NULL,
    wording_version  VARCHAR(40)  NOT NULL,
    app_version      VARCHAR(20)  NOT NULL,
    withdrawn_at     TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS consents_fpid ON consents (fpid);
