-- Linked cards (stage T, ADR-0025). A card is an account of type network_token whose
-- reference is the token service's card_ref (ctr_...), encrypted like every reference.
-- card_deletions queues the token service deletions of unlinked cards and of switched-off FPIDs,
-- with the reference still encrypted under the same <tenant>/<fpid> context; a row is removed
-- once the token service has deleted the card.
CREATE TABLE IF NOT EXISTS card_deletions (
    id            VARCHAR(40)  PRIMARY KEY,
    tenant_id     VARCHAR(40)  NOT NULL,
    fpid          VARCHAR(40)  NOT NULL,
    card_ref_enc  TEXT         NOT NULL,
    due_at        TIMESTAMPTZ  NOT NULL,
    tries         INTEGER      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS card_deletions_due ON card_deletions (due_at);
