# Security findings (stage W, part 5)

Findings from the ASVS 4.0.3 level 3 and MASVS 2 reviews (`asvs.yaml`, `masvs.yaml`), the
stack checks (`tests/security/`) and the threat model review (`threat-model.md`). Each has one
ID, used by the checklists. `tests/security/checklist_test.go` fails if a checklist names an ID
that is not here.

## Severity

| Severity | Meaning |
|---|---|
| Critical | Exploitable from outside without a foothold, and moves money or exposes data in bulk. |
| High | Moves money or exposes data in bulk once an attacker holds a realistic foothold (a compromised pod, partner or staff account), or leaves a whole service open to denial of service from outside. |
| Medium | Weakens one control where others still stand, or exposes a single record. |
| Low | Hardening, defence in depth or conformance; no direct path to money or data. |

Critical and high are fixed in stage W (ADR-0051). Medium and low are fixed or carry an
owner and a date. "Accepted" means the owner decided not to change it, with the reason here.

## Register

| ID | Severity | Status | Title | ASVS / MASVS |
|---|---|---|---|---|
| W4-01 | Medium | Fixed | Answers did not say `X-Content-Type-Options: nosniff` | V14.4.4 |
| W4-02 | High | Fixed | Request bodies were read without a size limit | V12.1.1 |
| W4-03 | Medium | Fixed | The connector offered CBC-SHA cipher suites | V9.1.2 |
| W4-04 | Low | Fixed | Edge routes were stale and the router tests that would show it were failing | V14.1.5 |
| W4-05 | Medium | Fixed | Dashboard API answers could be kept by the browser | V8.2.1 |
| W4-06 | Low | Fixed | The bank realm's password policy had no maximum and kept a history | V2.1.2, V2.1.10 |
| W4-07 | High | Open | Calls between services inside a cell carry no workload identity and no TLS | V1.2.2, V1.9.1, V1.9.2, V2.2.5, V2.10.1, V9.2.2 |
| W4-08 | Medium | Open | Mutual TLS does not check certificate revocation | V9.2.4 |
| W4-09 | Low | Open | The bank realm's local passwords lack a breached-password list, strength meter and pepper; OTP seeds are not in the HSM | V2.1.7, V2.1.8, V2.4.5, V2.8.2 |
| W4-10 | Low | Open | Go services do not check the request Content-Type; ISO 20022 files are not checked against the XSD | V13.1.5, V13.2.5, V13.3.1 |
| W4-11 | Low | Accepted | API answers carry no `Content-Disposition` | V14.4.2 |
| W4-12 | Low | Fixed | A saved transaction filter kept the free-text search in the browser | V8.2.2 |
| W4-13 | Medium | Open | The SDKs rely on platform attestation and have no in-app tamper, debugger or hooking checks | MASVS-RESILIENCE-2, -3, -4 |
| W4-14 | Medium | Fixed | The Android SDK's payment screens could be captured or tapped through an overlay | MASVS-PLATFORM-3 |

## Fixed

**W4-01 nosniff.** The stack check `TestASVS14_4_4EveryAnswerSaysNosniff` found the header on
none of the 13 services. Go services now pass through `httpkit.Harden`
(`libs/go/httpkit/httpkit.go`); Kotlin services get `HardeningFilter`
(`libs/service-kit/src/main/kotlin/example/facepal/kit/Filters.kt`) and, for answers Tomcat
gives before any filter runs (a malformed URI), `NosniffValve`
(`libs/service-kit/src/main/kotlin/example/facepal/kit/TomcatHardening.kt`). Tests:
`TestASVS14_4_4HardenSaysNosniffOnEveryAnswer`, `TomcatHardeningTest`, and the stack check.

**W4-02 body size.** Eight services (connector, gateway-api, merchant-api, notifications,
risk-engine, token-service, transaction-engine, trust-engine) waited for a 64 MiB body they had
been promised, holding a worker each, so a handful of slow clients could exhaust a service.
Every service now refuses a declared length over 2 MiB at once (413, connection closed) and
stops reading at 2 MiB otherwise. Reconciliation file parts are exempt by path and keep their
own 512 MiB daily limit (`facepal.http.streamed-paths`). Tests:
`TestASVS12_1_1HardenRefusesABodyOverTheLimit`, `ServiceKitTest` (413 and streamed routes),
`TestASVS12_1_1AHugeBodyIsRefusedBeforeItIsRead`.

**W4-03 connector suites.** The connector's TLS 1.2 listener and its client to the gateway
accepted `TLS_ECDHE_ECDSA_WITH_AES_{128,256}_CBC_SHA`. Both now offer only ECDHE with AES-GCM
or ChaCha20-Poly1305 (`connector/cmd/facepal-connector/main.go`). Tests:
`TestASVS9_1_3TheConnectorOffersOnlyAEADSuites`, `TestASVS9_1_2And9_1_3ConnectorTLSIsModernAndMutual`.

