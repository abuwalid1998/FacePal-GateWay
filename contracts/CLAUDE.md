# contracts/ (red zone: solution architect; security lead for the challenge)

Every interface is written here before anyone builds it. Services may not invent an API.

- `openapi/`: payment-v1 (phones, POS, bank connectors), merchant-v1, gateway-v1 (dashboard),
  risk-v1 (internal: the payment request service calls the risk engine; ADR-0023).
- `challenge.schema.json`: the signed approval payload (ADR-0007). Changing it changes what
  the phone signs: security review required.
- `liveness-evidence.schema.json`: scores only, never images.
- `sdk-settings.schema.json`: the signed settings the SDK reads (ADR-0020). Thresholds are
  decimal strings; certificate pins never belong here.
- `examples/*.vectors.json`: values the servers and both SDKs must compute identically
  (attestation binding, rollout buckets; ADR-0020). Each side tests against the same file.
- `events/`: Avro, backward-compatible changes only.
- `iso20022/`: mapping notes and samples used by `libs/go/iso20022` and the simulators.
- `connector/`: the bank connector's own API (connector-v1) and the signed instruction claims
  (ADR-0019). Changing the claims changes what FacePal signs and banks verify: security review.

Commands: `./scripts/contracts.sh lint|test|mock-check|breaking origin/main|mock <spec>`.

Rules: every change comes with an ADR in docs/adr/; no breaking change inside v1; money is a
decimal string; every write has an Idempotency-Key; no field for face data or card numbers.
