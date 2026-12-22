-- AD-05 (ADR-0071): where a person acted from, and what a change set. Entries from before this
-- keep v = 1 and the hash they had; new ones are v = 2, whose hash also covers these columns.
ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS v SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS client_ip VARCHAR(45);
ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS change_values TEXT;
