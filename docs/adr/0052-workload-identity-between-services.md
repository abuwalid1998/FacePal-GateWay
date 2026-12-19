# ADR-0052: Mutual TLS with SPIFFE identities between services, checked in each service

- Status: accepted
- Date: 2026-12-19
- Deciders: security lead, platform lead, solution architect (contracts/callers.yaml)
- Stage: W (part 5b, finding W4-07)

## Context
Finding W4-07 (High, `docs/security/findings.md`): services inside a cell call each other over
plain HTTP, and `/internal/v1/` routes trust any caller the namespace's NetworkPolicy lets in. A
foothold in a pod that may reach the transaction engine could ask it to move money. The cells
also trust the `X-FacePal-*` headers the cell router sets "because only the edge can reach
them" (ADR-0012), which today rests on network policy alone.

ADR-0011 decision 6 gives every pod a SPIFFE ID, `spiffe://facepal.<env>/ns/<ns>/sa/<sa>`, with
1 h certificates from SPIRE, and SPIRE is deployed, but no service uses its certificate. The tech
stack (`docs/design/techstack.md`) names "Istio in ambient mode, or Linkerd" for mutual TLS
between services and SPIFFE/SPIRE for workload identity, without choosing how the two meet.
ADR-0051 asks that each control be proved by the code that runs here, scaled down, before
staging.

## Options considered

| | Option | For | Against |
|---|---|---|---|
| A | A service mesh (Istio ambient with SPIRE as its CA, or Linkerd) does mTLS and `AuthorizationPolicy` per service | No service code changes; also brings retries and traffic splitting | Not provable locally: the local stack has no Kubernetes, so the e2e would run without it; Linkerd issues its own identities, not SPIRE's; path-level rules need Istio waypoints; a second control plane to run and upgrade |
| B | Each service takes its SVID as files (SPIFFE CSI driver and `spiffe-helper`), serves only mutual TLS and checks the caller's SPIFFE ID per path from one file in `contracts/` | The same code runs here, where the e2e harness issues test SVIDs, and in every cluster; the rule sits next to the handler; no Java or Go SPIFFE SDK needs the workload API socket | Every service and every client changes; certificate reload has to be right in two languages |
| C | Signed service tokens (JWT-SVIDs) in a header over plain HTTP | Small change per client | No encryption on the wire (ASVS V9.2.2); tokens can be replayed within their life |
| D | Network policy only, plus a shared secret header | Smallest change | A secret shared by services is what W4-07 is about (ASVS V2.10.1) |

## Decision
Option B.

- **Certificates.** The SPIFFE CSI driver mounts the SPIRE agent's workload API into each pod
  and `spiffe-helper` (a sidecar) writes `svid.pem`, `svid_key.pem` and `bundle.pem` into a
  memory-backed volume, rewriting them as SPIRE rotates them (1 h). A service reads them from
  `WORKLOAD_TLS_DIR` and picks up new files without a restart. Without `WORKLOAD_TLS_DIR` a
  service serves plain HTTP as before; the chart always sets it, and Kyverno refuses a pod in a
  cell, edge or pci namespace without it.
- **Server.** The service's API port serves TLS 1.3 only and requires a client certificate that
  chains to the trust bundle and carries one `spiffe://` URI in the service's own trust domain.
  Management ports (probes, metrics) stay as they are.
- **Who may call what.** `contracts/callers.yaml` lists, per service and path, the workloads that
  may call it, as `cell/<service>`, `pci/<service>` or `edge/<service>`. A cell service accepts
  `cell/x` only from its own cell's namespace, so cell-01 cannot call cell-02. Paths not in the
  file are refused (403 `CALLER_NOT_ALLOWED`); paths listed with no caller serve operators and
  tests in the local trust domain only. The contract tests check the file against the services,
  the cell router's owners and gateway-api's upstreams.
- **Clients.** A client presents its SVID and checks the server's SPIFFE ID against the service
  it means to call (`spiffe://<td>/ns/<ns>/sa/<service>`), in place of a host name check, since
  SVIDs carry no DNS names.
- **Local and tests.** The e2e harness issues a test CA and SVIDs in trust domain
  `facepal.local` at start (nothing committed). There, and only there, a service also accepts
  the test runner's ID listed in `WORKLOAD_TEST_CALLERS`; in any other trust domain the setting
  stops the service from starting.