**W4-04 edge routes.** `platform/edge/generated/httproutes.yaml` lacked eight gateway-v1
operations added in stage U (face check statistics, fraud cases, held payments, merchant
activity), so the edge would have refused them, and `TestEveryContractOperationIsRouted` and
`TestEnvoyRoutesAreCurrent` were failing on the branch unnoticed. The routes were regenerated and
the expected counts corrected. Missing routes fail closed, hence low. The router tests were
not run when those operations were added; every part now runs them with the Go suite.

**W4-05 caching.** The BFF sent no `Cache-Control` on `/api/` answers, including 401s and
masked customer data. Every `/api/` answer is now `no-store`
(`services/dashboard-bff/src/main/kotlin/example/facepal/dashboardbff/web/StaticSite.kt`).
Test: `ASVS 8_2_1 no API answer may be kept by the browser` in `DeployTest`.

**W4-06 password policy.** `realm-bank-sbka.json` had `length(14) and notUsername and
passwordHistory(12)`: no upper limit (V2.1.2) and a history rule (V2.1.10). It is now
`length(14) and maxLength(128) and notUsername`. Bank users normally sign in at the bank's own
identity provider; this policy covers local users such as the sandbox's. Test: `RealmTest`.

**W4-12 saved filters.** The Transactions page saved its filters, the free-text search
included, in `localStorage`, where they outlive sign-out. The search can hold an FPID or a
payment reference, so it is no longer saved
(`web/dashboard/src/pages/Transactions.tsx`). Test: `ASVS 8.2.2` in
`web/dashboard/test/app.test.tsx`.

**W4-14 overlays (Android).** The approval and setup screens set neither `FLAG_SECURE` nor
`filterTouchesWhenObscured`, so another app with the overlay permission could cover the amount
and merchant while the customer looked and pressed Pay, and the screens could be recorded.
Both are now set once for every SDK screen in `FacePalActivity`
(`sdk/android/facepal/src/main/kotlin/example/facepal/sdk/ui/Screens.kt`). Test:
`masvsPlatform3TheScreensCannotBeCapturedOrTappedThroughAnOverlay` in `FlowTest`. It compiles
here but did not run: Robolectric's native runtime jar comes from a Maven Central host this
environment cannot reach (`docs/stages/skipped.md`).

## Open

**W4-07 workload identity between services (High).** The design says services prove who they
are with short-lived SPIFFE certificates (ADR-0011 decision 6, `docs/design/techstack.md`), and
SPIRE is deployed (`platform/security/apps/spire.yaml`), but services call each other inside a
cell over plain HTTP with no caller identity: `/internal/v1/...` routes trust any caller that
the namespace's NetworkPolicy lets in. The BFF reaches Keycloak with a client secret, not
mutual TLS. What still stands: default-deny network policy per namespace, signed images,
non-root pods, Falco, the edge's mTLS for partners, the connector's mutual TLS and replay
checks, and approvals that the trust engine verifies against the customer's device key. A
foothold in a pod that the policy lets reach the transaction engine could still ask it to move
money. Owner: platform security. Fix: SPIFFE mTLS on every internal call, with each service
accepting only the SPIFFE IDs its contract names. This is the next part of stage W (5b) and
blocks stage W's "no open high" until it is done.

**W4-08 revocation (Medium).** The connector, the edge's partner listeners and the gateway
check the chain and dates of client certificates but not OCSP or CRLs, so a stolen partner or
connector key stays usable until its certificate expires. Owner: platform security, before
the first live bank. Fix: CRL distribution from Vault PKI to Envoy and the connector.

**W4-09 bank realm credentials (Low).** Local users of a bank realm (the sandbox's, or a bank
without federation) have no breached-password list, no strength meter and no pepper, and their
TOTP seeds sit in Keycloak's database, not the HSM. A second factor is always required and the
brute-force lock is on. Owner: bank IAM with FacePal security, when a bank chooses local users.

**W4-10 input format (Low).** The Go services (gateway-api, notifications, token-service,
connector, cell-router) decode JSON whatever the `Content-Type`; Spring services already answer
415. ISO 20022 files are decoded into typed structures with a namespace check
(`libs/go/iso20022/iso20022.go`) but not validated against the XSD. Owner: platform team, in
stage X with the bank interface review, since banks' clients send these requests.

**W4-13 SDK resilience (Medium).** The SDKs trust Play Integrity and App Attest, verified on the
server (`services/fpid-vault/.../crypto/`), and keep the signing key in StrongBox, the TEE or
the Secure Enclave, so a tampered app cannot sign without the key. They do not themselves look
for debuggers, hooking frameworks or repackaging, and the MASVS resilience checks need real
devices, which stage W cannot run here. Owner: mobile team with the bank app teams, with the
device farm run in stage X.

## Accepted

**W4-11 Content-Disposition (Low).** API answers are `application/json` with `nosniff`; the BFF
adds a strict CSP and `no-store`. A browser never renders them as HTML, so the header adds
nothing. Report downloads already carry it
(`services/dashboard-bff/src/main/kotlin/example/facepal/dashboardbff/web/ReportsController.kt`). Accepted by the security lead.
