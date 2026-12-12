# Event schemas

Avro schemas for every gateway event (BRD, "Events"; solution design 4.3). One file per event
family; the `type` enum lists the wire names (`iburaq.accepted` is `IBURAQ_ACCEPTED`).

| Topic | Schema | Key |
|-------|--------|-----|
| `facepal.payment.v1` | payment.avsc | account partition key |
| `facepal.face_check.v1` | face_check.avsc | device ID |
| `facepal.approval.v1` | approval.avsc | account partition key |
| `facepal.risk.v1` | risk.avsc | account partition key |
| `facepal.risk_decision_log.v1` | risk_decision_log.avsc | payment ID |
| `facepal.bank.v1` | bank.avsc | account partition key |
| `facepal.iburaq.v1` | iburaq.avsc | account partition key |
| `facepal.merchant.v1` | merchant.avsc | merchant ID |
| `facepal.exception.v1` | exception.avsc | payment ID |
| `facepal.recall_refund.v1` | recall_refund.avsc | payment ID |
| `facepal.fraud.v1` | fraud.avsc | payment ID |
| `facepal.integration.v1` | integration.avsc | service |
| `facepal.sdk.v1` | sdk.avsc | device ID |
| `facepal.device.v1` | device.avsc | FPID |
| `facepal.notification_dlq.v1` | notification_dlq.avsc | endpoint or device ID |
| `facepal.reconciliation.v1` | reconciliation.avsc | run ID (ADR-0038) |

Rules: backward-compatible changes only (new optional fields with defaults); every event is
written through the transactional outbox; no event carries face data, card numbers, account
references, nonces or signatures. Payment events are partitioned by account so ordering holds
per account (tech stack, "What keeps each layer horizontal").
