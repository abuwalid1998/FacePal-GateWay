-- What the outbox connector reads (ADR-0084): a publication of this table only, and for the
-- database's change-reading role (<database>_cdc, made with the database) the right to read it.
-- A server that does not stream changes (tests, a developer's machine) only gives a warning here.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'facepal_outbox') THEN
        CREATE PUBLICATION facepal_outbox FOR TABLE outbox;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = current_database() || '_cdc') THEN
        EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', current_database() || '_cdc');
        EXECUTE format('GRANT SELECT ON outbox TO %I', current_database() || '_cdc');
    END IF;
END
$$;
