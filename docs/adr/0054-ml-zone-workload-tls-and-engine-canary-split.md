# ADR-0054: The ml zone answers over workload TLS, and the risk engine splits the canary

- Status: accepted
- Date: 2026-12-20
- Deciders: security lead, ML platform lead, fraud lead (platform/risk-models/models.yaml),
  solution architect (contracts/callers.yaml)
- Stage: W (finding W4-16, after part 5b)
- Amended by: ADR-0091 (the admission policies now cover `ml`)
- Supersedes: the canary half of ADR-0023 decision 8(b)

## Context

ADR-0052 gave every FacePal service a SPIFFE identity and mutual TLS, and left the `ml`
namespace out (finding W4-16). The risk engine calls its KServe predictors (live, canary,
shadow) and the Feast feature server there over plain HTTP. Any pod the `ml` NetworkPolicy lets
in could answer a score or read the merchant features.

Two things stand in the way of the ADR-0052 pattern:

- The servers are not FacePal code that links the workload libraries: the predictor is
  KServe's container running `facepal_risk.server`, and Feast is upstream's image.
- ADR-0023 8(b) runs the canary with KServe's `canaryTrafficPercent`, which works only in
  Serverless mode, where Knative's activator and queue-proxy sit between the caller and the
  model. A client certificate ends at the queue-proxy; the model never sees who called.

## Options considered

1. **Keep Serverless and add Istio** for mutual TLS between the engine and Knative. KServe
   documents it, but it brings a second identity system next to SPIRE, with its own CA, for one
   hop, and the callers file would no longer be what is enforced there.
2. **RawDeployment with a workload-TLS sidecar, and the engine splits the canary.** Each model
   is a plain Deployment and Service. A small FacePal proxy, built on `libs/go/workload`, is the
   pod's first container: it serves mutual TLS with the pod's SVID, enforces the callers file
   and passes the request on to the model on the pod's loopback. Without Knative there is no
   `canaryTrafficPercent`, so the canary is its own InferenceService and the engine sends it
   its share. This is ADR-0023 8(a), rejected then because KServe could do it for us.
3. **Teach the Python server mutual TLS and the callers file.** It would duplicate in Python
   what the Go and Kotlin libraries already do and test, and would not cover Feast.

## Decision

Option 2.

- **A new zone, `ml`, answer-only.** contracts/callers.yaml names `risk-model` and
  `feast-feature-server` in zone `ml`; their IDs are `spiffe://<td>/ns/ml/sa/<account>`, and
  `cell/risk-engine` (the risk engine of any cell, as for `pci`) is their only caller, on the
  inference and metadata paths only. The repository API (`/v2/repository/...`) and anything
  else are refused. Nothing in `ml` calls a FacePal service, so `ml` appears in no caller list.
  The Go and Kotlin libraries accept the zone; the admission policy does not apply to `ml`,
  whose pods FacePal's service chart does not render; the model chart carries the SVID instead.
- **`platform/images/workload-proxy`.** Listens on 8443 (the Service's port 80 maps to the first
  container's first port, so the proxy goes first and the model is reached through it only),
  passes to `UPSTREAM_URL` (default `http://127.0.0.1:8080`), and answers kubelet on a plain
  management port 8081, ready while the model's `/v2/health/ready` answers. It will not start
  without `WORKLOAD_TLS_DIR`. Its own identity, and so its row in the callers file, is the pod's
  service account: the same image fronts both servers. The model server binds 127.0.0.1.
- **RawDeployment, three InferenceServices.** `risk-model` (live), `risk-model-canary` and
  `risk-model-shadow`, each with the proxy, spiffe-helper as a native sidecar and the SPIFFE CSI
  volume, as the service chart does. SPIRE's default ClusterSPIFFEID covers `ml`.
- **The engine splits the canary.** `platform/risk-models/models.yaml` keeps the canary and its
  percentage, and stays the one approval. The model chart passes the percentage to the canary's
  server, which reports it in its model metadata; the engine reads it from there (once a
  minute) and sends that share of payments to the canary, chosen by a hash of the payment ID so
  a retried payment meets the same model. A percentage outside 0..50, an unreadable metadata
  answer or a failed canary call sends the payment to live: the canary can only lose traffic.
  So the file still moves a canary in one reviewed change, and the engine needs no release.
- **Feast** is not deployed by this repository yet (the engine falls back to "unknown" merchant
  features when it does not answer). Its callers entry is in place, so when it is deployed it
  runs behind the same proxy with its own service account.

## As built

- 5b.7a: the `ml` zone in the callers file and both workload libraries; the proxy; this ADR. It
  also fixed the Go images that use the workload library, which did not copy the callers file.
- 5b.7b: the model server binds 127.0.0.1 and reports `traffic_percent` (`--traffic-percent`)
  and no Python version; the risk engine's `CanarySplit` (bucket = SHA-256 of the payment ID
  mod 100) and its clients through `WorkloadTls.httpClient`; a model the engine cannot reach is
  asked again after five seconds rather than per payment; the chart as described, with a
  NetworkPolicy admitting the cells' risk engines to port 8443; SPIRE's default zones include
  `ml`; `make e2e` scores through the proxy; the stack security checks include the proxy, which
  passes only GET and POST and drops the model's `Server` header.

## Consequences

- No plain HTTP is left between FacePal workloads; W4-16 is closed when part 5b.7b lands.
- Scale-to-zero, which only Serverless gives, is gone for the models; the live model runs at
  least `minReplicas`. At FacePal's volumes the models are never idle.
- The canary split is FacePal code now and is tested in the risk engine, with the share checked
  over many payment IDs; KServe's revision bookkeeping is no longer involved.
- The proxy is one more image to sign and keep current; it is small and shares the workload
  library and its tests with the services.
