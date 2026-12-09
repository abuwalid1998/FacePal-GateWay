-- Merchant and terminal registry, requests made through this API, and webhook deliveries
-- (stage M, ADR-0017).
CREATE TABLE IF NOT EXISTS merchants (
    id                  VARCHAR(40)  PRIMARY KEY,
    tenant_id           VARCHAR(40)  NOT NULL,              -- the merchant's bank
    name                VARCHAR(140) NOT NULL,
    status              VARCHAR(16)  NOT NULL,              -- ACTIVE, SUSPENDED
    webhook_url         VARCHAR(512),
    -- The webhook secret as Vault Transit ciphertext (context: merchant ID). Never plaintext.
    webhook_secret_enc  TEXT,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);

CREATE TABLE IF NOT EXISTS terminals (
    id           VARCHAR(40)  PRIMARY KEY,
    merchant_id  VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    location     VARCHAR(140),
    status       VARCHAR(16)  NOT NULL,                     -- ACTIVE, SUSPENDED
    created_at   TIMESTAMPTZ  NOT NULL
);

-- Who may act for a merchant: an OAuth client ID, or a terminal's certificate subject (mtls).
CREATE TABLE IF NOT EXISTS merchant_credentials (
    kind         VARCHAR(8)   NOT NULL,                     -- oauth, mtls
    credential   VARCHAR(255) NOT NULL,
    merchant_id  VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    terminal_id  VARCHAR(40)  REFERENCES terminals (id),    -- set for a terminal: it acts only for itself
    created_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (kind, credential)
);

-- Sandbox key issues: a key is answered once, so a secret is never stored to replay it.
CREATE TABLE IF NOT EXISTS sandbox_key_issues (
    idem_key     VARCHAR(255) PRIMARY KEY,
    merchant_id  VARCHAR(40)  NOT NULL,
    issued_at    TIMESTAMPTZ  NOT NULL
);

-- Requests made through this API, kept current from the engine's facts for the long-poll.
CREATE TABLE IF NOT EXISTS merchant_requests (
    request_id       VARCHAR(40)  PRIMARY KEY,
    payment_id       VARCHAR(40)  NOT NULL UNIQUE,
    merchant_id      VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    terminal_id      VARCHAR(40)  NOT NULL,
    amount           VARCHAR(15)  NOT NULL,                 -- decimal string, never a float
    currency         CHAR(3)      NOT NULL,
    order_reference  VARCHAR(35),
    expires_at       TIMESTAMPTZ  NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    pos_result       VARCHAR(20)  NOT NULL,
    reason_code      VARCHAR(40),
    end_to_end_id    VARCHAR(35),
    seq              INTEGER      NOT NULL DEFAULT 0,       -- the engine's last applied transition number
    created_at       TIMESTAMPTZ  NOT NULL,
    updated_at       TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS merchant_requests_waiting ON merchant_requests (expires_at) WHERE pos_result = 'WAITING';

-- Facts from the engine already applied (at-least-once delivery: repeats are ignored).
CREATE TABLE IF NOT EXISTS payment_facts (
    id           VARCHAR(40)  PRIMARY KEY,
    payment_id   VARCHAR(40)  NOT NULL,
    received_at  TIMESTAMPTZ  NOT NULL
);

-- One row per webhook; the body is fixed when it is queued, so every attempt sends the same
-- bytes (the event ID lets the merchant drop repeats) with a fresh signature timestamp.
CREATE TABLE IF NOT EXISTS webhook_deliveries (
    id                VARCHAR(40)  PRIMARY KEY,             -- evt_, the event ID the merchant sees
    merchant_id       VARCHAR(40)  NOT NULL REFERENCES merchants (id),
    event_type        VARCHAR(40)  NOT NULL,
    payment_id        VARCHAR(40)  NOT NULL,
    body              TEXT         NOT NULL,                -- IDs, status and amounts only
    status            VARCHAR(16)  NOT NULL,                -- PENDING, DELIVERED, FAILED
    attempts          INTEGER      NOT NULL DEFAULT 0,
    last_status_code  INTEGER,
    next_attempt_at   TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,
    delivered_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS webhook_deliveries_due ON webhook_deliveries (next_attempt_at) WHERE status = 'PENDING';
