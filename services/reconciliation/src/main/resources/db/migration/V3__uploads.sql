-- Connector uploads (ADR-0035): a reconciliation file announced with its size and SHA-256, sent
-- in parts, then joined and loaded into recon_files. Parts are deleted once loaded or expired.
CREATE TABLE IF NOT EXISTS recon_uploads (
    id               VARCHAR(40)  PRIMARY KEY,               -- rcf_, the loaded file's ID too
    tenant_id        VARCHAR(40)  NOT NULL,
    business_date    DATE         NOT NULL,
    source           VARCHAR(8)   NOT NULL,                  -- iburaq | bank
    size             BIGINT       NOT NULL,
    sha256           CHAR(64)     NOT NULL,
    part_size        INTEGER      NOT NULL,
    parts            INTEGER      NOT NULL,
    status           VARCHAR(10)  NOT NULL,                  -- UPLOADING | LOADED
    rows_total       INTEGER,
    rows_kept        INTEGER,
    idempotency_key  VARCHAR(255) NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL,
    expires_at       TIMESTAMPTZ  NOT NULL,
    CONSTRAINT recon_uploads_key UNIQUE (tenant_id, idempotency_key)
);
CREATE INDEX IF NOT EXISTS recon_uploads_expiry ON recon_uploads (expires_at) WHERE status = 'UPLOADING';

CREATE TABLE IF NOT EXISTS recon_upload_parts (
    upload_id  VARCHAR(40) NOT NULL REFERENCES recon_uploads (id) ON DELETE CASCADE,
    part_no    INTEGER     NOT NULL,
    sha256     CHAR(64)    NOT NULL,
    bytes      BYTEA       NOT NULL,                         -- at most part_size (1 MiB)
    PRIMARY KEY (upload_id, part_no)
);
