# ADR-0033: The dashboard end to end: a sign-in simulator, gateway-v1 through the edge stand-in, and operations no cell serves yet

Status: Accepted (stage U part 4)
Deciders: solution architect, security lead, QA lead
Related: ADR-0026 (dashboard BFF, gateway-api), ADR-0031 (actor keys), ADR-0032 (deployment),
stage I (simulators), stage L (`make e2e`)

## Context
Each piece of the bank dashboard had its own tests, but nothing had run them together. The
end-to-end run (`tests/e2e/run.sh`) starts every service as a local process, without Docker. It
had nothing to stand in for Keycloak, and its edge stand-in spoke only payment-v1. gateway-api
reaches the services that own each operation by their names in the cell
(`http://{service}:8080`), and those names do not resolve on one machine.

Separately, the BFF treated every 5xx from the gateway as worth sending again. gateway-api
answers 501 OPERATION_NOT_AVAILABLE when no cell service serves an operation yet; refunds and
recalls through the dashboard are like that today. Such an action stayed EXECUTING and was sent
up to five times, though the answer cannot change until a release adds the owner.

## Options considered
Sign-in:
1. Run Keycloak in the end-to-end run. It needs a JVM image or a download of about 200 MB, and
   a multi-factor sign-in would have to be scripted through its login pages. That would test
   Keycloak, not FacePal.
2. **A sign-in simulator, `sim/signin` (chosen).** It serves what the BFF and the cell router
   use, under `/realms/{realm}`:
   - the code flow with PKCE S256 only, exact redirect URIs and single-use codes that expire
     after 60 seconds;
   - ID tokens carrying `amr`, `realm_access.roles` and `dashboard_elevated`;
   - client-credentials tokens with `azp`, `client_id` and the client's audience;
   - the JWKS and logout.

   Tokens are ES256 with a key made at start. The test names the user with `login_hint` instead
   of filling in a form, and users are added through `POST /admin/users`. Client secrets are
   files made at test time.

   The realm file (`realm-bank-<id>.json`) is still what production uses. `RealmTest` keeps it
   in step with the policy's roles, and the simulator's claims follow the same mappers.

gateway-v1 in the run:
1. Give gateway-api a map from service to address. That adds a configuration path that exists
   only for tests, and gateway-api is a red-zone service.
2. **The edge stand-in also plays the cell's service names, as an HTTP proxy (chosen).**
   gateway-api runs unchanged with `HTTP_PROXY` set to the stand-in's cell side. That side
   sends a request for `http://transaction-engine:8080/...` to the local transaction engine.
   - A second TLS listener (`GATEWAY_ADDR`) marks requests `X-FacePal-API: gateway-v1`, as the
     gateway's host does at the real edge.
   - The real cell router then checks the bearer token against the simulator's
     `facepal-clients` JWKS.
   - The cell side routes gateway-v1 operations by `owners.yaml`; everything not listed goes to
     gateway-api.
   - Like the real edge, whose routes only set `X-FacePal-API`, the stand-in lets the signed
     `X-FacePal-Actor` and `X-FacePal-Checker` through. They are credentials that gateway-api
     verifies, like the phone's attestation for the router. Every other `X-FacePal-*` header a
     caller sends is still removed. The first run of this test found the stand-in removing
     them.

A 501 from the gateway:
1. Keep sending it again. This changes nothing, holds the action in EXECUTING and adds load.
2. **Treat 501 as final (chosen).** The action fails with the gateway's code
   (`FAILED:OPERATION_NOT_AVAILABLE` in the audit log), and the maker can propose it again once
   the operation is served. Every other 5xx, 429 and no answer are still sent again with the
   same Idempotency-Key.

## Decision
`tests/e2e/dashboard_test.go` runs Sandbox Bank B's dashboard against everything else:

- `actor-keys` writes the public half of the BFF's own Transit key into the run's copy of the
  bank's tenant file.
- Migrations run in migration-only mode as the owner. The BFF then logs in as a member of
  `dashboard_bff_sbkb_app` with Flyway off.
- OPA serves the same bundle as the policy image, and the BFF trusts only the run's CA.

The test:

- refuses a sign-in without a second factor;
- signs in an operator and reads a payment that was just credited, through the edge with an
  OAuth token, the router, gateway-api and the engine, and checks no customer identifier
  reaches the browser;
- reads the payment's journey, and lets a viewer read the same payment but refuses the viewer
  an action;
- has one person propose a refund and another approve it. gateway-api verifies both signed
  headers and answers 501, because no cell service takes dashboard refunds yet;
- checks gateway-api's log holds no signed headers;
- checks the audit chain as an auditor;
- loads a page with the BFF's security headers.

## Consequences
- The end-to-end run needs `opa`, as the BFF's own tests do. CI already installs it in the
  same job.
- When an owner for `createRefundForPayment` is added to `upstreams.yaml`, the end-to-end test
  must expect DONE and check the refund in the engine.
- The simulator is not a security boundary and must never run outside tests and the sandbox.
  It signs in anyone the test names.
