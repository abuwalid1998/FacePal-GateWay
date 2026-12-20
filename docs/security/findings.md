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
| W4-07 | High | Fixed | Calls between services inside a cell carried no workload identity and no TLS | V1.2.2, V1.9.1, V1.9.2, V2.10.1, V9.2.2 |
| W4-08 | Medium | Open | Mutual TLS does not check certificate revocation | V9.2.4 |
| W4-09 | Low | Open | The bank realm's local passwords lack a breached-password list, strength meter and pepper; OTP seeds are not in the HSM | V2.1.7, V2.1.8, V2.4.5, V2.8.2 |
| W4-10 | Low | Open | Go services do not check the request Content-Type; ISO 20022 files are not checked against the XSD | V13.1.5, V13.2.5, V13.3.1 |
| W4-11 | Low | Accepted | API answers carry no `Content-Disposition` | V14.4.2 |
| W4-12 | Low | Fixed | A saved transaction filter kept the free-text search in the browser | V8.2.2 |
| W4-13 | Medium | Open | The SDKs rely on platform attestation and have no in-app tamper, debugger or hooking checks | MASVS-RESILIENCE-2, -3, -4 |
| W4-14 | Medium | Fixed | The Android SDK's payment screens could be captured or tapped through an overlay | MASVS-PLATFORM-3 |
| W4-15 | Medium | Fixed | Envoy reached the cell router in plain HTTP inside the edge | V1.2.2, V9.2.2 (edge hop) |
| W4-16 | Medium | Fixed | The risk engine called its models and feature store in the ml namespace without workload identity | V1.9.1 (ml hop) |
| W4-17 | Low | Open | The BFF reaches Keycloak with a client secret, not mutual TLS | V2.2.5 |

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

**W4-07 workload identity (High).** Services called each other inside a cell over plain HTTP
with no caller identity, so `/internal/v1/...` trusted any caller the NetworkPolicy let in.
Every cell service, the token service and the cell router now serve their API over TLS 1.3 with
a required client certificate, their SPIFFE X509-SVID, and answer a path only for the workloads
`contracts/callers.yaml` names for it (ADR-0052). Clients name the server they mean to call and
refuse any other. The SVID comes from SPIRE through the SPIFFE CSI driver and a spiffe-helper
sidecar that FacePal rebuilds and signs (`platform/images/spiffe-helper/`); it rotates hourly
without a restart. The Kyverno policy `require-workload-identity` refuses a pod of a named
workload without the CSI volume or `WORKLOAD_TLS_DIR`. Tests: `CallersTest` and
`WorkloadTlsTest` (service-kit), `libs/go/workload/workload_test.go`, the contract checks in
`contracts/callers_test.go`, `TestASVS9_2_2NoCellServiceAnswersWithoutAWorkloadSVID` and
`TestASVS1_2_2AnUnlistedCallerIsRefusedByEveryCellService` (`tests/e2e/`), the Kyverno tests and
every service's rendered chart against the policy (`scripts/policies.sh`). Three hops outside
the callers file were opened as W4-15 to W4-17; W4-15 and W4-16 are now fixed too.

**W4-15 edge hop (Medium).** Envoy reached the cell router in plain HTTP, and the router trusts
the headers Envoy sets: `X-Forwarded-Client-Cert` (a bank connector's or terminal's verified
certificate subject) and `X-FacePal-API`. A foothold that could open a connection to the router
could have posed as a bank connector. The router's NetworkPolicy also named the `edge` namespace,
while Envoy Gateway runs Envoy in `envoy-gateway-system`. Now Envoy presents an SVID from SPIRE
(`spiffe://<td>/ns/edge/sa/envoy`, over SDS from the agent's socket) and accepts only the
router's; the router serves mutual TLS and answers Envoy only (ADR-0053,
`platform/edge/manifests/router-mtls.yaml`, `contracts/callers.yaml`); Kyverno keeps the service
account `envoy` out of FacePal namespaces; the NetworkPolicy admits Envoy's namespace. Tests:
`TestASVS1_2_2TheRouterAnswersOnlyTheEdgesEnvoy` and `TestEveryRouteToTheRouterIsMutualTLS`
(`services/cell-router`), `TestW4_15TheRouterAnswersOnlyTheEdgesEnvoyOnEveryRoutedPath`
(`contracts/`), `TestTheFrontReachesTheRouterAsTheEdgesEnvoy` (the e2e edge stand-in), the
Kyverno test `poses-as-envoy`, and `make e2e`, which now runs this hop over mutual TLS.

**W4-16 ml hop (Medium).** The risk engine called its KServe predictors and the Feast feature
server in the `ml` namespace over plain HTTP, and `ml` was not in SPIRE's zones: a foothold the
ml NetworkPolicy let in could have answered or read risk scores. Now (ADR-0054) `ml` is an
answer-only zone in `contracts/callers.yaml`; each model runs as KServe RawDeployment behind
`platform/images/workload-proxy`, which serves mutual TLS with the pod's SVID
(`spiffe://<td>/ns/ml/sa/risk-model`), answers only the cells' risk engines on the inference and
metadata paths, and passes to the model on the pod's loopback; the risk engine presents its SVID
and accepts only the model's. KServe's `canaryTrafficPercent` needed Serverless, so the engine
now sends the canary its share itself, read from the canary's metadata (ADR-0023 8(b) amended).
A NetworkPolicy admits only the risk engines to the proxy's port. Feast is not deployed by this
repository; its callers entry and the engine's client are ready for the same proxy. Tests:
`TestASVS1_2_2TheProxyPassesOnlyTheNamedCallers` and
`TestASVS14_5_1TheProxyPassesOnlyGetAndPostAndHidesTheServer` (`platform/images/workload-proxy`),
`TestASVS1_2_2TheMLZoneAnswersTheRiskEngineOfAnyCell` and its Kotlin twin, `WorkloadTlsTest`
(`a java HttpClient reaches the service it means to call and no other`), the risk engine's
`S6` canary tests, `ml/risk/tests/test_chart.py`, the stack checks (the proxy is in the list) and
`make e2e`, where the engine scores every payment through the proxy over mutual TLS.

## Open

**W4-17 BFF to Keycloak (Low).** The BFF reaches the bank's Keycloak with a client secret from
Vault, over TLS, not mutual TLS (V2.2.5). Keycloak is the bank's, outside SPIRE's trust domain.
Owner: bank IAM with FacePal security, when a bank federates. Fix: a private-key JWT or mutual
TLS client authentication.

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
