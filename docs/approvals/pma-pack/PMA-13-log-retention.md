# PMA-13: Audit logs kept as the PMA requires

Source: [techstack.md](../../../docs/design/techstack.md), security controls ("Testing" and "Monitoring and response"); confirm against the instruction text
Owner: security-lead
Status: Partly met

## Requirement

Audit logs are kept, unchangeable, for the period the PMA sets.

## How FacePal meets it

Audit logs are copied to write-once storage (object lock in the storage module); searchable logs
are kept in Loki for 90 days (the design's figure), with compactor retention on. Production's audit
bucket keeps objects under object lock for 3,650 days until legal counsel confirms the period.

## Evidence

- [infra/modules/storage/main.tf](../../../infra/modules/storage/main.tf): object lock with a default retention per bucket
- [platform/observability/apps/values/loki.yaml](../../../platform/observability/apps/values/loki.yaml): searchable log retention
- [platform/logging/mask.yaml](../../../platform/logging/mask.yaml): fields masked before logs are written

## Gaps

- TODO(legal-counsel): confirm the PMA retention period for audit logs.
- TODO(platform-lead): set the audit bucket's retention to the confirmed period
  (infra/live/production/site-b/storage).
