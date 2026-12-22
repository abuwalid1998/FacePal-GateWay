-- IN-04, IN-05 (ADR-0077): each approved version of a bank's connection settings. A version is never
-- changed or deleted; a rollback is a new version with an earlier one's values. The values are
-- references, limits and names, never a secret.
CREATE TABLE IF NOT EXISTS integration_settings (
    tenant_id    VARCHAR(40)  NOT NULL,
    service      VARCHAR(30)  NOT NULL,
    version      INT          NOT NULL,
    settings     TEXT         NOT NULL,              -- a JSON object of strings
    changed_by   VARCHAR(120) NOT NULL,
    approved_by  VARCHAR(120) NOT NULL,
    changed_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, service, version)
);
