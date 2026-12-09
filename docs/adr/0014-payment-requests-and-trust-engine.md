# ADR-0014: Site-wide payment requests, a stateless trust engine and PKCS#11-only signing

- Status: proposed (security lead and cryptography reviewer: red zone)
- Date: 2026-12-09
- Deciders: security lead, solution architect
- Stage: J

## Context
Design 4.8 lists the trust engine's checks and says the payment request service signs links
through PKCS#11. Three questions were left open by the source documents:

1. **Where a request lives.** Payments go between banks: the customer of bank C pays a merchant
   of bank A. The POS creates the request through bank A (cell-01); the phone, enrolled with
   bank C, is routed by the cell router to cell-02. Cell-local storage would make the request
   invisible to the phone's cell.
2. **What "same tenant" means for the device check.** The request's tenant is the merchant's
   bank; the device's tenant is the payer's bank. They differ in every interbank payment.
3. **How a request reaches a service inside a cell.** The cell router forwarded to an
   `ingress.<cell>` address that nothing served.

## Options considered
1. Requests in each cell, with cross-cell lookups by request ID: a network hop to another cell
   on every read and approval; a cell outage blocks payments of other banks.
2. Requests in a site-wide database read by the payment request service of every cell: one
   table, short-lived rows (120 s), YugabyteDB already spans the site.
3. A separate site-level payment request service outside the cells: a new routing class at the
   edge and a second deployment pattern.

For signing: (a) keys in the service's memory loaded from Vault; (b) keys only in a PKCS#11
token, used through handles.

For routing inside a cell: (i) an in-cell gateway with path routes per service; (ii) the cell
router, which already knows the operation, sends it to the owning service directly.

## Decision
- **Option 2.** `payment_requests` is a site-wide database. The request carries the merchant
  bank's `tenant_id`; the phone may read it from any cell because the signed link is the
  capability. Cancelling stays with the creating bank.
- **"Same tenant" is the payer's bank.** The trust engine requires the device to belong to the
  bank in `X-FacePal-Tenant` (the payer's cell); the challenge's `tenant_id` must equal the
  request's. Both are checked.
- **The trust engine is stateless** apart from the Redis replay store. It receives the stored
  request from the payment request service in its cell (network policy admits only that
  service) and reads device keys from the FPID vault without caching. The nonce is claimed
  last, atomically (`SET NX`, 10-minute TTL), so a refused look does not burn the request; the
  same approval bytes sent twice are recognised by digest and are not a replay.
- **(b) PKCS#11 only.** `libs/crypto-kit` creates P-256 keys inside the token as sensitive,
  non-extractable objects and signs through their handles (Nimbus over SunPKCS11). Locally the
  token is SoftHSM; tests create a token at test time with generated PINs. Key creation by the
  service is allowed only in the local stack; in the sites keys come from a key ceremony.
- **Strict parsing.** Compact JWS with exactly `alg`=ES256, `kid`, `typ`; canonical base64url
  (one spelling per signature); no duplicate JSON members; challenge and evidence parsed
  against their schemas with `additionalProperties: false`. Found by the property tests: a
  non-canonical last base64url character decodes to the same signature.
- **(ii) Owner routing.** `services/cell-router/owners.yaml` names the service for every
  contract operation (a test fails if one is missing); with `SERVICE_HOST`
  `{service}.{cell}.svc.cluster.local:8080` the router sends each request to that service.
- **Idempotency in the database.** `IdempotentResponses` (libs/service-kit-data) locks the key
  row in the work's own transaction: state change, outbox events and the stored answer commit
  together, a concurrent repeat waits and gets the first answer, refusals included.

## Consequences
- A site-wide table is a shared dependency of all cells of a site; its rows are tiny and
  short-lived. Cross-site replication follows the open point in design 6.
- The trust engine trusts the request snapshot sent by the payment request service in its
  cell; the network policy and SPIFFE identity are what make that safe.
- The transaction engine (stage L) receives the authorised approval from the payment request
  service; the source account reference never goes into an event or this service's table.
- Production images need the HSM's PKCS#11 library (CloudHSM client) and a key ceremony
  runbook; both are open items for the sandbox apps.
- Revisit when the PMA "Quick" QR format is confirmed (`QrPayloadFormat`).
