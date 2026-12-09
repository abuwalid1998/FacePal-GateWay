# Stage C: Contracts

Status: Built, awaiting human review

Goal: Every interface written down before anyone builds it

Depends on: A, B

Build: OpenAPI 3.1 for the payment API v1 (payment requests, approvals, results, refunds, enrolments, device revocations), the merchant API and the gateway API v1 from the BRD; Avro schemas for the ten events; JSON schema of the signed approval challenge; ISO 20022 mapping notes for pacs.008, pacs.002, pacs.028, camt.056 and camt.029; generated clients and mock servers

Tasks:

- [x] C.1 payment-v1.yaml
- [x] C.2 merchant-v1.yaml
- [x] C.3 gateway-v1.yaml from the BRD
- [x] C.4 Avro event schemas
- [x] C.5 challenge.schema.json
- [x] C.6 ISO 20022 mapping notes and samples
- [x] C.7 Spectral lint, oasdiff breaking-change check, Prism mocks in CI

Agent prompt:

```text
Read docs/design/ sections 4.10 and the BRD gateway contract. Write contracts/openapi/payment-v1.yaml, merchant-v1.yaml and gateway-v1.yaml, contracts/events/*.avsc for the events listed, and contracts/challenge.schema.json. Money is a decimal string with an ISO 4217 code. Every POST takes an Idempotency-Key. Errors use RFC 9457. Add Spectral linting, oasdiff breaking- change checks and Prism mocks.
```

Done when:

- [x] Contract linting passes
- [x] mock servers answer every endpoint
- [x] a breaking change fails CI

Human review: Solution architect, security lead for the challenge format

What was built and what changed from the plan:

- Spectral (`contracts/.spectral.yaml`, FacePal rules added) passes with no warnings.
- `scripts/mock_check.py` starts Prism for each spec: 61 of 62 operations answer; the SSE
  stream cannot be mocked by Prism.
- oasdiff fails on a breaking change (verified locally: a newly required request field gives
  `request-property-became-required`, exit 1). In CI this runs against the base branch.
- `contracts/contracts_test.go` adds checks Spectral cannot express: refs resolve, shared
  schemas identical, challenge refusals (ten mutations), Avro parses, every BRD event has a
  schema.
- Added `liveness-evidence.schema.json` (not in the plan) because the challenge signs its hash.
- Generated clients are not built yet: `merchant-v1` clients for npm, PyPI and Maven come with
  stage M. Decision record: ADR-0008.
