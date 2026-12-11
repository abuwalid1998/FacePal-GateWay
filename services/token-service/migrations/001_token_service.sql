-- Token service (stage T, ADR-0025). PCI segment. No column may hold a card number, a network
-- token's digits or a cryptogram: tests/dlp scans this database too. Every statement is
-- idempotent: replicas may start together.
CREATE TABLE IF NOT EXISTS idempotency_keys (
    scope        VARCHAR(80)  NOT NULL,
    idem_key     VARCHAR(255) NOT NULL,
    tenant_id    VARCHAR(40)  NOT NULL,
    fingerprint  VARCHAR(64)  NOT NULL,
    status       INTEGER,
    body         TEXT,
    created_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (scope, idem_key)
);

-- One row per linked card. scheme_ref_enc is the scheme's token reference (VTS
-- vProvisionedTokenID, MDES tokenUniqueReference), Transit-encrypted with the card_ref as
-- context; scheme_ref_mac is its Transit HMAC, to find the card from a scheme notification.
-- last4 is the card's (what the customer recognises), not the token's.
CREATE TABLE IF NOT EXISTS cards (
    card_ref           VARCHAR(30)  PRIMARY KEY,
    tenant_id          VARCHAR(40)  NOT NULL,
    fpid               VARCHAR(30)  NOT NULL,
    scheme             VARCHAR(16)  NOT NULL,
    scheme_ref_enc     TEXT         NOT NULL,
    scheme_ref_mac     VARCHAR(100) NOT NULL UNIQUE,
    last4              CHAR(4)      NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    token_expires      CHAR(7),
    scheme_delete_due  TIMESTAMPTZ,
    scheme_delete_tries INTEGER     NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ  NOT NULL,
    updated_at         TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS cards_fpid ON cards (fpid);
CREATE INDEX IF NOT EXISTS cards_delete_due ON cards (scheme_delete_due) WHERE scheme_delete_due IS NOT NULL;

-- One row per card instruction (the payment ID is the authorisation ID at the acquirer).
-- status: PENDING (acquirer not asked, or not known to have answered), UNKNOWN (the acquirer
-- did not answer), CANCELLING, SENT (approved, CREDITED not yet reported), CREDITED, DECLINED,
-- REJECTED, CANCELLED.
CREATE TABLE IF NOT EXISTS instructions (
    payment_id          VARCHAR(30)  PRIMARY KEY,
    fingerprint         VARCHAR(64)  NOT NULL,
    card_ref            VARCHAR(30)  NOT NULL,
    tenant_id           VARCHAR(40)  NOT NULL,
    acquirer_tenant_id  VARCHAR(40)  NOT NULL,
    end_to_end_id       VARCHAR(35)  NOT NULL,
    request             TEXT         NOT NULL,
    status              VARCHAR(16)  NOT NULL,
    reason_code         VARCHAR(40),
    authorisation_code  VARCHAR(6),
    acquirer_called     BOOLEAN      NOT NULL DEFAULT false,
    lease_until         TIMESTAMPTZ,
    report_due          TIMESTAMPTZ,
    report_tries        INTEGER      NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS instructions_report_due ON instructions (report_due) WHERE report_due IS NOT NULL;
