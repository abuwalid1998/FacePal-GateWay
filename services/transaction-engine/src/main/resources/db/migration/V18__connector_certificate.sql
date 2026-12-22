-- IN-07 (ADR-0070): when the first certificate of a bank's connection expires, seen at a heartbeat:
-- the connector's own or the engine's client certificate, whichever ends sooner. A date only.
ALTER TABLE integration_checks ADD COLUMN IF NOT EXISTS certificate_expires_at TIMESTAMPTZ;
ALTER TABLE integration_status ADD COLUMN IF NOT EXISTS certificate_expires_at TIMESTAMPTZ;
