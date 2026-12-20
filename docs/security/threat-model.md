# FacePal threat model (stage W review)

Reviewed in stage W part 5 against the code as built, not the design alone. Each trust boundary
lists its threats by STRIDE (Spoofing, Tampering, Repudiation, Information disclosure, Denial of
service, Elevation of privilege), what stops each one today with the test that proves it, and
what is left, as a finding in `findings.md`. Components and flows are those of
`docs/design/solution-design.md`.

## What must hold

1. Money moves only on an approval that the customer's own device key signed over that payment's
   own fields, once.
2. Face images and templates never leave the phone; FacePal servers hold no biometric data.
3. A bank, merchant or dashboard user sees and does only what its tenant and role allow.
4. No card numbers, account numbers, tokens, signatures or PII in logs; account references are
   encrypted per field.
5. Every decision can be traced and every money-moving dashboard action has a second person.

## Boundaries

```text
 phone (SDK, FaceReader, device key)          POS, checkout.js, merchant servers
        │ TLS, pinned, device-key JWS               │ mTLS / OAuth at the edge
        ▼                                            ▼
 ┌──────────────── edge (Envoy) ── cell-router ───────────────────┐
 │  cell: payment-request · trust-engine · fpid-vault · risk ·    │   dashboard users
 │        transaction-engine · merchant-api · notifications ·     │◄── BFF ◄── Keycloak, OPA
 │        gateway-api · reconciliation · token-service (PCI)      │
 └────────────────────────────┬───────────────────────────────────┘
                              │ mTLS, JWS instructions, HSM keys
                     connector (in the bank) ── bank core ── iBURAQ
```

### B1. Phone to FacePal

| | Threat | Mitigation | Proof |
|---|---|---|---|
| S | A fake FacePal server or link host | Two pinned keys per environment; links signed by FacePal and checked before any screen | `SettingsTest` (pins), `LinksTest`, `ApproverTest` (unpinned server refused) |
| S | Another device claims a customer's device | Device key made in hardware at enrolment, attested (Key Attestation, Play Integrity, App Attest) | `AndroidKeyAttestationTest`, `PlatformAttestationTest`, `AppAttestTest` |
| T | Amount or merchant changed between POS and phone | The phone shows and signs the request's own fields; the link must match the request | `ChallengeTest`, `LinksTest` (fake POS), `RefusalTest` (any signed field) |
| R | A customer denies an approval | The trust engine keeps the device-key JWS and the face-check evidence hash | `ChallengeTest` (hash over exact bytes), `ChecksTest` |
| I | Face data or account numbers leave the phone | No server API has a face field; enrolment sends only contract fields | `SetupTest` (only contract fields), CLAUDE.md "never" rules |
| D | Floods of requests from phones | Rate limit per tenant at the router, 2 MiB body limit everywhere | `TestRateLimitPerTenant`, `TestASVS12_1_1AHugeBodyIsRefusedBeforeItIsRead` |
| E | Replaying an old approval or old settings | Nonce once per request, expiry, settings versions never go back | `RefusalTest` (nonce, expiry), `ApproverTest` (replayed settings) |

Residual: in-app resilience on rooted or hooked phones rests on server-side attestation (W4-13).

### B2. Merchants, POS and checkout to the edge

| | Threat | Mitigation | Proof |
|---|---|---|---|
| S | A merchant acts as another | Client certificate or OAuth client per merchant; a tenant file cannot claim another's client | `TestATenantFileCannotClaimAMerchantClient`, `MerchantApiTest` |
| T | Injected identity headers | The edge drops them and sanitizes XFCC (`platform/edge/manifests/policies.yaml`) | `MerchantApiTest` (no identity headers) |
| I | Webhooks to internal addresses (SSRF) | HTTPS to public addresses only, checked again at connect | `TestTheSenderRefusesToConnectToALocalAddress` |
| D | Double charges on retries | Idempotency-Key on every write | `ServiceKitTest`, `TestWritesNeedIdempotencyKey` |
| E | A suspended merchant keeps taking payments | Suspension cancels waiting requests and refuses new ones | `MerchantsTest` (ME-03) |

Residual: mTLS without revocation checks (W4-08).

### B3. Edge to cell, and inside a cell