## Consequences
- The cells trust the router's `X-FacePal-*` headers because the router's SVID says who sent
  them, not because of network policy alone.
- Adding an internal call means adding its caller to `contracts/callers.yaml`, with this ADR's
  rules: a contract change, reviewed by the solution architect.
- Calls that leave the platform keep their own PKI: bank connectors, card schemes and acquirers,
  APNs and FCM, Vault, the database. The dashboard BFF runs in the bank's zone and reaches
  gateway-v1 through the edge with OAuth (ADR-0026).
- Not covered by this decision, and recorded where they are left: Envoy Gateway to the cell
  router inside the edge namespace, the risk engine to the model server in `ml`, and the BFF to
  Keycloak (see `docs/security/findings.md`).
- Revisit when a mesh is installed for retries and canaries: it can carry the transport, and the
  per-path caller check stays in the services.

## As built
- **5b.1** `contracts/callers.yaml` and its contract tests (`contracts/callers_test.go`: every
  name exists, every cell router and gateway-api hop is allowed). Kotlin: `libs/service-kit`
  `workload/` — `WorkloadTlsEnvironment` turns on the TLS 1.3, client-certificate-required API
  port from `WORKLOAD_TLS_DIR` (or `facepal.workload.tls-dir`) with Spring Boot's reloading PEM
  bundle; `CallerFilter` checks the caller against the file on the API port only (401
  `CALLER_NOT_IDENTIFIED`, 400 `INVALID_PATH`, 403 `CALLER_NOT_ALLOWED`); `WorkloadTls`
  hands out clients that present the SVID and check the server's SPIFFE ID. The test runner in
  `WORKLOAD_TEST_CALLERS` reaches listed paths only, never one missing from the file.
- **5b.2** Go: `libs/go/workload`, the same rules as service-kit (`contracts/callers.go` embeds
  the file). `FromEnv` reads `WORKLOAD_TLS_DIR` and `WORKLOAD_TEST_CALLERS` and returns nil when
  workload TLS is off, and a nil `*Workload` serves and calls plain HTTP, so services wire it in
  once. `ServerTLS` and `Serve` for the API port, `Authorize` for the API handler, `Client` and
  `Transport` for one service, `TransportTo` for a router that picks the server per request
  (`IDIn` names the cell from outside one). The files are checked at most every 200 ms and read
  again when they change; a pair that does not load, or an SVID for another workload, leaves the
  old one in use. `libs/go/workload/workloadtest` issues a CA and SVIDs for tests and, in 5b.4,
  the local stack.
  *Choice:* Go's standard library, not go-spiffe. go-spiffe's file-free mode needs the SPIRE
  agent socket in the process, which the local stack and Kotlin services do not have; both
  languages read the same three files spiffe-helper writes, the check is about 100 lines, and the
  module gains no dependency. Revisit if services move to the workload API socket directly.
- **5b.3** Every service is wired; with `WORKLOAD_TLS_DIR` unset each behaves as before.
  Kotlin: the eleven clients that call another FacePal service take
  `WorkloadTls.requestFactory(service, …)` (payment request to trust, transaction and risk
  engines; merchant API to payment request, engine and notifications; FPID vault to trust engine
  and token service; engine to merchant API and token service; reconciliation to the engine;
  trust engine to the FPID vault). Calls that leave FacePal keep their own TLS or none: the bank
  simulator and connectors, Apple and Google attestation, the model server, Vault. Go:
  notifications, token service and gateway-api serve through `workload.Serve` with `Authorize`;
  gateway-api names each owner in the request (`WithServer`) and uses `ContextTransport`; the cell
  router does the same for the operation's owner in the tenant's cell (it needs the owners file
  when workload TLS is on) and for the FPID vault it asks for device keys; the token service
  expects the engine of the bank's cell for each card results URL and refuses one URL for two
  cells.
  *Choice:* card schemes have no SVID, so with workload TLS the token service serves its two
  scheme notification paths, and nothing else, on a plain `SCHEME_PORT` (8082) that the edge
  exposes; they keep the schemes' own signatures (`schemeauth`). The other option, listing an
  edge proxy as their caller, would make the proxy vouch for traffic it cannot authenticate.
