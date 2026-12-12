-- Customers in the bank's dashboard (stage U part 5c, ADR-0043).
-- A block stops the customer's (or one device's) approvals at the trust engine's next device
-- lookup. Lifting one keeps the row: the profile shows the history. The reason is the bank
-- staff's own words; it is never put in an event or a log.
CREATE TABLE IF NOT EXISTS blocks (
    id           VARCHAR(40)  PRIMARY KEY,
    fpid         VARCHAR(40)  NOT NULL REFERENCES fpids (id),
    tenant_id    VARCHAR(40)  NOT NULL,
    scope        VARCHAR(8)   NOT NULL CHECK (scope IN ('customer', 'device')),
    device_id    VARCHAR(40)  REFERENCES devices (id),
    reason_code  VARCHAR(20)  NOT NULL,
    reason       VARCHAR(500) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    created_by   VARCHAR(80)  NOT NULL,
    expires_at   TIMESTAMPTZ,
    lifted_at    TIMESTAMPTZ,
    lifted_by    VARCHAR(80),
    lift_checker VARCHAR(80),
    CHECK ((scope = 'device') = (device_id IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS blocks_fpid ON blocks (fpid) WHERE lifted_at IS NULL;

-- CU-06: devices enrolled before this moment must enrol again before they approve a payment.
ALTER TABLE fpids ADD COLUMN IF NOT EXISTS reenrolment_requested_at TIMESTAMPTZ;
ALTER TABLE fpids ADD COLUMN IF NOT EXISTS reenrolment_requested_by VARCHAR(80);
-- CU-04: who last changed the limits from the dashboard, and who approved it.
ALTER TABLE fpids ADD COLUMN IF NOT EXISTS limits_changed_at TIMESTAMPTZ;
ALTER TABLE fpids ADD COLUMN IF NOT EXISTS limits_changed_by VARCHAR(80);
ALTER TABLE fpids ADD COLUMN IF NOT EXISTS limits_checked_by VARCHAR(80);
