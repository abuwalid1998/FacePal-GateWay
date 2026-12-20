-- Rollout changes approved on the bank's dashboard (IN-04, ADR-0060): the share of customers
-- offered FacePal, the cohorts offered it whatever the share, and the bank's own kill switch.
-- One row per approved change; the highest version is in force over the tenant file's values.
-- Staff IDs are the dashboard's subject IDs, never names.
CREATE TABLE IF NOT EXISTS sdk_rollout_changes (
    tenant_id        VARCHAR(40)  NOT NULL,
    version          INTEGER      NOT NULL CHECK (version > 0),
    rollout_percent  INTEGER      NOT NULL CHECK (rollout_percent BETWEEN 0 AND 100),
    cohorts          TEXT         NOT NULL,
    kill_switch      BOOLEAN      NOT NULL,
    changed_by       VARCHAR(80)  NOT NULL,
    approved_by      VARCHAR(80)  NOT NULL CHECK (approved_by <> changed_by),
    changed_at       TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (tenant_id, version)
);
