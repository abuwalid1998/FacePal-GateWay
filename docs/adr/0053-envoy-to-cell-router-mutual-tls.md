# ADR-0053: Envoy reaches the cell router over mutual TLS with an SVID from SPIRE

- Status: accepted
- Date: 2026-12-19
- Deciders: security lead, platform lead, solution architect (contracts/callers.yaml)
- Stage: W (finding W4-15, after part 5b)

## Context

ADR-0052 gave every service inside FacePal a SPIFFE identity and mutual TLS, and left one hop
out: the edge's Envoy reached the cell router over plain HTTP (finding W4-15). The router trusts
what Envoy adds to a request: `X-Forwarded-Client-Cert`, the subject of a bank connector's or
POS terminal's verified client certificate, and `X-FacePal-API`, which API the request came in
on. Any workload that could open a connection to the router could set those headers itself and
act as a bank connector. Only the NetworkPolicy stood in the way, and it named the `edge`
namespace, while Envoy Gateway v1.2 runs Envoy in its own namespace, `envoy-gateway-system`; the
policy therefore admitted the wrong pods and not Envoy.

## Options considered

1. **A client certificate from a Secret** (`EnvoyProxy.spec.backendTLS.clientCertificateRef`)
   with a `BackendTLSPolicy` for the router. Supported by Envoy Gateway as it is, but SPIRE does
   not write Secrets: the certificate would come from another issuer (cert-manager) with its own
   rotation, outside the trust bundle the router checks.
2. **SDS from the SPIRE agent, added with an EnvoyPatchPolicy.** Envoy fetches its SVID and the
   trust bundle over SDS from the agent's Workload API socket, which the SPIFFE CSI driver
   mounts into its pods, as SPIRE documents for Envoy. Envoy Gateway has no field for an SDS
   source, so a JSON patch adds the agent's cluster and the TLS settings on the router's clusters.
3. **A mesh sidecar or a separate proxy in front of the router** that terminates Envoy's plain
   HTTP and speaks mutual TLS. Adds a hop and moves the plain HTTP rather than removing it.

## Decision

Option 2.

- SPIRE gives the Envoy pods of the Gateway `edge/facepal` the fixed ID
  `spiffe://<td>/ns/edge/sa/envoy` (a ClusterSPIFFEID selected by Envoy Gateway's owning-gateway
  labels in `envoy-gateway-system`). Envoy Gateway names Envoy's service account with a hash, so
  the default `ns/<namespace>/sa/<account>` template would give an ID nobody could write into the
  callers file. The ID keeps the form the libraries check and names the Gateway's namespace.
- The router serves its API over TLS 1.3 with a required client SVID and answers only `edge/envoy`
  (`contracts/callers.yaml`, the router's own entry). `X-Forwarded-Client-Cert` and
  `X-FacePal-API` can then only come from Envoy.
- `platform/edge/manifests/router-mtls.yaml` adds the SPIRE agent's cluster and, on each route
  rule's cluster, an upstream TLS context: Envoy's SVID (`default`) and the bundle (`ROOTCA`)
  over SDS, TLS 1.3, and only the router's SPIFFE ID accepted. The routes send to the router's
  https port, 8080.
- The Kyverno policy `require-workload-identity` refuses a pod under the service account `envoy`
  in any FacePal zone, where SPIRE's default identity would give it the same ID.
- The router's NetworkPolicy admits `envoy-gateway-system`, where Envoy runs.

## Consequences

- Envoy Gateway's patch API is an escape hatch: an upgrade that renames clusters would leave the
  routes without TLS, and the router would then refuse every request rather than serve one in
  plain HTTP. `services/cell-router`'s `TestEveryRouteToTheRouterIsMutualTLS` ties the patches to
  the generated routes and the cluster naming of Envoy Gateway v1.2; check it again on upgrade.
- The trust domain in the patch is the site's (`facepal.sandbox`); each site's overlay sets its own.
- An edge foothold other than Envoy can no longer pose as a bank connector to the router.
- Partners still authenticate to Envoy as before; nothing changes outside the edge.

## As built

- `contracts/callers.yaml`: the router's entry, `/v1/**` and `/.well-known/jwks.json` for
  `edge/envoy`. `contracts/callers_test.go` checks that every path the generated routes send to
  the router is allowed for Envoy, and that Envoy is the only caller (`platformWorkloads` names
  Envoy as a caller that is not a FacePal service).
- `services/cell-router`: `apiServer` serves the traffic port with workload TLS and `Authorize`
  when `WORKLOAD_TLS_DIR` is set. The chart's `workloadTLS.serves` switch is gone: every service
  serves workload TLS.
- `make e2e`: the edge stand-in's front presents an `edge/envoy` SVID to the router
  (`ENVOY_SVID_DIR`, `ROUTER_ID`) and the router serves workload TLS; the router is in the list
  of servers the refusal checks probe.
- *Choice:* `scripts/policies.sh` now also fails on a Kyverno test result for a rule that never
  ran (the CLI reports it as a pass with reason "Excluded"), found while adding the new rule.
