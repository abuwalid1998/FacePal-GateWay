# ADR-0027: Dashboard reads: search filters, stats periods and the payment journey

Status: Accepted (stage U part 3)
Deciders: solution architect, product owner
Related: ADR-0026 (dashboard BFF and gateway-api), ADR-0018 (event stream), BRD TX-01, OV-02, AN-01 to AN-04

## Context
gateway-v1 was generated from the BRD's endpoint table. `searchPayments` took only `limit` and
`cursor`, and `getStats` took no parameters at all, although the BRD asks for search by any
single key, status, merchant, amount and date range (TX-01) and for a period selector with a
time zone (OV-02). The journey animation (AN-01 to AN-04) needs ordered events with
timestamps per payment, and the contract names six stations, but no service produced them.

## Options considered
1. Filters:
   - (a) Leave the contract alone and filter in the BFF. The BFF would page through every
     payment of the bank to find one; TX-01 asks for under 2 seconds over 13 months.
   - (b) Add optional query parameters to gateway-v1 (additive, not breaking in v1).
2. Where the journey comes from:
   - (a) A new journey store fed from the event topics.
   - (b) The transaction engine derives it from `payment_transitions`, which already holds every
     state change with its time to the millisecond, in the same order the state machine
     applied them.

## Decision
- **1(b).** `searchPayments` gains `q` (exact payment ID, end-to-end ID or iBURAQ reference),
  `status` (comma-separated), `merchant_id`, `amount_min`, `amount_max`, `from` and `to`.
  `getStats` gains `period` (`15m`, `1h`, `today`, `yesterday`, `7d`, `30d`, `custom`, default
  `today`), `from`, `to` and `time_zone` (default `Asia/Hebron`). Buckets are minutes up to one
  hour, otherwise hours. `oasdiff breaking` reports no breaking change.
- **2(b).** The transaction engine serves `searchPayments`, `getPaymentDetail`,
  `getPaymentJourney` and `getStats` under `/internal/gateway/v1/...`, reading its own tables,
  for the payer's bank only (`tenant_id` = `X-FacePal-Tenant`). Each transition maps to a BRD
  event and station:

  | Transition to | Events (station)                                       |
  |---------------|--------------------------------------------------------|
  | CREATED       | `approval.signed` (gateway)                            |
  | HELD          | `risk.held` (gateway)                                  |
  | AUTHORISED    | `risk.scored` (gateway)                                |
  | SUBMITTED     | `payment.submitted_to_bank` (bank)                     |
  | SENT          | `bank.accepted` (bank), `iburaq.sent` (iburaq)         |
  | UNKNOWN       | `iburaq.status_unknown` (iburaq)                       |
  | CREDITED      | `iburaq.accepted` (merchant), `merchant.credited` (settled) |
  | FINAL         | `payment.final` (settled)                              |
  | DECLINED, REJECTED, EXPIRED, CANCELLED, REFUNDED | `payment.<state>` at the station where it stopped |

  `duration_ms` is the time since the previous event, so replay timings equal the recorded
  timestamps (AN-02, AN-03).
- The customer-phone station (`face_check.started`) is not in the engine. Until the payment
  request service serves its part, a journey starts at the gateway station and the dashboard
  shows the phone station as "not recorded".
- `q` matches exactly, never by prefix or pattern, so a search cannot enumerate payments. The
  engine matches the payment ID and the end-to-end ID; it does not keep the iBURAQ reference
  yet. Search by FPID, phone or account (the rest of TX-01) needs the FPID vault and comes with
  the Customers module.

## Consequences
- The engine's read endpoints never return the account reference (it is encrypted and cleared
  on SENT) or anything else the dashboard may not show; masking stays in the BFF (ADR-0026).
- An index on `(tenant_id, created_at)` serves the bank's search and stats; `q` uses the
  existing unique indexes.
- The merchant-bank station has no timestamp of its own yet: the engine learns "credited" from
  the same pacs.002 that ends the iBURAQ station, so the merchant station shows 0 ms.
