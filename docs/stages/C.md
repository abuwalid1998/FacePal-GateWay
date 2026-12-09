# Stage C: Contracts

Status: Not started

Goal: Every interface written down before anyone builds it

Depends on: A, B

Build: OpenAPI 3.1 for the payment API v1 (payment requests, approvals, results, refunds, enrolments, device revocations), the merchant API and the gateway API v1 from the BRD; Avro schemas for the ten events; JSON schema of the signed approval challenge; ISO 20022 mapping notes for pacs.008, pacs.002, pacs.028, camt.056 and camt.029; generated clients and mock servers

Tasks:

- [ ] C.1 payment-v1.yaml
- [ ] C.2 merchant-v1.yaml
- [ ] C.3 gateway-v1.yaml from the BRD
- [ ] C.4 Avro event schemas
- [ ] C.5 challenge.schema.json
- [ ] C.6 ISO 20022 mapping notes and samples
- [ ] C.7 Spectral lint, oasdiff breaking-change check, Prism mocks in CI

Agent prompt:

```text
Read docs/design/ sections 4.10 and the BRD gateway contract. Write contracts/openapi/payment-v1.yaml, merchant-v1.yaml and gateway-v1.yaml, contracts/events/*.avsc for the events listed, and contracts/challenge.schema.json. Money is a decimal string with an ISO 4217 code. Every POST takes an Idempotency-Key. Errors use RFC 9457. Add Spectral linting, oasdiff breaking- change checks and Prism mocks.
```

Done when:

- [ ] Contract linting passes
- [ ] mock servers answer every endpoint
- [ ] a breaking change fails CI

Human review: Solution architect, security lead for the challenge format

What was built and what changed from the plan:

_Filled in when the stage is done._
