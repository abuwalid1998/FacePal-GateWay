# ADR-0008: First version of the contracts

- Status: proposed (solution architect; security lead for the challenge format)
- Date: 2026-12-09
- Deciders: solution architect, security lead
- Stage: C

## Context
CLAUDE.md forbids changing `contracts/` without an ADR. This ADR covers the first version of
every contract so later changes have a baseline to supersede. Sources: BRD "FacePal Gateway
integration contract", customer journey "What the signature covers", solution design 4.8 to
4.11.

## Decision
- `openapi/payment-v1.yaml`: request creation, request details for the phone, cancellation,
  approval submission, payment result, refunds, enrolments, device revocation, switch-off, JWKS.
  Cancellation is `POST .../cancellations` (an action resource) rather than `DELETE`, so it can
  carry an Idempotency-Key and a reason.
- `openapi/merchant-v1.yaml`: merchant-scoped create, long-poll result (max 30 s), cancel,
  refund, terminals, and the signed `paymentEvent` webhook.
- `openapi/gateway-v1.yaml`: all 46 operations of the BRD endpoint table, generated from that
  table; money-moving operations require `X-FacePal-Checker`.
- `challenge.schema.json` and `liveness-evidence.schema.json` per ADR-0007.
- `events/*.avsc`: twelve families covering every BRD event name.
- `iso20022/`: mapping notes and synthetic samples for pacs.008, pacs.002, pacs.028, camt.056
  and camt.029.
- Each OpenAPI file is self-contained; shared schemas (Amount, Currency, Problem) are
  duplicated and a contract test keeps them identical, so each file can be published alone.

## Consequences
CI fails on Spectral warnings, on any oasdiff breaking change, on a write without an
Idempotency-Key, on money typed as a number, on any face or card field, and on a contract
change without an ADR.
