-- When a device last had an approval checked (CU-02, ADR-0079), to the hour: the trust engine's
-- lookup writes it at most once an hour, so a payment rarely costs a write.
ALTER TABLE devices ADD COLUMN IF NOT EXISTS last_used_at TIMESTAMPTZ;
