# Stage G: Edge and API gateway

Status: Not started

Goal: One front door that authenticates every caller and routes to the right cell

Depends on: C, F

Build: Envoy Gateway configuration; mutual TLS for banks and terminals; OAuth 2.0 client credentials for merchants and the dashboard; app attestation token check (stubbed until stage P); per-tenant rate limits; cell router reading tenant files; trace headers

Tasks:

- [ ] G.1 Envoy Gateway routes for payment-v1 and gateway-v1
- [ ] G.2 mTLS listeners for banks and terminals
- [ ] G.3 OAuth 2.0 client credentials filter
- [ ] G.4 Per-tenant rate limits returning 429 with Retry-After
- [ ] G.5 Cell router reading tenants/*.yaml
- [ ] G.6 Refusal tests for each case

Agent prompt:

```text
Read contracts/openapi/ and docs/stages/G.md. Configure Envoy Gateway under platform/edge/ with routes for every path in payment-v1 and gateway-v1, mTLS listeners, an OAuth 2.0 filter, rate limits per tenant and a cell router that reads tenants/*.yaml. Write tests that prove each refusal case.
```

Done when:

- [ ] Calls without valid credentials are refused
- [ ] a tenant's calls land in its cell
- [ ] rate limits return 429 with Retry-After

Human review: Security lead

What was built and what changed from the plan:

_Filled in when the stage is done._