- **5b.4** `make e2e` runs every cell service, the token service and the cell router with workload
  TLS. `tests/e2e/svids` issues a throwaway facepal.local CA and one SVID per workload in the
  run's temporary directory (the CA key never leaves the process); in-cell URLs are https. The
  edge stand-in's cell side is now only an HTTP CONNECT tunnel: the router (`SERVICE_HOST`
  `{service}.{cell}:8080`) and gateway-api (`https://{service}:8080`) reach the services through
  it as `HTTPS_PROXY`, so TLS runs end to end between the two services, as across cluster DNS.
  The test runner calls the services as the test caller `e2e-runner`
  (`workloadtest.StackTransport`, which also checks each server's ID); the POS test terminal and
  k6, which cannot present an SVID, go through a forwarder in the runner (`localCell` in the
  tests, `tests/e2e/asrunner` for stack commands). New checks: no cell service answers plain HTTP
  or TLS without a client certificate, and a facepal.local workload that `callers.yaml` does not
  name gets 403 `CALLER_NOT_ALLOWED` everywhere, as does the runner on an unlisted path.
  Go services now harden (`httpkit.Harden`) outside `Authorize`, so refusals carry the same
  headers and body limit as answers. Clients keep up to 64 idle connections per service, since
  each new one costs a mutual handshake.
  *Choice:* a CONNECT tunnel in the stand-in, not a stand-in that terminates TLS and routes by
  operation as before. Terminating would make the stand-in the services' caller, which is the
  hop W4-07 is about; a tunnel leaves the router's and gateway's own SVIDs on the wire.
  *Choice:* k6 reaches services through `asrunner` rather than k6's `tlsAuth`: k6 can present a
  certificate but cannot check a SPIFFE ID without `insecureSkipTLSVerify`, which would also stop
  it checking the edge. The forwarder adds one local hop to those calls (POS, engine and merchant
  API); the phones' calls through the edge are unchanged.
- **5b.5** The platform gives every pod its SVID. The service chart
  (`platform/charts/facepal-service`) mounts the SPIFFE CSI driver's Workload API socket into a
  spiffe-helper sidecar (a native sidecar: an init container with `restartPolicy: Always`, so it
  is ready before the service starts and stops after it). The helper writes `svid.pem`,
  `svid_key.pem` and `bundle.pem` into a 1 MiB in-memory volume that the service reads as
  `WORKLOAD_TLS_DIR` and renews them before they expire; its `/ready` endpoint holds the service
  back until the first SVID is written. The Service now exposes the API port as `https` on the
  port the callers use (8080); before, every URL named 8080 while the Service exposed only 80.
  Deployed URLs inside FacePal are https. SPIRE issues IDs in the cell, edge and pci zones and
  keeps its CSI driver on. The Kyverno policy `require-workload-identity` refuses a pod of any
  workload `callers.yaml` names that lacks the CSI volume or `WORKLOAD_TLS_DIR`;
  `contracts/callers_test.go` keeps its list equal to the file's, and `scripts/policies.sh`
  renders every service's chart as deployed and checks that the policy passes it and refuses it
  without TLS. The cell router kept a plain listener for Envoy inside the edge (W4-15), since
  closed by ADR-0053.
  *Choice:* a spiffe-helper sidecar writing files, not the go-spiffe and java-spiffe Workload
  API libraries in each service. The services already reload SVID files (5b.1, 5b.2), the same
  code runs in the tests and in the cluster, and no service links a SPIRE client.
  *Choice:* FacePal rebuilds spiffe-helper (`platform/images/spiffe-helper/`: the upstream
  release pinned by digest, copied onto distroless as a non-root user) rather than admitting the
  upstream image. The upstream image runs as root and comes from a registry outside FacePal's,
  which `require-image-digest` and `verify-image-signatures` refuse; an exception for one image
  would weaken both policies for every namespace. build-sign.yml signs it like any service.
  *Choice:* the workload list is a precondition on the pod's `app.kubernetes.io/name`, not a
  label selector in `match`. With a selector, Kyverno does not write the rule for Deployments,
  so a Deployment without an SVID would be admitted and only its pods refused.
  *Choice:* the token service's scheme port stays closed in the cluster until the schemes'
  certificates are exchanged (ADR-0025 open items); the chart does not expose it through the edge.
