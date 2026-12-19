-- Stage W: the in-flight state gauges (PaymentStates) count these rows every 15 s; a partial index
-- keeps that a small read however many payments have ended.
CREATE INDEX IF NOT EXISTS payments_in_flight ON payments (status)
    WHERE status IN ('CREATED', 'AUTHORISED', 'HELD', 'SUBMITTED', 'SENT', 'UNKNOWN');