| | Threat | Mitigation | Proof |
|---|---|---|---|
| S | A pod calls another service as if it were a trusted peer | Each service answers only the SPIFFE IDs `contracts/callers.yaml` names, over mutual TLS (ADR-0052); default-deny NetworkPolicy, one namespace per cell and zone | `TestASVS1_2_2AnUnlistedCallerIsRefusedByEveryCellService`, `kyverno-test.yaml` (default deny, workload identity) |
| T | Changed messages between services | TLS 1.3 between services; clients accept only the server they mean to call | `TestASVS9_2_2NoCellServiceAnswersWithoutAWorkloadSVID`, `WorkloadTlsTest` (W4-07 fixed) |
| I | Errors or headers give away internals | Problem answers only; no versions; no debug endpoints | stack checks 7.4.1, 14.3.2, 14.3.3 |
| D | Slow or huge bodies hold workers | 2 MiB limit before reading, connection closed | W4-02, stack check 12.1.1 |
| E | A tenant reaches another tenant's cell | The router picks the cell from the authenticated tenant | `TestEachTenantLandsInItsCell` |

Envoy reaches the cell router over mutual TLS and the router answers Envoy only (W4-15 fixed,
ADR-0053), so no other edge workload can set the client-certificate header the router trusts. The
risk engine reaches its models in the ml namespace through the workload proxy, over mutual TLS,
and the models answer the risk engines only (W4-16 fixed, ADR-0054). W4-07 (High) was fixed in W
part 5b: every hop between FacePal workloads is mutual TLS with SVIDs. Residual: the BFF reaches
the bank's Keycloak with a client secret (W4-17).

### B4. FacePal to the bank (connector)

| | Threat | Mitigation | Proof |
|---|---|---|---|
| S | Someone other than FacePal instructs the bank | Instructions are ES256 JWS from FacePal's HSM key, checked against FacePal's JWKS, over mutual TLS | `TestTheKeySetIsFetchedSparinglyAndKeepsOnlyPublicSigningKeys`, stack check 9.1.2 |
| T | A replayed or altered instruction | `jti` accepted once even across restarts | `TestAReplayedInstructionIsRefusedAndNeverReachesTheBankTwice`, `TestAJtiIsAcceptedOnceEvenUnderConcurrencyAndAcrossRestarts` |
| I | Weak TLS | TLS 1.2+ with AEAD suites only (W4-03) | `TestASVS9_1_3TheConnectorOffersOnlyAEADSuites` |
| D | The connector is down | Payments wait and are retried with the same key; chaos drill | `ChaosTest`, `docs/evidence/W/` |
| E | The connector's key is stolen | The key stays in the bank's HSM | `TestTheKeyStaysInTheHSMAndSignsMutualTLS` |

Residual: no revocation checking (W4-08); ISO 20022 files not XSD-validated (W4-10).

### B5. Dashboard users to the BFF

| | Threat | Mitigation | Proof |
|---|---|---|---|
| S | Stolen password | Bank IdP, then TOTP; the BFF refuses a token without a second factor | `SignInTest` (AD-04), `RealmTest` |
| S | Session theft | `__Host-`, HttpOnly, Secure, SameSite=Strict; 15 min idle, 8 h at most, one per user | `SignInTest` |
| T | Cross-site writes | CSRF token on every write | `SignInTest` (CSRF) |
| R | A user denies an action | Hash-chained audit log that the database will not let anyone change | `AuditTest` |
| I | Data kept by the browser | `no-store` on API answers (W4-05), no search terms saved (W4-12), masking by role | `DeployTest`, `app.test.tsx`, `ReadsTest` |
| E | A role does more than it may | OPA decides every read and action, fails closed; money-moving actions need a different checker | `dashboard_test.rego`, `CatalogTest`, `ActionsTest` |

Residual: local realm credentials (W4-09); the BFF reaches Keycloak with a client secret (W4-17).

### B6. Card path (token service, PCI namespace)

| | Threat | Mitigation | Proof |
|---|---|---|---|
| I | Card numbers stored or logged | Only scheme tokens; DLP scan; vault refuses card numbers as references | `TestFindsCardNumbers`, `ApplicationTest` (card numbers refused) |
| E | Other services reach the PCI zone | Separate namespace with its own network policy | `kyverno-test.yaml` (PCI default deny) |

### B7. Supply chain and operators

| | Threat | Mitigation | Proof |
|---|---|---|---|
| T | A changed image or dependency | Images signed in CI and verified at admission; SBOM; Trivy; gitleaks | `.github/workflows/build-sign.yml`, `verify-image-signatures.yaml` |
| T | A changed model or connector release | Signed model packages; cosign-signed connector bundles | `ModelPackageTest`, `scripts/test-connector-release.sh` |
| E | An operator with standing access | Staff sign in with FIDO2 keys; Vault issues short-lived database credentials | `realm-facepal-staff.json`, `test-dynamic-creds.sh` |

## Changes from this review

Fixed: W4-01 to W4-07, W4-12 and W4-14 to W4-16 (`findings.md`). Open with owners: W4-08, W4-09,
W4-10, W4-13, W4-17; none is high or critical. Accepted: W4-11.
