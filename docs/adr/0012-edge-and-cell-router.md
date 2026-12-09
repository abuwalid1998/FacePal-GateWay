# ADR-0012: Edge, caller classes and the cell router

- Status: proposed (security lead)
- Date: 2026-12-09
- Stage: G

## Context
Stage G needs one front door that authenticates every caller and routes to the right cell.
The contracts declare OAuth 2.0 only; they do not say which operations banks, terminals,
phones, merchants and the dashboard may call, or how mTLS and app attestation fit.

## Decision
1. **Envoy Gateway** terminates TLS on two listeners: `public` (443) and `partners` (8443, mTLS
   required, partner CA). On `public`, any incoming `X-Forwarded-Client-Cert` is removed; on
   `partners`, Envoy sets it with the verified subject.
2. **Routes are generated from the contracts** (`platform/edge/generated/httproutes.yaml`), one
   explicit match per operation, so unknown paths stop at Envoy. A golden-file test fails when
   the file and the contracts drift.
3. **A Go cell router** behind Envoy does what Envoy cannot express cleanly: maps the caller to a
   bank from `tenants/*.yaml`, enforces caller classes per operation, refuses suspended banks
   and writes without `Idempotency-Key`, rate-limits per bank and forwards to the bank's cell.
   Credentials stop at the edge; cells receive `X-FacePal-Tenant`, `-Cell`, `-Caller`,
   `-Client`, `-Operation` and trust them because only the edge can reach them (network policy,
   SPIFFE).
4. **Caller classes** (`services/cell-router/policy.go`):
   - payment-v1: mTLS (bank connectors, terminals) for all operations; OAuth for all except
     `submitApproval`; the phone (app attestation) only for `getPaymentRequest` and
     `submitApproval`.
   - merchant-v1: OAuth or mTLS. gateway-v1: OAuth only (dashboard BFF).
5. **OAuth tokens** are verified at Envoy (gateway-v1) and again in the router: ES256 or RS256
   only, issuer, audience `facepal-api`, `exp`/`nbf` with 30 s leeway, JWKS refreshed on an
   unknown key ID at most every 30 s.
6. **App attestation is a stub** until stage P: `ATTESTATION_MODE=stub` accepts
   `stub.<tenant>.<install>` in sandbox and local only; otherwise every phone call is refused.
7. **Rate limits** are a token bucket per bank in each router replica, plus a coarse per-IP
   limit in Envoy. With N replicas the effective bank limit is up to N times the file value;
   moving the buckets to Redis (tech stack: "Redis for rate") is a follow-up before production.

## Consequences
Every refusal is an RFC 9457 problem with a stable code. Adding an operation to a contract
needs a regenerated route file and, if a new caller class needs it, a change to `policy.go`.
