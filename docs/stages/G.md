# Stage G: Edge and API gateway

Status: Built, awaiting human review

Goal: One front door that authenticates every caller and routes to the right cell

Depends on: C, F

Build: Envoy Gateway configuration; mutual TLS for banks and terminals; OAuth 2.0 client credentials for merchants and the dashboard; app attestation token check (stubbed until stage P); per-tenant rate limits; cell router reading tenant files; trace headers

Tasks:

- [x] G.1 Envoy Gateway routes for payment-v1 and gateway-v1
- [x] G.2 mTLS listeners for banks and terminals
- [x] G.3 OAuth 2.0 client credentials filter
- [x] G.4 Per-tenant rate limits returning 429 with Retry-After
- [x] G.5 Cell router reading tenants/*.yaml
- [x] G.6 Refusal tests for each case

Agent prompt:

```text
Read contracts/openapi/ and docs/stages/G.md. Configure Envoy Gateway under platform/edge/ with routes for every path in payment-v1 and gateway-v1, mTLS listeners, an OAuth 2.0 filter, rate limits per tenant and a cell router that reads tenants/*.yaml. Write tests that prove each refusal case.
```

Done when:

- [x] Calls without valid credentials are refused
- [x] a tenant's calls land in its cell
- [x] rate limits return 429 with Retry-After

Human review: Security lead

What was built and what changed from the plan:

- `platform/edge/`: Envoy Gateway add-on, Gateway with `public` and `partners` (mTLS)
  listeners, ClientTrafficPolicies (XFCC sanitised on public, set on partners), OAuth JWT
  SecurityPolicy for gateway-v1, a coarse per-IP limit, and HTTPRoutes generated from the
  contracts (62 operations; golden-file test).
- `services/cell-router` (Go): caller identification (certificate subject, OAuth token,
  attestation stub), caller classes per operation, suspended banks, Idempotency-Key, per-bank
  token bucket (429 + Retry-After), forwarding to the bank's cell with identity headers and
  credentials stripped. 36 tests: 19 refusal cases, six routing cases across two cells,
  public JWKS, rate limit and refill, cell down (502), attestation off, every contract operation
  routable; XFCC parser fuzzed. A mutation (credentials not stripped) fails the tests.
- `libs/go/tenants`: the tenant file reader, shared with the seed job; refuses a client or
  certificate claimed by two banks.
- Changed from the plan: rate limits live in the router rather than Envoy's global rate limit
  service, because the bank is only known after the router identifies the caller. Per-replica
  buckets; Redis is a follow-up (ADR-0012).
- Not verified here: Envoy Gateway itself (no cluster). The route file and policies parse; the
  first sandbox deployment is part of the human review.
