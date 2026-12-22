-- TX-07 (ADR-0081): notes on a payment, each with at most one file. The database itself refuses a
-- change after 15 minutes, a change of anything but the text, and any delete.
CREATE TABLE IF NOT EXISTS payment_notes (
    tenant_id     VARCHAR(40)   NOT NULL,
    id            VARCHAR(40)   NOT NULL,
    payment_id    VARCHAR(64)   NOT NULL,
    author_id     VARCHAR(80)   NOT NULL,
    author_name   VARCHAR(200),
    text          VARCHAR(2000) NOT NULL,
    request_hash  VARCHAR(64)   NOT NULL,                  -- SHA-256 of what was first sent, for a repeated request
    created_at    TIMESTAMPTZ   NOT NULL,
    edited_at     TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id)
);
CREATE INDEX IF NOT EXISTS payment_notes_payment ON payment_notes (tenant_id, payment_id, created_at);

CREATE TABLE IF NOT EXISTS payment_attachments (
    tenant_id   VARCHAR(40)  NOT NULL,
    note_id     VARCHAR(40)  NOT NULL,
    name        VARCHAR(80)  NOT NULL,
    media_type  VARCHAR(40)  NOT NULL,                     -- application/pdf or text/plain
    sha256      VARCHAR(64)  NOT NULL,
    size        INTEGER      NOT NULL,
    data        BYTEA        NOT NULL,
    PRIMARY KEY (tenant_id, note_id),
    FOREIGN KEY (tenant_id, note_id) REFERENCES payment_notes (tenant_id, id)
);

CREATE OR REPLACE FUNCTION payment_notes_fixed() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND TG_TABLE_NAME = 'payment_notes' THEN
        IF OLD.created_at + INTERVAL '15 minutes' > now()
           AND (NEW.tenant_id, NEW.id, NEW.payment_id, NEW.author_id, NEW.request_hash, NEW.created_at)
             = (OLD.tenant_id, OLD.id, OLD.payment_id, OLD.author_id, OLD.request_hash, OLD.created_at)
           AND NEW.author_name IS NOT DISTINCT FROM OLD.author_name THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'a payment note is fixed after 15 minutes';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS payment_notes_no_change ON payment_notes;
CREATE TRIGGER payment_notes_no_change BEFORE UPDATE OR DELETE ON payment_notes
    FOR EACH ROW EXECUTE FUNCTION payment_notes_fixed();
DROP TRIGGER IF EXISTS payment_attachments_no_change ON payment_attachments;
CREATE TRIGGER payment_attachments_no_change BEFORE UPDATE OR DELETE ON payment_attachments
    FOR EACH ROW EXECUTE FUNCTION payment_notes_fixed();

GRANT SELECT, INSERT ON payment_notes, payment_attachments TO ${app_role};
GRANT UPDATE (text, edited_at) ON payment_notes TO ${app_role};
