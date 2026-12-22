-- RP-F3 to RP-F5 (ADR-0072): a run's Excel and PDF files, made once, on the first download, and
-- then served as stored with their own SHA-256. The app role may add and remove, never change.
CREATE TABLE IF NOT EXISTS report_files (
    run_id      VARCHAR(40)  NOT NULL REFERENCES report_runs (id) ON DELETE CASCADE,
    format      VARCHAR(4)   NOT NULL,
    language    VARCHAR(2)   NOT NULL,
    sha256      VARCHAR(64)  NOT NULL,
    content     BYTEA        NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (run_id, format, language)
);
GRANT SELECT, INSERT, DELETE ON report_files TO ${app_role};
