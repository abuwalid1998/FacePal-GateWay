-- ADR-0062: the rollout version of the signed settings the phone applied, as its evidence named it.
-- NULL from SDKs before ADR-0062. Read by getSdkDeviceSummary (phones per version, IN-09).
ALTER TABLE face_checks ADD COLUMN IF NOT EXISTS settings_version INTEGER CHECK (settings_version >= 0);
-- Each phone's latest check in the bank's last 30 days.
CREATE INDEX IF NOT EXISTS face_checks_device_latest ON face_checks (tenant_id, device_id, created_at DESC, id DESC);
