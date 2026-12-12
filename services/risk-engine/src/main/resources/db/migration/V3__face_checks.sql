-- Every face check behind every payment of the bank, as the trust engine read it (ADR-0040):
-- scores and context only. There is no column for an image, a template or an embedding.
CREATE TABLE IF NOT EXISTS face_checks (
    id                VARCHAR(40)       PRIMARY KEY,
    tenant_id         VARCHAR(40)       NOT NULL,
    payment_id        VARCHAR(40),
    device_id         VARCHAR(80)       NOT NULL,
    created_at        TIMESTAMPTZ       NOT NULL,
    result            VARCHAR(10)       NOT NULL CHECK (result IN ('passed', 'step_up', 'failed', 'blocked')),
    reason_code       VARCHAR(80),
    failed_step       VARCHAR(10),
    fraud_type        VARCHAR(5),
    match_score       DOUBLE PRECISION,
    liveness_score    DOUBLE PRECISION,
    rppg_score        DOUBLE PRECISION,
    deepfake_score    DOUBLE PRECISION,
    rppg_pulse        BOOLEAN,
    camera_integrity  VARCHAR(10),
    attestation       VARCHAR(15),
    rooted            BOOLEAN,
    model_version     VARCHAR(40),
    sdk_version       VARCHAR(20),
    device_model      VARCHAR(64),
    os_version        VARCHAR(20),
    durations_ms      TEXT,
    label             VARCHAR(20)       CHECK (label IN ('genuine', 'confirmed_fraud')),
    label_note        VARCHAR(500),
    labelled_at       TIMESTAMPTZ
);
-- FC-01: newest first per bank, keyset paged on (created_at, id).
CREATE INDEX IF NOT EXISTS face_checks_list ON face_checks (tenant_id, created_at DESC, id DESC);
-- FC-03: the face fraud queue.
CREATE INDEX IF NOT EXISTS face_checks_fraud ON face_checks (tenant_id, created_at DESC, id DESC) WHERE fraud_type IS NOT NULL;
CREATE INDEX IF NOT EXISTS face_checks_payment ON face_checks (payment_id);
