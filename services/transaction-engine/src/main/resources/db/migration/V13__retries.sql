-- EX-02 retries (ADR-0047): a technical reject may be sent again once, within 30 minutes, with
-- the same approval and end-to-end ID. retry_until is set only while that is still possible.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS retries INTEGER NOT NULL DEFAULT 0;
ALTER TABLE payments ADD COLUMN IF NOT EXISTS retry_until TIMESTAMPTZ;
