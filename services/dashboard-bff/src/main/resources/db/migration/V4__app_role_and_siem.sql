-- AD-05 and ADR-0031: the running BFF logs in as a member of the app role ${app_role}
-- (dashboard_bff_<tenant>_app in the sites, one per bank), never as the owner. The owner
-- (migrations only) could switch the audit trigger off; the app role can only add to the audit
-- log: no UPDATE, DELETE or TRUNCATE, and not being the owner it cannot alter the table or its
-- triggers. Every new table needs its grant here or in a later migration (AppRoleTest checks).
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${app_role}') THEN
        IF (SELECT rolsuper OR rolcreaterole FROM pg_roles WHERE rolname = current_user) THEN
            CREATE ROLE ${app_role} NOLOGIN; -- local runs and tests
        ELSE
            RAISE EXCEPTION 'role ${app_role} is missing: create it with the database (ADR-0031)';
        END IF;
    END IF;
    -- Only this bank's roles reach this bank's database.
    EXECUTE format('REVOKE CONNECT, TEMPORARY ON DATABASE %I FROM PUBLIC', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO ${app_role}', current_database());
END $$;

-- AD-06: how far the audit log has reached the bank's SIEM, per tenant. Locked while a batch is
-- sent, so two replicas never send the same entries at once.
CREATE TABLE IF NOT EXISTS siem_cursor (
    tenant_id     VARCHAR(40)  PRIMARY KEY,
    position      BIGINT       NOT NULL,
    forwarded_at  TIMESTAMPTZ  NOT NULL
);

GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON outbox, idempotency_keys, login_requests, sessions, actions, custom_roles, report_runs
    TO ${app_role};
REVOKE ALL ON audit_log FROM ${app_role};
GRANT SELECT, INSERT ON audit_log TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON audit_head, siem_cursor TO ${app_role};
